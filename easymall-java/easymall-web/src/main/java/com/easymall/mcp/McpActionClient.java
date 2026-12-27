package com.easymall.mcp;

import com.easymall.action.AiActionRequest;
import com.easymall.action.McpActionExecutor;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/**
 * 已确认动作的内部客户端，不注册给模型。仅由确认接口和后台查证任务在事务外调用。
 * 关单和明细退款每次调用独立握手。即使 MCP 刚重启，下一次查证也不会复用旧会话。
 * 这里不能照搬只读客户端的重连后重发逻辑，网络异常时远端事务可能已经提交。
 */
public final class McpActionClient implements McpActionExecutor.Client {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS).build();
    private final McpCallTicketService mcpCallTicketService;
    private final String token;
    private final int port;

    public McpActionClient(McpCallTicketService mcpCallTicketService, String token, int port) {
        McpClientTransport.validate(token, port);
        this.mcpCallTicketService = mcpCallTicketService;
        this.token = token;
        this.port = port;
    }

    /**
     * 发送动作
     * @param action 动作
     * @param call 动作调用
     * @return 动作调用回复
     */
    @Override
    public McpActionCall.Reply send(AiActionRequest action, McpActionCall call) {
        // 创建客户端
        var client = McpClientTransport.create(token, port);
        boolean dispatchStarted = false;
        try {
            // 握手不携带用户授权。握手完成后才签发与本次用途、动作和业务号绑定的短期票据。
            if (client.initialize().block(Duration.ofSeconds(6)) == null) {
                throw new IllegalStateException("未完成握手");
            }
            // 两端配置不一致时，在发出写请求前结束。查证失败时则继续保留上次未决状态。
            var tools = client.listTools().block(Duration.ofSeconds(4));
            // 检查动作是否在服务端开放
            if (tools == null || tools.tools().stream().noneMatch(tool -> call.operation().tool().equals(tool.name()))) {
                throw new IllegalStateException("服务端未开放该动作");
            }
            // 签发短期票据
            var ticket = mcpCallTicketService.issueAction(action, call);
            // 构建动作调用请求
            var request = new McpSchema.CallToolRequest(call.operation().tool(), Map.of("actionId", call.actionId()));
            // 从这个边界开始，超时、断线、协议错误都不能排除业务已提交的可能。
            dispatchStarted = true;
            // 调用动作
            var result = client.callTool(request)
                    .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, McpClientTransport.context(ticket)))
                    .block(Duration.ofSeconds(12));
            // 只接收单条结构化结果。响应内的动作号、业务号、用途和状态还要由执行器复核。
            if (result != null && Boolean.FALSE.equals(result.isError()) && result.content().size() == 1
                    && result.content().getFirst() instanceof McpSchema.TextContent text) {
                return JSON.readValue(text.text(), McpActionCall.Reply.class);
            }
        } catch (IOException | RuntimeException failure) {
            // SDK 错误可能包含远端返回值，不把原始异常链暴露给调用方。
            if (!dispatchStarted) throw new McpActionExecutor.NotDispatched();
        } finally {
            try {
                client.closeGracefully().block(Duration.ofSeconds(2));
            } catch (RuntimeException ignored) {
                // 已经收到的有效结果不因关闭协议会话失败而被覆盖，更不能重发写请求。
            }
        }
        throw new IllegalStateException("MCP 动作调用未完成");
    }
}
