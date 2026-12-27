package com.easymall.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * 仅存在于一次 HTTP 请求内的动作授权。与只读身份使用不同的类型和属性名，
 * 防止将普通订单查询的用户身份当作关单权限。工具参数和 _meta 均不能创建此对象。
 */
record VerifiedActionContext(McpActionCall call, McpActionCall.Grant grant) {
    static final String KEY = VerifiedActionContext.class.getName();

    /**
     * SDK 反序列化后再次核对工具和唯一参数，避免过滤器授权 A、处理器实际执行 B。
     */
    static VerifiedActionContext require(McpTransportContext context, McpSchema.CallToolRequest request) {
        if (context != null && context.get(KEY) instanceof VerifiedActionContext verified
                && verified.call.equals(McpActionCall.from(request.name(), request.arguments()))) {
            return verified;
        }
        throw new SecurityException("缺少匹配的动作授权");
    }

    @Override
    public String toString() {
        return "VerifiedActionContext[已隐藏]";
    }
}
