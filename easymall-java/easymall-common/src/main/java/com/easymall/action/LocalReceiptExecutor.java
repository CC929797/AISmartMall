package com.easymall.action;

import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.service.OrderInfoService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static com.easymall.action.AiActionStatus.*;

/**
 * 本地和 MCP 共用的收货执行器。一次操作只影响一笔主单，既不按支付组扩大范围，
 * 也不允许跳过其他正常明细单独确认某个 SKU。订单页、自动收货和本入口共用 confirmOrder。
 */
public final class LocalReceiptExecutor implements ActionExecutor {
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper;
    private final AiActionMapper aiActionMapper;
    private final OrderInfoService orderInfoService;
    private final TransactionTemplate tx;

    public LocalReceiptExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper, AiActionMapper aiActionMapper,
                                OrderInfoService orderInfoService, PlatformTransactionManager manager) {
        this.orderInfoMapper = orderInfoMapper;
        this.aiActionMapper = aiActionMapper;
        this.orderInfoService = orderInfoService;
        this.tx = new TransactionTemplate(manager);
    }

    @Override
    public AiActionType type() {
        return AiActionType.CONFIRM_RECEIPT;
    }
    @Override
    public String toolName() {
        return "local.confirmReceipt";
    }
    @Override
    public String lookupToolName() {
        return "local.lookupReceipt";
    }

    /** 金额按明细实付小计展示，不乘第二次数量。规则升级时变更版本，旧卡必须重新确认。 */
    public static ActionSnapshot snapshot(List<ActionSnapshot.Item> lines) {
        return new ActionSnapshot("receipt-order-v1", lines, "CNY", null, null, null);
    }

    /** 提案、用户确认和最终事务内三次使用同一查询。已退款商品从集合中移除也会导致旧快照失效。 */
    static boolean matches(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, String owner, String id,
                           ActionSnapshot expected) {
        if (owner == null || owner.isBlank() || id == null || id.isBlank() || expected == null) return false;
        var lines = orders.receiptLines(owner, id);
        return !lines.isEmpty() && lines.stream().allMatch(line -> id.equals(line.orderId()))
                && snapshot(lines).equals(expected);
    }

    @Override
    public boolean allowed(String owner, String id, ActionSnapshot expected) {
        return matches(orderInfoMapper, owner, id, expected);
    }

    /**
     * 同一动作重放时先等动作锁，不同动作争用同一订单时再等主单锁。获取两把锁后才读取业务快照，
     * 使排队期间的手动收货、自动收货和退款都能被看见。绑定、销量和订单状态共享同一个事务。
     */
    @Override
    public Outcome execute(AiActionRequest action, ActionSnapshot expected) {
        // 验证动作有效性
        if (action.actionType() != type() || action.status() != EXECUTING || expected == null
                || !expected.equals(AiActionService.decode(action))) {
            throw new SecurityException("收货动作无效");
        }
        try {
            return tx.execute(status -> {
                // 获取动作锁中的当前动作
                var current = aiActionMapper.lock(action.ownerId(), action.actionId());
                // 验证动作有效性
                if (current == null || !current.businessRequestId().equals(action.businessRequestId())
                        || !current.parametersHash().equals(action.parametersHash())
                        || !expected.equals(AiActionService.decode(current))) {
                    throw new SecurityException("收货确认已失效");
                }
                // 查看是否是重放
                if (current.businessResultId() != null || current.status() != EXECUTING) {
                    return lookup(current);
                }
                // 获取到订单
                var order = orderInfoMapper.selectOrderForUpdate(action.targetId());
                // 验证订单有效性
                if (order == null || !action.ownerId().equals(order.getUserId())
                        || !allowed(action.ownerId(), action.targetId(), expected)
                        || aiActionMapper.bindReceipt(action) != 1) return new Outcome(FAILED, null);
                // 确认订单
                // 业务服务再检查订单状态及退款，复用原有销量更新和搜索同步。抛异常时绑定一起回滚。
                orderInfoService.confirmOrder(action.ownerId(), action.targetId());
                // 返回结果
                return new Outcome(SUCCEEDED, action.targetId());
            });
        } catch (BusinessException rejected) {
            // 只有业务明确拒绝且事务已回滚才报告失败。未知的提交异常由工作流按 UNKNOWN 查证。
            return new Outcome(FAILED, null);
        }
    }

    /** 只有本动作事务提交的绑定才是成功依据。普通订单页已收货不等于这张卡成功，查证绝不重发。 */
    @Override
    public Outcome lookup(AiActionRequest action) {
        return action.actionType() == type() && action.targetId().equals(action.businessResultId())
                ? new Outcome(SUCCEEDED, action.targetId()) : new Outcome(UNKNOWN, null);
    }
}
