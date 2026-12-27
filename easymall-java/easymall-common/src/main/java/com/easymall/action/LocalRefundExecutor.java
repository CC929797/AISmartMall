package com.easymall.action;

import com.easymall.mappers.RefundRequestMapper;
import com.easymall.refund.RefundService;
import com.easymall.refund.RefundStatus;

import static com.easymall.action.AiActionStatus.*;

/**
 * 本地模式和 MCP 服务端共同使用的明细退款执行器。这里只负责把已确认动作交给原退款服务，
 * 资金、库存及渠道补偿仍由 RefundService 管理，聊天服务和动作恢复任务均不直接接触支付渠道。
 */
public final class LocalRefundExecutor implements ActionExecutor {
    private final RefundRequestMapper requests;
    private final RefundService refunds;

    public LocalRefundExecutor(RefundRequestMapper requests, RefundService refunds) {
        this.requests = requests;
        this.refunds = refunds;
    }

    @Override
    public AiActionType type() {
        return AiActionType.REFUND;
    }
    @Override
    public String toolName() {
        return "local.refundOrderItem";
    }
    @Override
    public String lookupToolName() {
        return "local.lookupRefund";
    }

    /** 提案与确认时只读检查。远程执行器也只需依赖该 Mapper，无需持有本地退款服务。 */
    static boolean matches(RefundRequestMapper requests, String owner, String itemId, ActionSnapshot expected) {
        if (itemId == null || expected == null || expected.items().size() != 1) return false;
        var lines = requests.refundableLines(owner, null, itemId, false);
        return lines.size() == 1 && lines.getFirst().snapshot().equals(expected);
    }

    @Override
    public boolean allowed(String owner, String target, ActionSnapshot expected) {
        return matches(requests, owner, target, expected);
    }

    /**
     * 执行退款动作。
     * @param action 动作
     * @param snapshot 快照
     * @return 结果
     */
    @Override
    public Outcome execute(AiActionRequest action, ActionSnapshot snapshot) {
        // 仅消费工作流已领取的本人动作，且数据库原文复算出的快照必须与执行参数一致。
        if (action.actionType() != type() || action.status() != EXECUTING || snapshot == null
                || !snapshot.equals(AiActionService.decode(action))) throw new SecurityException("退款动作无效");
        try {
            // 退款服务会自动检查动作和快照是否一致，不一致则忽略本动作。
            // 提交动作到退款服务，并执行退款并返回退款结果
            return result(refunds.applyConfirmed(action, snapshot).status());
        } catch (RefundService.ChangedBeforeRefund conflict) {
            // 原请求已存在时，另一线程可能刚刚提交，不能将并发竞争误报为资金失败。
            return requests.findByRequest(action.ownerId(), action.businessRequestId()) == null
                    ? new Outcome(FAILED, null) : new Outcome(UNKNOWN, null);
        }
    }

    /** 查证只查本动作的退款单，绝不按商品最近一次退款推断，也不会再次调用 apply。 */
    @Override
    public Outcome lookup(AiActionRequest action) {
        var row = requests.findByRequest(action.ownerId(), action.businessRequestId());
        var snapshot = AiActionService.decode(action);
        if (row == null || !row.refundId().equals(action.businessResultId())
                || !row.userId().equals(action.ownerId()) || !row.orderItemId().equals(action.targetId())
                || snapshot == null || snapshot.items().size() != 1) return new Outcome(UNKNOWN, null);
        var item = snapshot.items().getFirst();
        if (!row.orderId().equals(item.orderId()) || !row.orderItemId().equals(item.orderItemId())
                || row.amount().compareTo(item.amount()) != 0) return new Outcome(UNKNOWN, null);
        return result(row.status());
    }

    /** 退款号已与预留事务一起落库，不允许响应覆盖它。补偿任务确认终态前始终展示结果确认中。 */
    private static Outcome result(RefundStatus status) {
        return new Outcome(switch (status) {
            case SUCCESS -> SUCCEEDED;
            case FAILED -> FAILED;
            case PROCESSING, UNKNOWN -> UNKNOWN;
        }, null);
    }
}
