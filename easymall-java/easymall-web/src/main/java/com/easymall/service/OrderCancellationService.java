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
import java.util.List;

/**
 * 取消目标解析只接收本人的主订单线索。浏览器只负责在已展示的主单中选择，
 * 支付组、金额、商品、截止时间均由服务端查回，不接受聊天文本和模型提供的业务事实。
 */
@Service
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "cancel-order-enabled"}, havingValue = "true")
public class OrderCancellationService {
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper;
    private final AiActionMapper aiActionMapper;
    private final AiActionService aiActionService;
    private final AiConversationService aiConversationService;
    private final ObjectMapper objectMapper;

    public OrderCancellationService(OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper, AiActionMapper aiActionMapper,
                                    AiActionService aiActionService, AiConversationService aiConversationService, ObjectMapper objectMapper) {
        this.orderInfoMapper = orderInfoMapper;
        this.aiActionMapper = aiActionMapper;
        this.aiActionService = aiActionService;
        this.aiConversationService = aiConversationService;
        this.objectMapper = objectMapper;
    }

    /**
     * 候选只展示该主单的小计，最终确认页重新展示整个支付组。
     * @param orderId 订单Id
     * @param title 订单标题
     * @param amount 订单金额
     */
    public record Candidate(String orderId, String title, BigDecimal amount) {}
    /**
     * 卡片包含动作编号和候选订单列表。动作编号为空时用户需要选择。
     * @param actionId 动作编号
     * @param candidates 候选订单列表
     */
    public record Card(String actionId, List<Candidate> candidates) {}

    /**
     * 给定编号时只查该笔。目标不明时展示候选，由用户选择，禁止模型按列表顺序代选。
     * @param message 用户消息
     * @param orderId 订单编号
     */
    public Card prepare(AgentMessage message, String orderId) {
        // 查询可取消的订单
        // 并校验用户Id和订单号再精确比较归属是否一致，避免数据库大小写规则导致选错目标
        var choices = candidates(message.getUserId(), orderId);
        // 没有候选时提示用户
        if (choices.isEmpty()) {
            throw new BusinessException("没有找到可取消的待付款订单，请核对主订单号和支付状态。");
        }
        // 只有候选有一笔时，自动选择该笔订单，避免用户看到空白卡片
        if (choices.size() == 1) {
            // 自动选择该笔订单，并返回卡片
            return new Card(propose(message, choices.getFirst()).actionId(), List.of());
        }
        // 展示候选订单，order转换为Candidate。最后返回供用户选择
        return new Card(null, choices.stream().map(order -> new Candidate(order.getOrderId(),
                order.getOrderItemList().getFirst().getProductName(), order.getAmount())).toList());
    }

    /**
     * 查询可取消的订单并用户Id和订单号再精确比较归属是否一致，避免数据库大小写规则导致选错目标。
     */
    private List<OrderInfo> candidates(String owner, String orderId) {
        // 查询可取消的订单
        return orderInfoMapper.cancelCandidates(owner, orderId).stream()
                .filter(o -> owner.equals(o.getUserId()) && (orderId == null || orderId.equals(o.getOrderId())))
                .filter(o -> o.getOrderItemList() != null && !o.getOrderItemList().isEmpty()
                        && o.getOrderItemList().getFirst().getOrderItemId() != null).toList();
    }

    /**
     * 查询用户之前是否已经选择过订单，以及对应的操作状态
     */
    public AiActionService.View selected(String owner, int messageId) {
        // 查询用户之前是否已经选择过订单，以及对应的操作状态
        var record = aiActionMapper.byMessage(owner, messageId);
        // 如果没有候选时提示用户，避免用户看到空白卡片，反之则返回已选择的操作状态
        return record == null ? null : aiActionService.get(owner, record.actionId());
    }

    /**
     * 选择不等于确认。以已完成的本人消息为候选白名单，禁止跨用户、跨消息替换目标。
     * @param owner 用户编号
     * @param messageId 消息编号
     * @param orderId 订单编号
     */
    public AiActionService.View select(String owner, int messageId, String orderId) {
        // 获取此对话的消息
        AgentMessage m = aiConversationService.read(owner, messageId);
        // 校验消息是否属于本人、是否已完成、是否为取消订单卡片
        if (!owner.equals(m.getUserId()) || !AgentMessageStatusEnum.COMPLETE.getStatus().equals(m.getStatus())
                || !UserIntentEnum.CANCEL_PROPOSAL.getKey().equals(m.getBizType())) {
            throw new BusinessException("请选择本人已完成的取消订单卡片");
        }
        try {
            // 解析消息中的卡片
            var cards = objectMapper.readValue(m.getAssistantMessage(), Card[].class);
            // 校验卡片是否属于本人、是否为取消订单卡片、是否包含所选订单
            if (cards.length != 1 || cards[0].actionId() != null || cards[0].candidates().stream()
                    .noneMatch(row -> orderId.equals(row.orderId()))) {
                throw new BusinessException("订单不在本次候选中");
            }
        } catch (JsonProcessingException invalid) {
            throw new BusinessException("请重新发起取消订单请求");
        }
        // 查询用户之前是否已经选择过订单，以及对应的操作状态
        var existing = selected(owner, messageId);
        // 如果用户之前已经选择过订单，则返回已选择的操作状态
        if (existing != null) {
            return existing;
        }
        // 查询可取消的订单并用户Id和订单号再精确比较归属是否一致
        var latest = candidates(owner, orderId);
        // 校验获取要取消的订单是否唯一
        if (latest.size() != 1) {
            throw new BusinessException("订单状态已变化，请重新查询");
        }
        // 返回拟订信息
        return propose(m, latest.getFirst());
    }

    /**
     * 只有完整快照可以用于确认。目标编号始终是本次实际受影响的整个支付组。
     * @param message 用户消息
     * @param order 订单
     * @return 拟订信息
     */
    private AiActionService.View propose(AgentMessage message, OrderInfo order) {
        // 获取支付组单号
        String payment = order.getPayOrderId();
        // 通过支付组单号获取支付组里的订单快照
        var snapshot = LocalCancellationExecutor.snapshot(message.getUserId(), payment, orderInfoMapper.cancellationGroup(payment, false));
        // 校验支付组状态和订单明细
        if (snapshot == null || snapshot.items().stream().noneMatch(i -> order.getOrderId().equals(i.orderId()))) {
            throw new BusinessException("支付组状态已变化或明细不完整，请在我的订单中核对。");
        }
        // 创建取消订单动作，并返回拟定信息
        return aiActionService.create(message.getUserId(), message.getConversationId(), message.getMessageId(),
                AiActionType.CANCEL_ORDER, payment, snapshot);
    }
}
