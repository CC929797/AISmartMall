package com.easymall.mcp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.easymall.security.CurrentUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.transport.WebFluxStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.server.autoconfigure.McpServerStreamableHttpWebFluxAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerObjectMapperAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.RouterFunction;

import javax.xml.parsers.DocumentBuilderFactory;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** 不依赖 Redis 进程的拒绝路径、Spring 装配和日志脱敏回归。真实 Redis 验证另见 McpTicketRedisIT。 */
class McpAuthorizationTest {
    private static final McpReadCall ORDER = new McpReadCall(McpReadCall.Operation.ORDER_SUMMARY, "A1");

    @Test
    void springUsesOneVerifiedTransportAndKeepsTheSdkRouter() {
        // 保留普通业务 ObjectMapper，验证 MCP 仍能精确拿到自己的专用序列化器。
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(McpServerObjectMapperAutoConfiguration.class,
                        McpServerStreamableHttpWebFluxAutoConfiguration.class))
                .withUserConfiguration(McpTransportConfiguration.class)
                .withBean("businessMapper", ObjectMapper.class, ObjectMapper::new)
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withPropertyValues("spring.ai.mcp.server.enabled=true", "spring.ai.mcp.server.protocol=STREAMABLE")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(WebFluxStreamableServerTransportProvider.class)
                            .hasBean("verifiedTransport").hasSingleBean(RouterFunction.class)
                            .hasSingleBean(McpToolAuthorizationFilter.class);
                });
    }

    @Test
    void actionContextCannotBeReplacedWithReadIdentityOrChangedArguments() {
        // 即使 SDK 接受到请求，动作号、具体工具和参数白名单仍要与过滤器核销结果完全一致。
        String id = java.util.UUID.randomUUID().toString();
        var cancel = new McpActionCall(McpActionCall.Operation.CANCEL, id);
        var grant = new McpActionCall.Grant("A", "P1", java.util.UUID.randomUUID().toString(), "a".repeat(64));
        var verified = new VerifiedActionContext(cancel, grant);
        var context = VerifiedMcpContext.extract(Map.of(VerifiedActionContext.KEY, verified));
        var request = new McpSchema.CallToolRequest(cancel.operation().tool(), Map.of("actionId", id));
        assertThat(VerifiedActionContext.require(context, request)).isEqualTo(verified);
        var read = new VerifiedMcpContext("A", ORDER);
        assertThatThrownBy(() -> VerifiedActionContext.require(
                VerifiedMcpContext.extract(Map.of(VerifiedMcpContext.KEY, read)), request)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> VerifiedActionContext.require(context, new McpSchema.CallToolRequest(
                McpActionCall.Operation.LOOKUP.tool(), request.arguments()))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> VerifiedActionContext.require(context, new McpSchema.CallToolRequest(
                request.name(), Map.of("actionId", java.util.UUID.randomUUID().toString())))).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> McpActionCall.from(request.name(), Map.of("actionId", id, "ownerId", "B")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(VerifiedMcpContext.extract(Map.of(VerifiedActionContext.KEY, verified, VerifiedMcpContext.KEY, read)))
                .isSameAs(McpTransportContext.EMPTY);
    }

    @Test
    void invalidIdentitiesAndWriteToolsNeverReachRedis() {
        var redis = mock(StringRedisTemplate.class);
        var tickets = new McpCallTicketService(redis, Duration.ofSeconds(30));
        var admin = new CurrentUser("test", null, null, CurrentUser.Role.ADMIN);
        var blank = new CurrentUser(" ", null, null, CurrentUser.Role.USER);
        assertThatThrownBy(() -> tickets.issue(null, ORDER)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tickets.issue(admin, ORDER)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tickets.issue(blank, ORDER)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpReadCall.from("refund", ORDER.arguments())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpCallTicketService(redis, Duration.ofSeconds(61)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(redis);
    }

    @Test
    void ownerCannotBeSubstitutedAtToolEntry() {
        var context = VerifiedMcpContext.extract(Map.of(VerifiedMcpContext.KEY, new VerifiedMcpContext("A", ORDER)));
        var different = new McpSchema.CallToolRequest(ORDER.operation().tool(), Map.of("orderId", "B1"));
        assertThatThrownBy(() -> VerifiedMcpContext.requireOwner(context, different)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> VerifiedMcpContext.requireOwner(McpTransportContext.EMPTY, different))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void redisFailureCannotReachTheToolOrExposeCredentials() {
        // 模拟底层驱动把凭据拼进异常的情况，服务只返回固定状态且不保留原始异常链。
        var ticket = McpCallTicket.create();
        var redis = mock(StringRedisTemplate.class, invocation -> {
            throw new IllegalStateException(ticket.value());
        });
        var service = new McpCallTicketService(redis, Duration.ofSeconds(30));
        assertThatThrownBy(() -> service.issue(new CurrentUser("A", null, null, CurrentUser.Role.USER), ORDER))
                .isInstanceOf(McpCallTicketService.Unavailable.class).hasNoCause()
                .hasMessageNotContaining(ticket.value());
        var request = MockServerHttpRequest.post("/mcp")
                .header(McpCallTicket.TICKET_HEADER, ticket.value())
                .header(McpCallTicket.REQUEST_HEADER, ticket.requestId())
                .body("""
                        {"method":"tools/call","params":{"name":"getMyOrderSummary","arguments":{"orderId":"A1"}}}
                        """);
        var exchange = MockServerWebExchange.from(request);
        new McpToolAuthorizationFilter(service).filter(exchange, ignored -> {
            throw new AssertionError("Redis 故障时禁止继续调用工具");
        }).block(Duration.ofSeconds(5));
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void credentialsAreHiddenInJsonMessagesAndExceptions() throws Exception {
        var ticket = McpCallTicket.create();
        assertThat(ticket.toString()).doesNotContain(ticket.value(), ticket.requestId());
        assertThat(new ObjectMapper().writeValueAsString(ticket)).doesNotContain(ticket.value(), ticket.requestId());
        // 直接读取生产布局，防止只在测试正则中实现脱敏。用人工生成的凭据验证普通消息及异常堆栈。
        var xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(getClass().getResourceAsStream("/logback-spring.xml"));
        var properties = xml.getElementsByTagName("property");
        var layout = new PatternLayout();
        var context = new LoggerContext();
        layout.setContext(context);
        for (int i = 0; i < properties.getLength(); i++) {
            var attrs = properties.item(i).getAttributes();
            if ("LOG_PATTERN".equals(attrs.getNamedItem("name").getNodeValue())) {
                layout.setPattern(attrs.getNamedItem("value").getNodeValue());
            }
        }
        layout.start();
        var event = new LoggingEvent("test", context.getLogger("probe"), Level.WARN,
                "probe Authorization: Bearer " + ticket.requestId(),
                new IllegalStateException("X-Mcp-Call-Ticket: " + ticket.value()), null);
        assertThat(layout.doLayout(event)).contains("probe", "IllegalStateException", "[REDACTED]")
                .doesNotContain(ticket.value(), ticket.requestId(), "PARSER_ERROR");
        // 复现 SDK 发现旧会话时的两条输出，分别检查普通日志、协议头和异常堆栈。
        var expired = new LoggingEvent("test", context.getLogger("probe"), Level.WARN,
                "Server does not recognize session Optional[session-one]. Mcp-Session-Id: session-two",
                new IllegalStateException("Session not found for session ID: session-three"), null);
        assertThat(layout.doLayout(expired)).contains("Server does not recognize", "IllegalStateException", "[REDACTED]")
                .doesNotContain("session-one", "session-two", "session-three", "PARSER_ERROR");
        layout.stop();
        context.stop();
    }
}
