package com.easymall.service;

import com.easymall.component.shopping.ShoppingSessionState;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.PageSize;
import com.easymall.entity.enums.ResponseCodeEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.AiConversation;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.vo.PaginationResultVO;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiConversationMapper;
import com.easymall.validation.AiCommentInputs;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 管理购物助手的会话归属、历史查询和消息受理。
 * <p>每个会话只有一个活动消息位置，由会话表的 active_message_id 记录。
 * 受理和终结都先锁定会话行，再读写消息表，并在同一个事务中更新两张表。
 * 因此同一会话的请求可以依次检查当前状态，不同会话可以独立受理。</p>
 */
@Service
@Slf4j
public class AiConversationService {
    /** 导购状态用显式的版本字段演进。读取不认识的版本时由旧会话逻辑接续或询问用户。 */
    private static final ObjectMapper SHOPPING_STATE_JSON = new ObjectMapper();
    static final String TIMEOUT_TEXT = "回答超时，请重新发送。";
    static final String TIMEOUT_CODE = "EXECUTION_TIMEOUT";
    private final AiConversationMapper conversations;
    private final AgentMessageService messages;

    public AiConversationService(AiConversationMapper conversations, AgentMessageService messages) {
        this.conversations = conversations;
        this.messages = messages;
    }

    /**
     * 为当前登录用户创建一个独立的空会话，标题为空时使用「新会话」。
     *
     * @param owner 从登录态取得的用户 ID
     * @param title 用户填写的会话标题
     * @return 数据库中的会话，含创建时间和更新时间
     */
    @Transactional
    public AiConversation create(String owner, String title) {
        AiConversation conversation = new AiConversation();
        conversation.setConversationId(UUID.randomUUID().toString());
        conversation.setOwnerId(owner);
        conversation.setTitle(title == null || title.isBlank() ? "新会话" : title.strip());
        conversations.insert(conversation);

        // 回读新行，取得数据库生成的时间和默认状态。
        return lockOwned(owner, conversation.getConversationId());
    }

    /**
     * 查询该用户的会话，包含仍可阅读的归档会话，按最近更新时间排列。
     *
     * @param owner 从登录态取得的用户 ID
     * @return 本人的会话列表
     */
    public List<AiConversation> list(String owner) {
        return conversations.listOwned(owner);
    }

    /**
     * 加载指定会话的分页历史，以消息 ID 从大到小返回。
     *
     * @param owner 从登录态取得的用户 ID
     * @param conversationId 会话 ID。旧版调用省略时仅查询该用户的「历史会话」
     * @param page 页码
     * @param maxId 分页时固定的消息 ID 上界，含该 ID，避免新消息改变后续页的位置
     * @return 供页面展示的历史，包含活动消息和各种终态
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaginationResultVO<AgentMessage> history(String owner, String conversationId, Integer page, Integer maxId) {
        // 根据会话 ID 获取会话，或根据用户 ID 获取历史会话
        String id = conversationId == null ? conversations.legacyId(owner) : requireUuid(conversationId);
        if (id == null) {
            return new PaginationResultVO<>(0, PageSize.SIZE15.getSize(), 1, 1, List.of());
        }
        // 先核对归属并回收过期的活动消息，第一页才能拿到修正后的状态。
        reclaimExpired(lockOwned(owner, id));
        AgentMessageQuery query = scopedQuery(owner, id);
        query.setOrderBy("message_id desc");
        query.setPageNo(page);
        query.setMaxMessageId(maxId);

        return messages.findListByPage(query);
    }

    /**
     * 将会话设为归档，原有消息仍可查询。
     * 归档和发送使用同一把会话行锁。若仍有未超期的回答，提示用户先等待或取消。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void archive(String owner, String id) {
        AiConversation conversation = lockOwned(owner, requireUuid(id));
        if (reclaimExpired(conversation)) {
            throw new BusinessException("请等当前回答结束，或先停止回答再归档。");
        }

        // 归档会话
        conversations.archive(conversation.getConversationId());
    }

    /**
     * 在事务内受理一条提问。按用户、会话、请求 ID 查重，保存消息后占用当前会话。
     * 锁定会话后再查请求记录，使同一会话内并发到达的重试能读到第一次提交的结果。
     *
     * @param owner 从登录态取得的用户 ID
     * @param conversationId 客户端选择的会话 ID
     * @param requestId 客户端为本次发送生成的 UUID，网络重试沿用该值
     * @param text 用户输入的文本内容
     * @param timeout 执行期限，用于计算活动消息的截止时间
     * @return 消息快照以及调用方是否需要启动模型
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Acceptance accept(String owner, String conversationId, String requestId, String text, Duration timeout) {
        return accept(owner, conversationId, requestId, text, timeout, () -> {});
    }

    /**
     * 受理事务先检查归属、幂等和会话占用，再为符合条件的新请求申请本实例容量。
     * 容量申请成功后才写入消息和活动位置。执行服务在事务失败时归还预留的容量。
     *
     * @param owner 从登录态取得的用户 ID
     * @param conversationId 客户端选择的会话 ID
     * @param requestId 同一次发送在重试时沿用的请求 ID
     * @param text 本次提问
     * @param timeout 用于生成并持久化总截止时间
     * @param reserveCapacity 本地准入检查，超过限额时抛出繁忙异常
     * @return 已保存的消息以及是否需要启动执行
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Acceptance accept(String owner, String conversationId, String requestId, String text, Duration timeout,
                             Runnable reserveCapacity) {
        AiCommentInputs.requireMessage(owner, text);
        String id;
        String key;
        if (conversationId == null && requestId == null) {
            // 两个参数都缺省才走旧版兼容分支。历史会话按用户唯一创建，旧请求的 ID 由后端生成。
            conversations.ensureLegacy(owner, UUID.randomUUID().toString());
            id = conversations.legacyId(owner);
            key = UUID.randomUUID().toString();
        } else {
            id = requireUuid(conversationId);
            key = requireUuid(requestId);
        }
        AiConversation conversation = lockOwned(owner, id);
        // 检查会话是否被占用
        boolean busy = reclaimExpired(conversation);

        // 先判断是否为已受理的重试，再检查会话能否接收新请求。相同 ID 和相同正文返回原消息。
        AgentMessage original = findRequest(owner, id, key);
        // 如果存在相同 ID 的消息，则返回原消息
        // 防止同一次发送因为网络重试而执行两遍
        if (original != null) {
            if (!Objects.equals(original.getUserMessage(), text)) {
                throw new BusinessException(ResponseCodeEnum.CODE_601.getCode(), "该请求 ID 已用于另一条消息。");
            }
            return new Acceptance(original, false);
        }
        // 检查会话是否已归档
        if (conversation.isArchived()) {
            throw new BusinessException("已归档会话无法发送新消息。");
        }
        // 检查会话是否被占用
        if (busy) {
            throw new BusinessException("当前会话正在回答，请稍后再试。");
        }
        // 查重已完成，此处只给新任务预留名额。失败时事务会退出，避免留下新的回答中记录。
        reserveCapacity.run();
        // 先保存消息以获得自增 ID，再将这个 ID 写入活动位置。两次写入随事务一起提交或回滚。
        AgentMessage message = messages.saveMessage(owner, text, id, key, Date.from(Instant.now().plus(timeout)));
        // 有新对话的加入所以占用会话，绑定此对话的消息 ID
        conversations.occupy(id, message.getMessageId());

        return new Acceptance(message, true);
    }

    /**
     * 查询本人消息的当前状态。前端错过 WebSocket 终态时可用它取得已保存的结果。
     * 遇到活动消息时先尝试回收超时占用，再读一次消息，以便返回最新状态。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentMessage read(String owner, Integer messageId) {
        // 根据用户和消息 ID 获取消息
        AgentMessage message = ownedMessage(owner, messageId);
        if (active(message)) {
            reclaimExpired(lockOwned(owner, message.getConversationId()));
            return ownedMessage(owner, messageId);
        }
        return message;
    }

    /**
     * 用会话与请求 ID 恢复发送结果。返回空表示该请求在此会话中尚无受理记录。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentMessage readByRequest(String owner, String conversationId, String clientRequestId) {
        // 校验conversationId
        String id = requireUuid(conversationId);
        // 校验 clientRequestId
        String key = requireUuid(clientRequestId);
        // 尝试把正在执行的消息回收
        reclaimExpired(lockOwned(owner, id));
        return findRequest(owner, id, key);
    }

    /**
     * 阶段启动前只读核对消息是否仍处于回答中，且活动位置仍指向该消息。
     * 检查结束后再访问模型或业务服务，外部调用期间无需持有会话行锁。
     */
    public boolean isExecutionActive(AgentMessage message) {
        return messages.isExecutionActive(message);
    }

    /**
     * 读取一批超期候选。候选查询期间未加会话行锁，消息可能同时被正常完成或取消。
     */
    List<AgentMessage> findExpiredExecutions(int limit) {
        return messages.findExpiredExecutions(limit);
    }

    /**
     * 对一条超期候选尝试写入超时终态。
     * 先锁定会话并确认活动消息及截止时间，再按预期回答中状态更新。
     * 写入成功时在同一事务中释放对应会话位置，调用方据此决定是否发通知。
     *
     * @param candidate 恢复扫描读取的已超期消息
     * @return 本次调用是否写入了超时终态
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean recoverExpired(AgentMessage candidate) {
        AiConversation conversation = lockOwned(candidate.getUserId(), candidate.getConversationId());
        if (!Objects.equals(conversation.getActiveMessageId(), candidate.getMessageId())
                || candidate.getExecutionDeadlineAt() == null || candidate.getExecutionDeadlineAt().after(new Date())) {
            return false;
        }
        boolean finished = messages.finishMessage(candidate.getUserId(), candidate.getMessageId(),
                AgentMessageStatusEnum.TIMED_OUT, null, TIMEOUT_TEXT, null, TIMEOUT_CODE);
        if (finished) conversations.release(candidate.getConversationId(), candidate.getMessageId());
        return finished;
    }

    /**
     * 尝试取消本人会话的指定消息。
     * 消息还处于回答中且仍占用会话时，才写入取消终态并释放占用。
     * 完成或失败已先提交时，返回数据库现有的结果，由调用方决定是否发布取消事件。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Cancellation cancel(String owner, String conversationId, Integer messageId) {
        // 根据用户和消息 ID 获取消息
        AgentMessage stored = ownedMessage(owner, messageId);
        // 获取会话 ID
        String id = stored.getConversationId();
        if (conversationId != null && !id.equals(requireUuid(conversationId))) {
            throw new BusinessException(ResponseCodeEnum.CODE_404);
        }
        AiConversation conversation = lockOwned(owner, id);
        // 会话行锁保护活动 ID，消息条件更新保护回答中的状态，两项均匹配才算取消成功。
        // 判断是否为此会话占用的对话并修改此对话的状态
        boolean cancelled = Objects.equals(conversation.getActiveMessageId(), messageId) && messages.cancelMessage(owner, messageId);
        if (cancelled) {
            // 如果取消对话成功，则释放会话占用
            conversations.release(id, messageId);
        }

        return new Cancellation(ownedMessage(owner, messageId), cancelled);
    }

    /**
     * 持久化异步执行的完成、失败或超时结果，并在同一事务中释放活动位置。
     * 只有仍占用会话的消息可以参与终态更新，防止旧任务回调影响后来受理的消息。
     *
     * @return 本次是否写入终态，执行服务据此决定是否发送 WebSocket 事件
     */
    @Transactional
    public boolean finish(AgentMessage message, AgentMessageStatusEnum status, String bizType,
                          String text, String bizData, String errorCode) {
        return finish(message, status, bizType, text, bizData, errorCode, null);
    }

    /**
     * 消息终态与导购状态同时提交。先检查活动消息、再更新处于执行中的消息，
     * 两项检查通过且结果完成时才推进状态。因此取消、失败与迟到回调都不能替换已展示的列表。
     */
    @Transactional
    public boolean finish(AgentMessage message, AgentMessageStatusEnum status, String bizType,
                          String text, String bizData, String errorCode, ShoppingSessionState shoppingState) {
        AiConversation conversation = lockOwned(message.getUserId(), message.getConversationId());
        if (!Objects.equals(conversation.getActiveMessageId(), message.getMessageId())) {
            return false;
        }
        boolean finished = messages.finishMessage(message.getUserId(), message.getMessageId(),
                status, bizType, text, bizData, errorCode);
        if (finished) {
            if (status == AgentMessageStatusEnum.COMPLETE && shoppingState != null) {
                // 保存导购状态，供给后续对话中进行查询
                conversations.saveShoppingState(message.getUserId(), message.getConversationId(), message.getMessageId(),
                        encodeShoppingState(shoppingState));
            }
            // 释放会话占用
            conversations.release(message.getConversationId(), message.getMessageId());
        }
        return finished;
    }

    /**
     * 只读取同一用户当前活动会话上的状态，独立于模型历史的 Token 预算。
     */
    public ShoppingSessionState loadShoppingState(AgentMessage message) {
        // 读取上一轮的导购状态
        String saved = conversations.readShoppingState(message.getUserId(), message.getConversationId(), message.getMessageId());
        if (saved == null) {
            return null;
        }
        try {
            var state = SHOPPING_STATE_JSON.readValue(saved, ShoppingSessionState.class);
            return state != null && state.schemaVersion() == ShoppingSessionState.VERSION && state.query() != null
                    && state.query().requirement() != null && state.latest() != null && state.latest().positions() != null ? state : null;
        } catch (JsonProcessingException invalidState) {
            // 日志不记录用户原话、状态正文或价格快照，保留消息编号供定位。
            log.warn("导购状态无法读取 messageId={}", message.getMessageId());
            return null;
        }
    }

    /**
     * 序列化失败会回滚终态事务，避免消息已经显示为完成而导购状态仍停在上一轮。
     */
    private static String encodeShoppingState(ShoppingSessionState state) {
        try {
            return SHOPPING_STATE_JSON.writeValueAsString(state);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("导购状态序列化失败", exception);
        }
    }

    /**
     * 在已持有会话行锁的事务内检查活动位置。截止时间随消息持久化，
     * 因此重新启动后，处理历史查询、状态查询或发送时也能识别已超期的占用。
     *
     * @return 仍有未超期的活动消息时为 true。无占用或已清理时为 false
     */
    private boolean reclaimExpired(AiConversation conversation) {
        // 获取活动消息 ID，查询该会话是否仍有活动消息
        Integer messageId = conversation.getActiveMessageId();
        if (messageId == null) {
            return false;
        }
        // 根据消息 ID 获取消息
        AgentMessage message = messages.getAgentMessageByMessageId(messageId);
        String owner = conversation.getOwnerId();
        String id = conversation.getConversationId();
        // 校验消息归属和会话 ID
        if (message != null && owner.equals(message.getUserId()) && id.equals(message.getConversationId())
                && active(message)) {
            Date deadline = message.getExecutionDeadlineAt();
            if (deadline != null && deadline.after(new Date())) {
                return true;
            }
            // 仅对仍属于该用户、该会话且处于回答中的消息写入超时。
            messages.finishMessage(owner, messageId, AgentMessageStatusEnum.TIMED_OUT, null,
                    TIMEOUT_TEXT, null, TIMEOUT_CODE);
        }
        // 消息已终结、已缺失或归属异常时，也可以清理该会话残留的活动位置。
        conversations.release(id, messageId);
        return false;
    }

    /**
     * 根据用户 ID 和会话 ID 定位会话并加行锁，锁随事务提交或回滚释放。
     * 查无记录和非本人会话统一返回 404，避免向其他用户暴露会话是否存在。
     *
     * @param owner 会话所有者
     * @param id 会话 ID
     * @return 锁定的会话
     */
    private AiConversation lockOwned(String owner, String id) {
        AiConversation conversation = conversations.lockOwned(owner, id);
        if (conversation == null || !owner.equals(conversation.getOwnerId())) {
            throw new BusinessException(ResponseCodeEnum.CODE_404);
        }
        return conversation;
    }

    /**
     * 按主键查找后核对消息所有者和会话字段，消息查询及取消共用这一检查。
     */
    private AgentMessage ownedMessage(String owner, Integer messageId) {
        AiCommentInputs.requireMessageId(owner, messageId);
        AgentMessage message = messages.getAgentMessageByMessageId(messageId);
        if (message == null || !owner.equals(message.getUserId()) || message.getConversationId() == null) {
            throw new BusinessException(ResponseCodeEnum.CODE_404);
        }
        return message;
    }

    /** NORMAL 是消息已受理且尚未写入终态时的状态。 */
    private static boolean active(AgentMessage message) {
        return AgentMessageStatusEnum.NORMAL.getStatus().equals(message.getStatus());
    }

    /**
     * 历史查询和重复请求查询同时带上所有者、会话两个条件。
     * @param owner 所有者
     * @param id 会话 ID
     */
    private static AgentMessageQuery scopedQuery(String owner, String id) {
        AgentMessageQuery query = new AgentMessageQuery();
        query.setUserId(owner);
        query.setConversationId(id);
        return query;
    }

    private AgentMessage findRequest(String owner, String id, String requestId) {
        AgentMessageQuery query = scopedQuery(owner, id);
        query.setClientRequestId(requestId);
        List<AgentMessage> matches = messages.findListByParam(query);
        return matches.isEmpty() ? null : matches.getFirst();
    }

    /**
     * 将合法的 UUID 统一转换成带连字符的小写形式，供数据库精确匹配。
     */
    private static String requireUuid(String value) {
        if (value != null && value.length() == 36) {
            try {
                String canonical = UUID.fromString(value).toString();
                if (canonical.equalsIgnoreCase(value)) {
                    return canonical;
                }
            } catch (IllegalArgumentException ignored) {
                // 非法格式统一按参数错误返回。
            }
        }
        throw new BusinessException(ResponseCodeEnum.CODE_600);
    }

    /**
     * @param message 已保存的消息，重试时为原请求的当前快照
     * @param startExecution 只有新请求成功占用会话时为 true
     */
    public record Acceptance(AgentMessage message, boolean startExecution) {}

    /**
     * @param message 处理后的数据库消息快照
     * @param cancelled 本次调用是否成功写入取消终态
     */
    public record Cancellation(AgentMessage message, boolean cancelled) {}
}
