package com.easymall.action;

import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.mappers.RefundRequestMapper;
import com.easymall.mcp.McpActionCall;
import com.easymall.mcp.McpActionCall.Operation;

/**
 * Web 侧远程执行器。只依赖订单查询和内部客户端，不包含本地执行回退分支。
 * 传输异常交给 AiActionService 记录 UNKNOWN。下一轮即使重启也只能查证原动作。
 */
public final class McpActionExecutor implements ActionExecutor {
    /**
     * 隔离 SDK 依赖，公共模块的契约测试可以直接连接相同的服务端动作处理器。
     */
    @FunctionalInterface
    public interface Client {
        McpActionCall.Reply send(AiActionRequest action, McpActionCall call);
    }

    /**
     * 仅在尚未调用 SDK 的 tools/call 前允许抛出。已经发出请求则绝不能根据异常推断失败。
     */
    public static final class NotDispatched extends RuntimeException {
        public NotDispatched() {
            super("MCP 动作尚未发出");
        }
    }

    /** Web 只持有查询权限和 MCP 客户端，不把本地写执行器作为远程异常的备用通道。 */
    @FunctionalInterface
    private interface Precheck {
        boolean allowed(String owner, String target, ActionSnapshot snapshot);
    }

    private final Precheck check;
    private final Client client;
    private final Operation write;
    private final Operation lookup;

    /**
     * 默认构造函数是订单取消动作。
     * @param orders
     * @param client
     */
    public McpActionExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, Client client) {
        this(Operation.CANCEL, Operation.LOOKUP, client,
                (owner, target, expected) -> LocalCancellationExecutor.matchesCurrentGroup(orders, owner, target, expected));
    }

    /**
     * 指明动作类型为退款。
     * 明细退款有独立的写工具和查证工具，不能沿用支付组取消的权限。
     */
    public static McpActionExecutor refund(RefundRequestMapper requests, Client client) {
        return new McpActionExecutor(Operation.REFUND, Operation.REFUND_LOOKUP, client,
                (owner, target, expected) -> LocalRefundExecutor.matches(requests, owner, target, expected));
    }

    /** 远程收货在 Web 只核对本人订单事实，执行及恢复分别使用写票和查证票。 */
    public static McpActionExecutor receipt(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, Client client) {
        return new McpActionExecutor(Operation.RECEIPT, Operation.RECEIPT_LOOKUP, client,
                (owner, target, expected) -> LocalReceiptExecutor.matches(orders, owner, target, expected));
    }

    /** Web 端先校验明细资格，远端只凭票据和已确认的快照发表，响应丢失后仅允许查证。 */
    public static McpActionExecutor review(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, Client client) {
        return new McpActionExecutor(Operation.REVIEW, Operation.REVIEW_LOOKUP, client,
                (owner, target, expected) -> LocalReviewExecutor.matches(orders, owner, target, expected));
    }

    private McpActionExecutor(Operation write, Operation lookup, Client client, Precheck check) {
        this.write = write;
        this.lookup = lookup;
        this.client = client;
        this.check = check;
    }

    @Override
    public AiActionType type() {
        return write.type();
    }
    @Override
    public String toolName() {
        return write.tool();
    }
    @Override
    public String lookupToolName() {
        return lookup.tool();
    }

    @Override
    public boolean allowed(String owner, String target, ActionSnapshot expected) {
        return check.allowed(owner, target, expected);
    }

    @Override
    public Outcome execute(AiActionRequest action, ActionSnapshot snapshot) {
        // 不从参数重新构造支付指令。远端只收到动作号，使用数据库原文再次核对摘要和快照。
        if (snapshot == null || !snapshot.equals(AiActionService.decode(action))) {
            throw new SecurityException("动作快照不一致");
        }
        try {
            return invoke(action, write);
        } catch (NotDispatched failure) {
            // 本次确认没有进入任何业务通道。动作以失败结束，不能在 MCP 恢复后自动执行。
            return new Outcome(AiActionStatus.FAILED, null);
        }
    }

    /**
     * 查证动作。
     * @param action 动作。
     * @return 动作结果。
     */
    @Override
    public Outcome lookup(AiActionRequest action) {
        // 查证本身没能发出，并不能证明上次操作也没发出。异常交给工作流保持待核实。
        return invoke(action, lookup);
    }

    /** 过期响应、别的动作和用途不符的响应一律不可落为成功。Outcome 还会校验允许的终态。 */
    private Outcome invoke(AiActionRequest action, Operation operation) {
        var call = new McpActionCall(operation, action.actionId());
        // 发送动作
        // 多态调用McpActionClient中的send方法
        var reply = client.send(action, call);
        // 校验响应
        if (reply == null || !action.actionId().equals(reply.actionId())
                || !action.businessRequestId().equals(reply.businessRequestId()) || operation != reply.operation()) {
            throw new IllegalStateException("远程操作响应不匹配");
        }
        // 返回Outcome结果，并校验状态和业务结果编号
        return new Outcome(reply.status(), null);
    }
}
