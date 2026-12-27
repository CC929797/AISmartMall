package com.easymall.service;

import com.easymall.action.*;
import com.easymall.entity.dto.OrderToolTarget;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.RefundRequestMapper;
import com.easymall.refund.RefundLine;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 聊天只负责展示候选和创建待确认提案。退款金额、数量及成交规格取自本人订单，
 * 不能把模型补出的编号、聊天历史中的编号或浏览器提交的金额用于资金操作。
 */
@Service
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "refund-enabled"}, havingValue = "true")
public class OrderRefundService {
    private final RefundRequestMapper refundRequestMapper;
    private final AiActionMapper aiActionMapper;
    private final AiActionService aiActionService;
    private final AiConversationService aiConversationService;
    private final ObjectMapper objectMapper;

    public OrderRefundService(RefundRequestMapper refundRequestMapper, AiActionMapper aiActionMapper,
                              AiActionService aiActionService, AiConversationService aiConversationService, ObjectMapper objectMapper) {
        this.refundRequestMapper = refundRequestMapper;
        this.aiActionMapper = aiActionMapper;
        this.aiActionService = aiActionService;
        this.aiConversationService = aiConversationService;
        this.objectMapper = objectMapper;
    }

    /**
     * 候选只向当前用户展示选择所需的信息。已有提案时卡片只保存动作号。
     * @param orderId 订单号
     * @param orderItemId 订单明细号
     * @param title 商品标题
     * @param specification 商品规格
     * @param quantity 数量
     * @param amount 金额
     */
    public record Candidate(String orderId, String orderItemId, String title, String specification, int quantity, BigDecimal amount) {}

    /**
     * 卡片
     * @param actionId 动作号
     * @param candidates 候选列表
     */
    public record Card(String actionId, List<Candidate> candidates) {}

    // 只匹配整句明确办理的请求。保留编号内部空格边界，避免把两个编号拼接成另一个人的订单线索。
    // 只有严格格式能生成目标。金额、拆件、否定和错误编号只用于解释限制，不能据此查单或建提案。
    private static final String PREFIX = "(?:请|麻烦)?(?:你)?(?:帮我|替我|给我|我要|我想要?|我需要|我)?(?:现在|直接)?";
    private static final String VERB = "(?:提交|发起|申请|办理|操作)?(?:一下)?退款(?:申请|一下)?";
    // 序号只允许作为完整编号的一部分。支持“订单号是…”等说法，不从混合句中截取第一串数字。
    private static final String LABEL = "(?:(?<label>商品明细|订单明细|子订单|明细|主订单|订单)(?:编号|号)?(?:是|为)?)?\\s*[:#]?\\s*";
    private static final String TARGET = LABEL + "(?<id>[A-Za-z0-9]{1,32}(?:_[1-9][0-9]{0,6})?)";
    private static final Pattern SIMPLE = Pattern.compile(PREFIX + "\\s*" + VERB);
    private static final List<Pattern> REQUESTS = targetedRequests(TARGET);

    /** 共用“编号在前、编号在后、编号在申请和退款之间”三种语序，保证格式提示与办理入口一致。 */
    private static List<Pattern> targetedRequests(String target) {
        return List.of(
                Pattern.compile(PREFIX + "(?:给|为|把|对)?\\s*" + target + "\\s*的?(?:进行|办理)?" + VERB),
                Pattern.compile(PREFIX + "\\s*" + VERB + "\\s*[:,]?\\s*" + target),
                Pattern.compile(PREFIX + "(?:申请|办理|发起)\\s*" + target + "\\s*的?退款"));
    }

    // 只在严格解析失败时使用。允许错误序号和多个编号，以便说明原因，绝不截取第一个编号办理。
    private static final String ID_SEPARATOR = "(?:\\s*[,、和及]\\s*|\\s+)";
    private static final List<Pattern> INVALID_TARGETS = targetedRequests(
            LABEL + "(?<ids>[A-Za-z0-9_]+(?:" + ID_SEPARATOR + "[A-Za-z0-9_]+)*)");
    private static final Pattern MULTIPLE_IDS = Pattern.compile(ID_SEPARATOR);

    // 否定只针对本轮，不推断用户已撤销先前提交的申请。整句匹配避免吞掉“退款进度”等咨询。
    private static final Pattern DECLINED = Pattern.compile(
            "(?:请|麻烦)?(?:你|我)?(?:现在|暂时|先)?(?:不要|不用|不需要|不想|不必|别|无需|不)"
            + "(?:再)?(?:给我|帮我|替我)?(?:给|为|对)?(?:" + TARGET + ")?" + VERB + "了?");
    // 只有明确写出金额单位或件数才按部分退款处理。纯数字可能是合法主订单号，不能推断为金额。
    private static final String NUMBER = "(?:[0-9]+(?:\\.[0-9]+)?|[零一二两三四五六七八九十百千万]+)";
    private static final Pattern PARTIAL = Pattern.compile(
            PREFIX + "\\s*(?:给|为|对)?(?:" + TARGET + ")?\\s*(?:只|仅)?(?:申请|办理)?退(?:款)?\\s*"
            + "(?:" + NUMBER + "\\s*(?:元|块钱?|件|个)|一部分|部分金额)(?:就好|就行)?");

    /**
     * 聊天入口需要区分三种结果。target 有值时允许查询候选，clarification 有值时只回复原因，
     * 两者都为空才交还普通问答。无编号的“我要退款”也有 target，只是其中的编号为空。
     */
    public record RefundInput(OrderToolTarget target, String clarification) {}

    /** 只读取本轮原话。保留编号间的空格，全角数字和标点统一后再判断，避免将两笔单号拼成一笔。 */
    public static RefundInput resolve(String raw) {
        if (raw == null || raw.length() > 160 || !raw.contains("退")) {
            return new RefundInput(null, null);
        }
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip().replaceFirst("[。!]+$", "").strip();
        var target = parseTarget(text);
        return new RefundInput(target, target == null ? clarification(text) : null);
    }

    /**
     * 只为无法办理且原因明确的原话提供纯文本说明。返回 null 表示继续原有分流，
     * 例如“怎么申请退款”“可以只退一件吗”和“退款进度”应交给教程、政策或订单查询。
     * 此方法不依赖退款功能开关，也不会触碰订单、历史提案或支付渠道。
     */
    private static String clarification(String text) {
        if (DECLINED.matcher(text).matches()) {
            return "好的，本次不会为你办理退款。";
        }
        if (PARTIAL.matcher(text).matches()) {
            return "当前仅支持按单条商品明细的实付小计退款，一次退该明细的全部件数，不能指定金额或拆件退款。";
        }
        // 严格解析已识别的主单、明细均无需提示。错误编号不能降级为无编号的“我要退款”。
        for (var pattern : INVALID_TARGETS) {
            var match = pattern.matcher(text);
            if (match.matches()) {
                if (MULTIPLE_IDS.matcher(match.group("ids")).find()) {
                    return "一次只能选择一条商品明细退款，请提供一个主订单号或一个完整的明细号。";
                }
                return "订单编号格式不正确。请从“我的订单”复制完整的主订单号或明细号，明细号格式为“主订单号_正整数序号”。";
            }
        }
        return null;
    }

    /** 保留原有校验入口。prepare 再次核对目标时，任何解释性回复都不能成为可办理的订单线索。 */
    public static OrderToolTarget parse(String raw) {
        return resolve(raw).target();
    }

    /** 无编号仅进入本人可退列表。指定主单或明细后严格限定在该范围，解析失败不得扩大查询。 */
    private static OrderToolTarget parseTarget(String text) {
        if (SIMPLE.matcher(text).matches()) {
            return new OrderToolTarget(null, null, null);
        }
        // 复杂匹配
        for (var pattern : REQUESTS) {
            // 匹配
            var match = pattern.matcher(text);
            // 如果匹配失败则继续下一轮循环
            if (!match.matches()) {
                continue;
            }
            // 获取编号和标签
            String id = match.group("id");
            String label = match.group("label");
            // 如果编号包含下划线则直接返回
            if (id.contains("_")) {
                return new OrderToolTarget(null, id, null);
            }
            // 如果标签包含“明细”或“子订单”则返回null
            if (label != null && (label.contains("明细") || label.equals("子订单"))) {
                return null;
            }
            // 返回结果
            return new OrderToolTarget(id, null, null);
        }
        return null;
    }

    /**
     * 准备退款候选
     * @param message 用户当前消息
     * @param target 用户退款目标
     * @return 退款候选卡片
     */
    public Card prepare(AgentMessage message, OrderToolTarget target) {
        // 再核对当前消息，防止其他入口传入模型猜测的目标，尤其不能在解析单号失败后查整个账户。
        if (target == null || !target.equals(parse(message.getUserMessage()))) {
            throw unavailable();
        }
        // 查询可退明细
        var lines = refundRequestMapper.refundableLines(message.getUserId(), target.orderId(), target.orderItemId(), false);
        // 如果没有可退明细则返回无结果
        if (lines.isEmpty()) {
            throw unavailable();
        }
        // 若只有一条可退明细则直接返回该明细，并创建动作
        if (lines.size() == 1) {
            return new Card(propose(message, lines.getFirst()).actionId(), List.of());
        }
        // 多条可退明细返回明细列表
        return new Card(null, lines.stream().map(line -> new Candidate(line.orderId(), line.orderItemId(),
                line.product(), line.specification(), line.quantity(), line.amount())).toList());
    }

    /**
     * 获取已选退款明细
     * 重进会话恢复本人已选明细，不能在同一条消息上再创建第二个动作。
     */
    public AiActionService.View selected(String owner, int messageId) {
        // 根据消息号查询动作
        var action = aiActionMapper.byMessage(owner, messageId);
        if (action == null) {
            return null;
        }
        if (action.actionType() != AiActionType.REFUND) {
            throw unavailable();
        }
        // 返回已选明细
        return aiActionService.get(owner, action.actionId());
    }

    /**
     * 选择退款明细
     * 以已落库的本人候选卡为白名单。前端只提交选中的明细号，选择后仍须单独确认。
     * @param owner 用户
     * @param messageId 消息号
     * @param itemId 明细号
     * @return 退款动作
     */
    public AiActionService.View select(String owner, int messageId, String itemId) {
        // 根据消息号查询用户当前消息
        var message = aiConversationService.read(owner, messageId);
        // 校验消息
        if (message == null || !owner.equals(message.getUserId())
                || !AgentMessageStatusEnum.COMPLETE.getStatus().equals(message.getStatus())
                || !UserIntentEnum.REFUND_PROPOSAL.getKey().equals(message.getBizType())
                || message.getAssistantMessage() == null) throw unavailable();
        try {
            // 解析卡片
            Card[] cards = objectMapper.readValue(message.getAssistantMessage(), Card[].class);
            // 校验卡片
            if (cards == null || cards.length != 1 || cards[0] == null || cards[0].actionId() != null
                    || cards[0].candidates() == null || cards[0].candidates().stream()
                    .noneMatch(row -> row != null && itemId != null && itemId.equals(row.orderItemId()))) throw unavailable();
        } catch (JsonProcessingException invalid) {
            throw unavailable();
        }
        // 校验已选明细
        var existing = selected(owner, messageId);
        // 如果已选明细存在则返回已选明细
        if (existing != null) {
            return existing;
        }
        // 查询可退明细
        var lines = refundRequestMapper.refundableLines(owner, null, itemId, false);
        if (lines.size() != 1 || !itemId.equals(lines.getFirst().orderItemId())) {
            throw unavailable();
        }
        // 创建退款动作
        return propose(message, lines.getFirst());
    }

    /**
     * 创建退款动作
     * @param message 用户当前消息
     * @param line 退款明细
     * @return 退款动作
     */
    private AiActionService.View propose(AgentMessage message, RefundLine line) {
        return aiActionService.create(message.getUserId(), message.getConversationId(), message.getMessageId(),
                AiActionType.REFUND, line.orderItemId(), line.snapshot());
    }

    /** 查无记录、越权、状态变化使用相同的提示，避免向其他用户暴露订单信息。 */
    private static BusinessException unavailable() {
        return new BusinessException("没有匹配的可退明细，请核对主订单号、明细号及退款状态。");
    }
}
