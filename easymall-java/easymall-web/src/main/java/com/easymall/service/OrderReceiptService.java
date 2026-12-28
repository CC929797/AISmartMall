package com.easymall.service;

import com.easymall.action.*;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * AI确认收货
 * 收货以主单为单位。聊天只能提出操作，候选点击只能确定主单，
 * 最终提交必须经过通用确认接口。模型和上一轮对话均不能补充订单编号。
 */
@Service
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "confirm-receipt-enabled"}, havingValue = "true")
public class OrderReceiptService {
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper;
    private final AiActionMapper aiActionMapper;
    private final AiActionService aiActionService;
    private final AiConversationService aiConversationService;
    private final ObjectMapper objectMapper;

    public OrderReceiptService(OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper, AiActionMapper aiActionMapper,
                               AiActionService aiActionService, AiConversationService aiConversationService, ObjectMapper objectMapper) {
        this.orderInfoMapper = orderInfoMapper;
        this.aiActionMapper = aiActionMapper;
        this.aiActionService = aiActionService;
        this.aiConversationService = aiConversationService;
        this.objectMapper = objectMapper;
    }

    /** null 请求表示普通聊天；请求存在但 orderId 为空才允许列本人候选。 */
    public record Request(String orderId) {}
    /** 候选金额只作选单参照。选择时按本人和主单重新获取完整明细，不信任页面传值。 */
    public record Candidate(String orderId, String title, BigDecimal amount) {}
    public record Card(String actionId, List<Candidate> candidates) {}

    private static final String PREFIX = "(?:请|麻烦)?(?:你)?(?:帮我|替我|给我|我要|我想要?|我需要|我)?\\s*";
    private static final String VERB = "确认(?:一下)?收货";
    private static final String ORDER = "(?:主?订单(?:编号|号)?(?:是|为)?)?\\s*[:#]?\\s*([A-Za-z0-9]{1,32})";
    private static final Pattern LIST = Pattern.compile(PREFIX + VERB);
    private static final Pattern BEFORE = Pattern.compile(PREFIX + "(?:给|为|把|对)?" + ORDER + "\\s*的?" + VERB);
    private static final Pattern MIDDLE = Pattern.compile(PREFIX + "确认\\s*" + ORDER + "\\s*收货");
    private static final Pattern AFTER = Pattern.compile(PREFIX + VERB + "\\s*[:,]?\\s*" + ORDER);
    private static final Pattern DECLINED = Pattern.compile(
            "(?:请|我)?(?:暂时|先)?(?:不要|别|不用|不想|不必|不)(?:帮我|替我|给我)?(?:给|为)?(?:"
                    + ORDER + "\\s*)?" + VERB + "了?");

    /** 否定只表达本次不办理，不能声称已经撤销之前的卡片或已经完成的收货。 */
    public static boolean declined(String raw) {
        return raw != null && raw.length() <= 160 && raw.contains("收货") && DECLINED.matcher(normalize(raw)).matches();
    }

    private static String normalize(String raw) {
        return Normalizer.normalize(raw, Normalizer.Form.NFKC).strip().replaceFirst("[。!]+$", "").strip();
    }

    /**
     * 提取是否确认收货的请求。
     * 整句匹配，保留内部空格。多编号、明细号、否定、教程及“确认收货后还能退款吗”都不能触发查询。
     */
    public static Request parse(String raw) {
        if (raw == null || raw.length() > 160 || !raw.contains("收货")) {
            return null;
        }
        String text = normalize(raw);
        if (LIST.matcher(text).matches()) {
            return new Request(null);
        }
        for (var pattern : List.of(BEFORE, MIDDLE, AFTER)) {
            var matcher = pattern.matcher(text);
            if (matcher.matches()) {
                return new Request(matcher.group(1));
            }
        }
        return null;
    }

    /**
     * 开始执行，获取待收货订单。
     * 同一主单下可有不同规格。以主单分组并保持查询顺序，只有一笔时直接展示全部待收商品。
     * @param message 消息
     * @param request request类存储的是提取到的订单Id
     */
    public Card prepare(AgentMessage message, Request request) {
        // 核验请求是否为空或解析后的订单Id与请求中的订单Id不一致
        if (request == null || !request.equals(parse(message.getUserMessage()))) {
            throw unavailable();
        }
        // 获取待收货订单
        var lines = orderInfoMapper.receiptLines(message.getUserId(), request.orderId());
        // 核验订单是否存在
        if (lines.isEmpty()) {
            throw unavailable();
        }
        // 转换订单明细为候选列表
        var groups = lines.stream().collect(Collectors.groupingBy(ActionSnapshot.Item::orderId,
                LinkedHashMap::new, Collectors.toList()));
        // 核验订单Id和明细是否一致
        if (request.orderId() != null && (groups.size() != 1 || !groups.containsKey(request.orderId()))) {
            throw unavailable();
        }
        // 如果只有一笔订单，则直接返回该订单的全部待收商品
        if (groups.size() == 1) {
            // 直接返回该订单的全部待收商品，并开启自动确认动作任务
            return new Card(propose(message, lines).actionId(), List.of());
        }
        // 多笔订单时，返回候选列表
        var choices = groups.entrySet().stream().map(entry -> {
            var items = entry.getValue();
            String title = items.getFirst().product() + (items.size() > 1 ? " 等 " + items.size() + " 条明细" : "");
            return new Candidate(entry.getKey(), title,
                    items.stream().map(ActionSnapshot.Item::amount).reduce(BigDecimal.ZERO, BigDecimal::add));
        }).toList();
        return new Card(null, choices);
    }

    /**
     * 刷新只查原动作，不能延期或把已放弃的卡片重新置为待确认。
     */
    public AiActionService.View selected(String owner, int messageId) {
        var action = aiActionMapper.byMessage(owner, messageId);
        if (action == null) {
            return null;
        }
        if (action.actionType() != AiActionType.CONFIRM_RECEIPT) {
            throw unavailable();
        }
        return aiActionService.get(owner, action.actionId());
    }

    /**
     * 必须从本人已完成的收货消息中选单。即使同为本人的其他订单，也不能替换原卡候选。
     */
    public AiActionService.View select(String owner, int messageId, String orderId) {
        // 获取消息
        var message = aiConversationService.read(owner, messageId);
        // 核验消息是否存在且属于本人
        if (message == null || !owner.equals(message.getUserId()) || orderId == null
                || !AgentMessageStatusEnum.COMPLETE.getStatus().equals(message.getStatus())
                || !UserIntentEnum.RECEIPT_PROPOSAL.getKey().equals(message.getBizType())
                || message.getAssistantMessage() == null) throw unavailable();
        try {
            // 解析消息内容，并拷贝为候选列表
            Card[] cards = objectMapper.readValue(message.getAssistantMessage(), Card[].class);
            // 核验候选列表是否为空或长度不为1或候选列表中无指定订单
            if (cards == null || cards.length != 1 || cards[0] == null || cards[0].actionId() != null
                    || cards[0].candidates() == null || cards[0].candidates().stream()
                    .noneMatch(row -> row != null && orderId.equals(row.orderId()))) {
                throw unavailable();
            }
        } catch (JsonProcessingException invalid) {
            throw unavailable();
        }
        // 获取原动作
        var previous = selected(owner, messageId);
        // 若此对话无原动作，则创建新动作
        if (previous != null) {
            return previous;
        }
        // 再次获取待收货订单,避免在确认选择的时候订单状态发生改变
        var lines = orderInfoMapper.receiptLines(owner, orderId);
        if (lines.isEmpty() || lines.stream().anyMatch(line -> !orderId.equals(line.orderId()))) {
            throw unavailable();
        }
        // 创建新动作
        return propose(message, lines);
    }

    /** 提案只锁定展示的内容，尚未修改订单。并发选择由消息唯一键保证只能选定一次。 */
    private AiActionService.View propose(AgentMessage message, List<ActionSnapshot.Item> lines) {
        return aiActionService.create(message.getUserId(), message.getConversationId(), message.getMessageId(),
                AiActionType.CONFIRM_RECEIPT, lines.getFirst().orderId(), LocalReceiptExecutor.snapshot(lines));
    }

    /** 不区分订单不存在、属于他人、尚未发货或正在退款，避免暴露他人的订单状态。 */
    private static BusinessException unavailable() {
        return new BusinessException("没有匹配的待收货订单，请核对主订单号、发货及退款状态。");
    }
}
