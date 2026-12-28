package com.easymall.mcp;

import com.easymall.action.AiActionRequest;
import com.easymall.action.AiActionStatus;
import com.easymall.action.AiActionType;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 写操作与结果查证独立于步骤 22 的只读协议。工具正文只携带动作号，不能指定用户、金额或支付单。
 * 动作号跨请求保持不变。每次传输另发短期票据，包括重启后只读查证的请求。
 */
public record McpActionCall(Operation operation, String actionId) {
    public static final String ID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Pattern ID = Pattern.compile(ID_PATTERN);

    /**
     * 工具名同时写入确认审计。新增业务须单独授权，不能从动作枚举自动生成工具。
     */
    public enum Operation {
        CANCEL("cancelConfirmedPaymentGroup", "order:cancel", AiActionType.CANCEL_ORDER, false),
        LOOKUP("lookupPaymentGroupCancellation", "order:cancel:lookup", AiActionType.CANCEL_ORDER, true),
        REFUND("refundConfirmedOrderItem", "order:refund", AiActionType.REFUND, false),
        REFUND_LOOKUP("lookupOrderItemRefund", "order:refund:lookup", AiActionType.REFUND, true),
        // 收货只绑定已确认的主单。查证使用独立权限，不接受退款或关单票据。
        RECEIPT("confirmOrderReceipt", "order:receipt", AiActionType.CONFIRM_RECEIPT, false),
        RECEIPT_LOOKUP("lookupOrderReceipt", "order:receipt:lookup", AiActionType.CONFIRM_RECEIPT, true),
        // 发表与查证分开授权。MCP 只接受动作号，不能通过工具参数更改明细、正文或星级。
        REVIEW("publishProductReview", "order:review", AiActionType.PRODUCT_REVIEW, false),
        REVIEW_LOOKUP("lookupProductReview", "order:review:lookup", AiActionType.PRODUCT_REVIEW, true);

        // 类型决定允许读取的动作和业务服务，用途决定是否有写权限。不同票据不能交叉使用。
        private final AiActionType type;
        private final boolean lookup;

        public AiActionType type() { return type; }
        public boolean lookup() { return lookup; }

        /** 查证时回查用户当时确认的写工具，绝不把查证权限升级为写权限。 */
        public Operation writeOperation() {
            return switch (this) {
                case CANCEL, LOOKUP -> CANCEL;
                case REFUND, REFUND_LOOKUP -> REFUND;
                case RECEIPT, RECEIPT_LOOKUP -> RECEIPT;
                case REVIEW, REVIEW_LOOKUP -> REVIEW;
            };
        }

        private final String tool;
        private final String scope;

        Operation(String tool, String scope, AiActionType type, boolean lookup) {
            this.type = type;
            this.lookup = lookup;
            this.tool = tool;
            this.scope = scope;
        }

        public String tool() {
            return tool;
        }
        public String scope() {
            return scope;
        }
    }

    public McpActionCall {
        if (operation == null || actionId == null || !ID.matcher(actionId).matches()) {
            throw new IllegalArgumentException("动作编号或用途无效");
        }
    }

    /** 过滤器和 SDK 处理器均按此规则检查原始参数，不做字符串转换或忽略多余字段。 */
    public static McpActionCall from(String tool, Map<?, ?> arguments) {
        if (arguments != null && arguments.size() == 1 && arguments.get("actionId") instanceof String id) {
            for (var op : Operation.values()) {
                if (op.tool.equals(tool)) return new McpActionCall(op, id);
            }
        }
        throw new IllegalArgumentException("不支持的动作请求");
    }

    /** target 在关单时是支付组，退款时是明细号，收货时是主单号。Redis 沿用旧字段名 payment。 */
    public record Grant(String owner, @com.fasterxml.jackson.annotation.JsonProperty("payment") String target, String businessRequestId, String hash) {
        public Grant {
            if (owner == null || owner.isBlank() || target == null || target.isBlank()
                    || businessRequestId == null || !ID.matcher(businessRequestId).matches()
                    || hash == null || !hash.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("缺少已确认的操作信息");
            }
        }

        public static Grant of(AiActionRequest action) {
            return new Grant(action.ownerId(), action.targetId(), action.businessRequestId(), action.parametersHash());
        }

        @Override
        public String toString() {
            return "Grant[已隐藏]";
        }
    }

    /** 在签发前拒绝未确认的操作。最终授权还需 MCP 从数据库核对用户确认审计与快照。 */
    public Grant authorize(AiActionRequest action) {
        if (action == null || !actionId.equals(action.actionId()) || action.actionType() != operation.type()
                || !(action.status() == AiActionStatus.EXECUTING
                     || operation.lookup() && action.status() == AiActionStatus.UNKNOWN)
                || !operation.lookup() && action.businessResultId() != null) {
            throw new SecurityException("操作尚未取得执行权或用途不符");
        }
        return Grant.of(action);
    }

    /**
     * 只返回可核对归属的内部结果。业务结果号由对应业务事务写入，不接受远端响应覆盖数据库绑定。
     * @param actionId 动作编号
     * @param businessRequestId 业务请求编号
     * @param operation 动作用途
     * @param status 动作状态
     */
    public record Reply(String actionId, String businessRequestId, Operation operation, AiActionStatus status) {}
}
