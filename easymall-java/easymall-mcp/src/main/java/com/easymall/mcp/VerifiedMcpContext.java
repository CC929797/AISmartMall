package com.easymall.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.Map;

/**
 * 主要保存已经验证成功的身份和调用信息
 * MCP 侧提供给只读工具的身份快照。只保留已验证的归属和调用目标，不包含原始票据。
 * 本对象从当前 HTTP 请求的内部属性进入 SDK，绝不能从工具参数或 JSON-RPC 的 _meta 反序列化。
 * @param userId 用户ID
 * @param call 调用信息
 */
public record VerifiedMcpContext(String userId, McpReadCall call) {
    static final String KEY = VerifiedMcpContext.class.getName();

    /**
     * 从 HTTP 请求属性中提取已验证的 MCP 身份信息
     * @param attributes HTTP 请求属性
     * @return 已验证的 MCP 身份信息
     */
    static McpTransportContext extract(Map<String, Object> attributes) {
        // 一个请求只允许一种授权，绝不把两类权限合并到同一 SDK 上下文。
        if (attributes.get(VerifiedActionContext.KEY) instanceof VerifiedActionContext action) {
            return attributes.containsKey(KEY) ? McpTransportContext.EMPTY
                    : McpTransportContext.create(Map.of(VerifiedActionContext.KEY, action));
        }
        // 返回已验证的 MCP 身份信息
        return attributes.get(KEY) instanceof VerifiedMcpContext verified
                ? McpTransportContext.create(Map.of(KEY, verified)) : McpTransportContext.EMPTY;
    }

    /**
     * 业务工具入口再次核对 SDK 最终解析的工具和参数，避免 HTTP 层与工具层对同一请求理解不一致。
     * 后续查询仍须把返回的 userId 作为数据库归属条件，不能仅凭持有票据认定订单属于该用户。
     * 后面的工具需要获取用户身份
     */
    public static String requireOwner(McpTransportContext context, McpSchema.CallToolRequest request) {
        // 从上下文中获取已验证的 MCP 身份信息
        if (context != null && context.get(KEY) instanceof VerifiedMcpContext verified
                && verified.userId() != null && !verified.userId().isBlank()
                && verified.call().equals(McpReadCall.from(request.name(), request.arguments()))) {

            return verified.userId();
        }
        throw new SecurityException("MCP 工具缺少匹配的授权");
    }

    @Override
    public String toString() {
        return "VerifiedMcpContext[已隐藏]";
    }
}
