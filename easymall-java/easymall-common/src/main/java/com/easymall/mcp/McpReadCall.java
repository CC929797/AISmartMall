package com.easymall.mcp;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 内部 MCP 只读调用契约。Web 选择枚举，MCP 依据实际收到的工具名反查同一枚举。
 * 权限和资源字段由代码决定。请求参数中没有用户身份、scope、票据或目标服务的入口。
 * 这里声明允许验证的操作，不会把它们注册成可供模型使用的业务工具。
 * @param operation MCP操作
 * @param resourceId 资源编号(如订单号等)
 */
public record McpReadCall(Operation operation, String resourceId) {
    /** 工具 schema 和服务端参数校验使用同一条编号规则，修改允许的格式时两端一起生效。 */
    public static final String RESOURCE_PATTERN = "^[A-Za-z0-9]{1,32}$";
    private static final Pattern RESOURCE = Pattern.compile(RESOURCE_PATTERN);

    /**
     * 描述用户可以请求的只读操作。
     */
    public enum Operation {
        /**
         * 获取订单摘要。
         */
        ORDER_SUMMARY("getMyOrderSummary", "order:read", "orderId"),
        /**
         * 获取商品详情。
         */
        PRODUCT_DETAIL("getProductDetail", "product:read", "productId"),
        /**
         * 查询商品库存。
         */
        PRODUCT_STOCK("queryProductStock", "product:read", "productId");

        private final String tool;
        private final String scope;
        private final String field;

        Operation(String tool, String scope, String field) {
            this.tool = tool;
            this.scope = scope;
            this.field = field;
        }

        public String tool() {
            return tool;
        }
        public String scope() {
            return scope;
        }
        /**
         * 与参数解析共用同一份字段名，避免工具声明和服务端校验规则发生偏差。
         */
        public String field() {
            return field;
        }
    }

    public McpReadCall {
        if (operation == null) {
            throw new IllegalArgumentException("缺少 MCP 只读操作");
        }
        requireResourceId(resourceId);
    }

    /**
     * 单笔查询必须有资源编号。本地直接调用 Service 时也检查，杜绝空 ID 退化成查全表。
     */
    public static void requireResourceId(String resourceId) {
        if (resourceId == null || !RESOURCE.matcher(resourceId).matches()) {
            throw new IllegalArgumentException("无效的 MCP 只读资源");
        }
    }

    /**
     * Java对象 → MCP工具参数
     * @return MCP工具参数
     */
    public Map<String, Object> arguments() {
        return Map.of(operation.field, resourceId);
    }

    /**
     * 严格校验实际请求。多传 userId、其他资源编号或传入数值类型均拒绝，避免隐式类型转换。
     * MCP工具参数 → Java对象
     */
    public static McpReadCall from(String tool, Map<?, ?> arguments) {
        for (Operation op : Operation.values()) {
            if (op.tool.equals(tool) && arguments != null && arguments.size() == 1
                    && arguments.get(op.field) instanceof String id) {
                return new McpReadCall(op, id);
            }
        }
        throw new IllegalArgumentException("不支持的 MCP 工具或参数");
    }
}
