package com.easymall.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import org.springframework.http.HttpHeaders;
import java.net.http.HttpClient;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/** 读写共用传输安全设置。会话生命周期和是否允许重试由各自的客户端决定。 */
final class McpClientTransport {
    private static final String KEY = "easymall.call";
    private static final ObjectMapper JSON = new ObjectMapper();

    private McpClientTransport() {}

    static void validate(String serviceToken, int port) {
        if (!serviceToken.matches("[A-Za-z0-9_-]{32,128}") || port < 1 || port > 65535) {
            throw new IllegalArgumentException("MCP 内部服务配置无效");
        }
    }

    static McpAsyncClient create(String serviceToken, int port) {
        validate(serviceToken, port);
        // 内部明文 HTTP 只允许环回地址，禁止跟随重定向或让模型提供目标 URL。
        // 创建 HTTP 传输对象
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                .endpoint("/mcp").connectTimeout(Duration.ofSeconds(3))
                .customizeClient(builder -> builder.followRedirects(HttpClient.Redirect.NEVER))
                .customizeRequest(builder -> builder.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + serviceToken))
                .httpRequestCustomizer((builder, method, uri, body, context) -> {
                    // 服务凭据由固定配置提供，短期票据只在本次订阅的 tools/call 请求上出现。
                    // 不能把它设置到共享客户端，否则并发用户、重连与通知都可能读到上一次的身份。
                    if ("POST".equals(method) && context.get(KEY) instanceof McpCallTicket ticket && isCall(body)) {
                        builder.setHeader(McpCallTicket.TICKET_HEADER, ticket.value());
                        builder.setHeader(McpCallTicket.REQUEST_HEADER, ticket.requestId());
                    }
                }).build();
        // 创建异步客户端
        return McpClient.async(transport).initializationTimeout(Duration.ofSeconds(5))
                .requestTimeout(Duration.ofSeconds(10)).build();
    }

    /** 仅供当前请求订阅使用，握手、关闭和其他请求不会继承这张票。 */
    static McpTransportContext context(McpCallTicket ticket) {
        return McpTransportContext.create(Map.of(KEY, ticket));
    }

    private static boolean isCall(String body) {
        if (body == null) return false;
        try {
            return "tools/call".equals(JSON.readTree(body).path("method").asText());
        } catch (IOException invalid) {
            throw new IllegalArgumentException("MCP 请求类型无效");
        }
    }
}
