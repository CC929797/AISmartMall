package com.easymall.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;

/**
 * 步骤 22 第一阶段的最小客户端，仅在测试中连接本机随机端口。
 * 一个客户端只初始化一次。所有模拟用户共用它，避免用“每人新建连接”掩盖上下文串用问题。
 * marker 只是实验标记，不能用在真实业务中证明身份。
 */
final class McpProbeClient implements AutoCloseable {
    static final String TOOL = "readProbe";
    static final String HEADER = "X-EasyMall-Probe";
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String MARKER = "probeMarker";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final McpAsyncClient client;

    McpProbeClient(int port, String serviceToken) {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                .endpoint("/mcp")
                .connectTimeout(TIMEOUT)
                // 初始化、列举工具、调用和关闭会话都经过项目现有的服务认证过滤器。
                .customizeRequest(builder -> builder.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + serviceToken))
                .httpRequestCustomizer((builder, method, uri, body, context) -> {
                    // SDK 为每次 HTTP 请求提供独立的 builder。只在当前工具调用中附加实验标记，
                    // 防止同一订阅内的建连、工具列表查询或通知意外携带用户级上下文。
                    if (context.get(MARKER) instanceof String marker && "POST".equals(method)
                            && isToolCall(body)) {
                        builder.setHeader(HEADER, marker);
                    }
                }).build();
        client = McpClient.async(transport).requestTimeout(TIMEOUT).initializationTimeout(TIMEOUT).build();
    }

    private static boolean isToolCall(String body) {
        if (body == null) return false;
        try {
            return "tools/call".equals(JSON.readTree(body).path("method").asText());
        } catch (JsonProcessingException invalid) {
            // 不把包含请求正文的解析异常输出到日志。
            throw new IllegalArgumentException("无法识别实验请求类型");
        }
    }

    McpSchema.ListToolsResult initializeAndList() {
        return client.initialize().then(Mono.defer(client::listTools)).block(TIMEOUT);
    }

    /**
     * 工具业务参数只有公开的探针编号。把标记绑定到本次 Reactor 订阅，
     * SDK 发送请求时才从 McpTransportContext.KEY 取值，客户端字段中没有“当前用户”。
     * 传入 null 时刻意不写任何上下文，检查下一次请求是否继承前一个用户的身份。
     */
    Mono<McpSchema.CallToolResult> call(String probeId, String marker) {
        var request = new McpSchema.CallToolRequest(TOOL, Map.of("probeId", probeId));
        var call = client.callTool(request);
        if (marker == null) return call;
        var context = McpTransportContext.create(Map.of(MARKER, marker));
        return call.contextWrite(ctx -> ctx.put(McpTransportContext.KEY, context));
    }

    @Override
    public void close() {
        client.closeGracefully().block(TIMEOUT);
    }
}
