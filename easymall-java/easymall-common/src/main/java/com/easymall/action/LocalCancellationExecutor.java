package com.easymall.action;

import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.service.OrderInfoService;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.easymall.action.AiActionStatus.*;

/**
 * 只处理待付款订单。主订单号是用户选择的线索，支付组才是商城关单的真实影响范围。
 * 同一份快照构造逻辑用于展示、确认前校验及关单事务内的最终校验，禁止只匹配第一件商品。
 */
public final class LocalCancellationExecutor implements ActionExecutor {
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orders;
    private final OrderInfoService service;

    public LocalCancellationExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, OrderInfoService service) {
        this.orders = orders;
        this.service = service;
    }

    @Override
    public AiActionType type() {
        return AiActionType.CANCEL_ORDER;
    }
    @Override
    public String toolName() {
        return "local.cancelPaymentGroup";
    }

    /**
     * 构造关单凭据快照。
     * 过滤已付款、缺少固定截止时间的历史订单和归属异常的支付组。列表由 SQL 按主单、明细编号排序。
     * @param owner 用户编号。
     * @param payment 支付组编号。
     * @param group 待关订单列表。
     */
    public static ActionSnapshot snapshot(String owner, String payment, List<OrderInfo> group) {
        // 校验用户Id、支付组Id和订单列表
        if (owner == null || owner.isBlank() || payment == null || payment.isBlank() || group.isEmpty()) {
            return null;
        }
        // 构造快照的订单明细
        var items = new ArrayList<ActionSnapshot.Item>();
        // 获取当前时间
        long now = System.currentTimeMillis();
        // 遍历要关的订单列表
        for (OrderInfo order : group) {
            if (!owner.equals(order.getUserId()) || !payment.equals(order.getPayOrderId())
                    || !Objects.equals(group.getFirst().getPayScene(), order.getPayScene())
                    || !OrderStatusEnum.WAIT_PAYMENT.getStatus().equals(order.getOrderStatus())
                    || order.getPaymentExpiresAt() == null || order.getPaymentExpiresAt().getTime() <= now
                    || order.getOrderItemList() == null || order.getOrderItemList().isEmpty()) {
                return null;
            }
            // 订单金额初始化
            BigDecimal total = BigDecimal.ZERO;
            // 遍历订单明细
            for (var item : order.getOrderItemList()) {
                // 校验订单明细
                if (item.getOrderItemId() == null || item.getBuyCount() == null || item.getBuyCount() <= 0
                        || item.getItemAmount() == null || item.getItemAmount().signum() < 0) {
                    return null;
                }
                // itemAmount 已包含购买数量，不能二次乘上数量，否则确认页展示金额会偏高。
                total = total.add(item.getItemAmount());
                // 添加订单明细到快照
                items.add(new ActionSnapshot.Item(order.getOrderId(), item.getOrderItemId(), item.getProductName(),
                        item.getPropertyInfo(), item.getBuyCount(), item.getItemAmount()));
            }
            // 校验订单金额
            if (order.getAmount() == null || total.compareTo(order.getAmount()) != 0) {
                return null;
            }
        }
        // 构造并返回快照
        return new ActionSnapshot("cancel-group-v1", items, "CNY", null, null, null);
    }

    @Override
    public boolean allowed(String owner, String target, ActionSnapshot expected) {
        return matchesCurrentGroup(orders, owner, target, expected);
    }

    /**
     * 两种执行器在 Web 提案和确认阶段共用同一份只读校验。远程执行器无需持有本地关单服务。
     * @param orders 订单数据访问对象。
     * @param owner 用户编号。
     * @param target 支付组编号。
     * @param expected 预期的关单凭据。
     * @return 是否匹配。
     */
    static boolean matchesCurrentGroup(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders,
                                       String owner, String target, ActionSnapshot expected) {
        return expected != null && expected.equals(snapshot(owner, target, orders.cancellationGroup(target, false)));
    }

    /** 已取得执行权才进入原订单服务。支付渠道异常不能凭一次调用的返回值推断已经归还库存。 */
    @Override
    public Outcome execute(AiActionRequest action, ActionSnapshot snapshot) {
        try {
            // 提交关单
            return outcome(service.cancelConfirmed(action, snapshot));
        } catch (ChangedBeforeClose conflict) {
            // 只有明确在提交关单前拒绝才算失败。渠道超时等异常继续交给工作流按 UNKNOWN 处理。
            return new Outcome(FAILED, null);
        }
    }

    /** 避免用一个虚构的订单状态表示校验冲突，也避免把未执行的业务误标为成功。 */
    public static final class ChangedBeforeClose extends RuntimeException {}

    /** 查证只读取原支付组。没有本动作的关单凭据时，不将别的页面或超时任务的关单归功于它。 */
    @Override
    public Outcome lookup(AiActionRequest action) {
        if (!action.targetId().equals(action.businessResultId())) {
            return new Outcome(UNKNOWN, null);
        }
        var group = orders.cancellationGroup(action.targetId(), false);
        if (group.isEmpty() || group.stream().anyMatch(order -> !action.ownerId().equals(order.getUserId())
                || !Objects.equals(group.getFirst().getOrderStatus(), order.getOrderStatus()))) {
            return new Outcome(UNKNOWN, null);
        }
        return outcome(OrderStatusEnum.getByStatus(group.getFirst().getOrderStatus()));
    }

    /** 已取消才算成功。待关单交由现有支付补偿任务推进，支付抢先成功时本次取消失败。 */
    private static Outcome outcome(OrderStatusEnum state) {
        if (state == OrderStatusEnum.CANCELLED) {
            return new Outcome(SUCCEEDED, null);
        }
        if (state == null || state == OrderStatusEnum.CANCEL_PENDING || state == OrderStatusEnum.CLOSE_PENDING)
            return new Outcome(UNKNOWN, null);
        return new Outcome(FAILED, null);
    }
}
