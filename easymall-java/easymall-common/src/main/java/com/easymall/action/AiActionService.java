package com.easymall.action;

import com.easymall.observation.AiTrace;
import io.micrometer.core.instrument.MeterRegistry;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static com.easymall.action.AiActionStatus.*;

/**
 * 售后动作的事务边界。提案、用户决定、业务结果各自落库，避免跨网络持有动作行锁。
 * 只有确认事务提交后才能调用 execute；查询、过期、重试和后台恢复都没有执行入口。
 */
public final class AiActionService {
    private static final Logger LOG = LoggerFactory.getLogger(AiActionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SCHEMA = 1;
    private final AiActionMapper aiActionMapper;
    private final TransactionTemplate tx;
    private final long ttl;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MeterRegistry meters;
    private final EnumMap<AiActionType, ActionExecutor> handlers = new EnumMap<>(AiActionType.class);

    /**
     * 未注册的动作一律关闭。同一种动作不能同时接入本地和 MCP 两个写入入口。
     */
    public AiActionService(AiActionMapper aiActionMapper, PlatformTransactionManager manager,
                           List<ActionExecutor> executors, Duration lifetime) {
        this.aiActionMapper = aiActionMapper;
        ttl = lifetime.toSeconds();
        if (ttl < 1 || ttl > 86400) throw new IllegalArgumentException("动作确认有效期需在 1 秒至 24 小时之间");
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        for (ActionExecutor executor : executors) {
            if (handlers.putIfAbsent(executor.type(), executor) != null) {
                throw new IllegalArgumentException("同类动作只能使用一个执行器");
            }
        }
    }

    /**
     * 前端只拿到本人已核验的卡片内容和状态，内部标识、异常详情与审计不进入会话。
     */
    public record View(String actionId, AiActionType type, AiActionStatus status, Instant expiresAt,
                       ActionSnapshot snapshot, String result) {}

    /**
     * 仅给后端目标解析流程使用，不存在从浏览器直接创建动作的接口。
     * @param owner 用户Id
     * @param conversation 聊天会话Id
     * @param message 消息Id
     * @param type AI动作类型
     * @param target 目标
     * @param snapshot 快照
     */
    public View create(String owner, String conversation, int message, AiActionType type,
                       String target, ActionSnapshot snapshot) {
        // 校验用户
        return prepare(owner, conversation, message, type, target, snapshot, null);
    }

    /** 重新编辑仅允许更改星级和正文。新卡使用独立的动作号、业务请求号、摘要和截止时间。 */
    public View reviseReview(String owner, String conversation, int message, String target,
                             ActionSnapshot snapshot, String previous) {
        if (previous == null || previous.isBlank()) throw new BusinessException("请指定原评价卡");
        return prepare(owner, conversation, message, AiActionType.PRODUCT_REVIEW, target, snapshot, previous);
    }

    /** 首次创建和编辑共用执行器校验与快照签名，避免两个入口对可评价资格的判断不一致。 */
    private View prepare(String owner, String conversation, int message, AiActionType type,
                         String target, ActionSnapshot snapshot, String previous) {
        requireOwner(owner);
        ActionExecutor executor = handlers.get(type);
        if (executor == null || target == null || target.isBlank() || snapshot == null
                || !executor.allowed(owner, target, snapshot)) {
            throw new BusinessException("当前操作不可用");
        }
        String id = UUID.randomUUID().toString();
        String request = UUID.randomUUID().toString();
        String raw = encode(snapshot);
        String hash = digest(id, owner, conversation, message, type, target, SCHEMA, request, raw);
        var draft = new AiActionRequest(id, owner, conversation, message, type, target, raw, SCHEMA, hash,
                PENDING_CONFIRMATION, null, request, null, "PENDING_CONFIRMATION", 0);

        return tx.execute(transaction -> {
            // 创建AI动作
            if (previous == null) {
                aiActionMapper.create(draft, ttl);
            } else {
                // 编辑与确认竞争同一行锁。先确认则禁止编辑；先编辑则旧卡终止，后来的点击无法发表。
                var old = current(owner, previous);
                var original = decode(old);
                if (old.actionType() != type || old.messageId() != message || !old.conversationId().equals(conversation)
                        || !old.targetId().equals(target) || original == null || !original.items().equals(snapshot.items())) {
                    throw new BusinessException("评价目标已变化，请重新选择");
                }
                if (old.status() != PENDING_CONFIRMATION) throw new BusinessException("评价卡已失效，请刷新");
                var replaced = change(old, CANCELLED, "REPLACED", null, "USER", "EDIT_REVIEW");
                if (replaced.status() == EXPIRED) return view(replaced);
                // 插入或审计失败时事务整体回滚，原卡不会变成一张无后继版本的废卡。
                if (aiActionMapper.reviseReview(draft, previous, ttl) != 1) throw new BusinessException("评价更新失败");
            }
            AiActionRequest saved = type == AiActionType.PRODUCT_REVIEW
                    ? aiActionMapper.latestReview(owner, message) : aiActionMapper.byMessage(owner, message);
            // 唯一键冲突只允许同一消息的原样重试，不能用新目标替换已经展示的内容。
            if (saved == null || !saved.conversationId().equals(conversation) || saved.actionType() != type
                    || !saved.targetId().equals(target) || !saved.parametersSnapshot().equals(raw)) {
                throw new BusinessException("无法创建或替换确认提案");
            }
            if (id.equals(saved.actionId())) audit(saved, null, "SYSTEM", "CREATE");

            return view(current(owner, saved.actionId()));
        });
    }

    /**
     * 取回历史卡时同步判定过期，无需依赖后台扫描已经执行。
     */
    public View get(String owner, String id) {
        return tx.execute(transaction -> view(current(owner, id)));
    }

    /**
     * 放弃仅影响待确认提案，不调用订单取消接口，也不能撤回已经提交的业务。
     */
    public View cancel(String owner, String id) {
        return tx.execute(transaction -> {
            var a = current(owner, id);
            // 取消动作
            return view(a.status() == PENDING_CONFIRMATION
                    ? change(a, CANCELLED, "CANCELLED", null, "USER", "CANCEL_PROPOSAL") : a);
        });
    }

    /**
     * execute 为本次事务是否取得执行权，不能仅根据数据库中显示的 EXECUTING 判断。
     */
    private record Claim(AiActionRequest action, boolean execute) {}

    /**
     * 确认动作归属用户并检查快照，不能仅依赖前端传入的快照，防止重放攻击。
     * @param owner 用户Id
     * @param id 动作Id
     * @return 动作视图
     */
    public View confirm(String owner, String id) {
        Claim claim = tx.execute(transaction -> {
            var a = current(owner, id);
            // 检查动作状态
            if (a.status() != PENDING_CONFIRMATION) {
                return new Claim(a, false);
            }
            // 若设置开启了mcp方式，则获取McpActionExecutor执行器，否则获取LocalActionExecutor执行器
            var executor = handlers.get(a.actionType());
            // 解码快照
            var snapshot = decode(a);
            // 复核快照
            if (snapshot == null || executor == null || !executor.allowed(owner, a.targetId(), snapshot)) {
                // 复核不通过时废弃旧提案，不能修补原快照后代替用户再次确认。
                return new Claim(change(a, FAILED, "RECONFIRM_REQUIRED", null, "USER", "VALIDATE"), false);
            }
            // 确认动作归属用户
            var claimed = change(a, EXECUTING, "EXECUTING", null, "USER", executor.toolName());
            return new Claim(claimed, claimed.status() == EXECUTING);
        });
        var a = claim.action();
        if (!claim.execute()) {
            return view(a);
        }
        // 行锁和确认事务都已结束。异常可能发生在业务已受理之后，不能立即宣告失败。
        return resolve(a, false);
    }

    /**
     * 查证只使用原业务号，不会在进程恢复、网络重试或重复确认时重新提交。
     * @param action 动作
     * @param lookup 是否查证
     */
    private View resolve(AiActionRequest action, boolean lookup) {
        // 执行动作
        var executor = handlers.get(action.actionType());
        if (executor == null) {
            throw new BusinessException("动作执行器未启用");
        }
        var snapshot = decode(action);
        long started = System.nanoTime();
        ActionExecutor.Outcome outcome = null;
        try {
            if (snapshot != null) {
                // 执行动作
                outcome = lookup ? executor.lookup(action) : executor.execute(action, snapshot);
            }
        } catch (RuntimeException uncertain) {
            LOG.warn("动作结果待核实，actionId={}，查证模式={}", action.actionId(), lookup);
        }
        // 即便调用超时后晚到的结果与后台查证并发，已确定的终态也不能再被覆盖。
        var result = outcome == null ? new ActionExecutor.Outcome(UNKNOWN, null) : outcome;
        View committed = tx.execute(transaction -> {
            var a = current(action.ownerId(), action.actionId());
            if (!a.status().accepts(result.status())) {
                return view(a);
            }
            if (a.businessResultId() != null && result.businessResultId() != null
                    && !a.businessResultId().equals(result.businessResultId())) {
                throw new BusinessException("业务结果编号不一致");
            }
            return view(change(a, result.status(), result.status().name(), result.businessResultId(),
                    "SYSTEM", lookup ? executor.lookupToolName() : executor.toolName()));
        });
        // 事务提交后才做只读关联。观测故障不能改变动作结果或触发第二次执行。
        try {
            String traceId = aiActionMapper.traceId(action.ownerId(), action.messageId());
            // 同一个动作可能先执行、后查证。分开记录这两种调用，避免把查证误算成再次执行业务。
            String mode = lookup ? "lookup" : "execute";
            LOG.info("AI traceId={} messageId={} event=action actionId={} type={} mode={} status={}",
                    traceId, action.messageId(), action.actionId(), action.actionType(), mode, committed.status());
            new AiTrace(meters, traceId, action.messageId(), started)
                    .span("action", action.actionType().name() + "_" + mode, committed.status().name(), started);
        } catch (RuntimeException ignored) {
            LOG.warn("AI action observation unavailable messageId={}", action.messageId());
        }
        return committed;
    }

    /**
     * 每批有上限，单条异常不阻塞其他用户。执行中断后只核查业务事实，无法确定时保持 UNKNOWN。
     */
    public void recoverDue() {
        for (var a : aiActionMapper.due()) {
            try {
                if (a.status() == PENDING_CONFIRMATION) {
                    get(a.ownerId(), a.actionId());
                } else if (aiActionMapper.reserveCheck(a) == 1) {
                    resolve(a, true);
                }
            } catch (RuntimeException unavailable) {
                LOG.warn("暂时无法恢复动作，actionId={}", a.actionId());
            }
        }
    }

    /**
     * 归属不同和动作不存在给出同样提示。取得锁后再读数据库时钟，防止排队期间过期。
     */
    private AiActionRequest current(String owner, String id) {
        requireOwner(owner);
        // 根据用户Id和动作Id加锁查询动作信息
        var a = aiActionMapper.lock(owner, id);
        if (a == null || !owner.equals(a.ownerId())) {
            throw new BusinessException("操作不存在或不可访问");
        }
        // 如果动作状态为待确认且已过期，则将状态更新为 EXPIRED
        if (a.status() == PENDING_CONFIRMATION && aiActionMapper.expired(id)) {
            return change(a, EXPIRED, "EXPIRED", null, "SYSTEM", "EXPIRE");
        }
        return a;
    }

    private static void requireOwner(String owner) {
        if (owner == null || owner.isBlank()) throw new BusinessException("缺少登录身份");
    }

    /**
     * 所有迁移经此入口。复核期间如果已过期，条件更新失败后只允许转为 EXPIRED。
     */
    private AiActionRequest change(AiActionRequest a, AiActionStatus next, String code, String businessId,
                                   String actor, String tool) {
        if (!a.status().accepts(next)) {
            throw new IllegalStateException("非法动作状态迁移");
        }
        // 更新动作状态,如果更新失败则检查是否过期，更新一定只有1条记录
        if (aiActionMapper.change(a, next, code, businessId) != 1) {
            if (a.status() == PENDING_CONFIRMATION && next != EXPIRED && aiActionMapper.expired(a.actionId())) {
                return change(a, EXPIRED, "EXPIRED", null, "SYSTEM", "EXPIRE");
            }
            throw new BusinessException("动作已更新，请刷新");
        }
        audit(a, a.status(), actor, tool);
        // 重新获取动作信息
        return aiActionMapper.lock(a.ownerId(), a.actionId());
    }

    /**
     * 审计写入失败必须回滚本次状态迁移。
     */
    private void audit(AiActionRequest a, AiActionStatus before, String actor, String tool) {
        if (aiActionMapper.audit(a.actionId(), before, actor, tool) != 1) {
            throw new IllegalStateException("动作审计失败");
        }
    }

    private static View view(AiActionRequest a) {
        return new View(a.actionId(), a.actionType(), a.status(), a.expiresAt().toInstant(ZoneOffset.UTC),
                decode(a), a.result());
    }

    /**
     * 对数据库原文复算，校验通过前不解析、不向前端展示。摘要仅辅助发现变化，权限仍由服务端校验。
     */
    static ActionSnapshot decode(AiActionRequest a) {
        if (a.snapshotVersion() != SCHEMA || !a.parametersHash().equals(digest(a.actionId(), a.ownerId(),
                a.conversationId(), a.messageId(), a.actionType(), a.targetId(), a.snapshotVersion(),
                a.businessRequestId(), a.parametersSnapshot()))) return null;
        try {
            return JSON.readValue(a.parametersSnapshot(), ActionSnapshot.class);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    /**
     * 用固定顺序 JSON 数组区分字段边界，避免自行拼接导致编号与正文产生歧义。
     */
    private static String digest(Object... fields) {
        try {
            byte[] bytes = encode(fields).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String encode(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new BusinessException("无法保存操作快照");
        }
    }
}
