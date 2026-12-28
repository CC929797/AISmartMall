package com.easymall.mcp;

import com.easymall.action.AiActionRequest;
import com.easymall.action.AiActionStatus;
import com.easymall.action.AiActionType;

import com.easymall.config.McpServiceAuthenticationFilter;
import com.easymall.security.CurrentUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static com.easymall.mcp.McpReadCall.Operation.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 显式开启的 Redis / HTTP 集成测试。所有测试键均来自本次随机票据，过期自动回收，不清库。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "ai.mcp.redis.integration", matches = "true")
class McpTicketRedisIT {
    private static final CurrentUser USER = new CurrentUser("virtualA", null, null, CurrentUser.Role.USER);
    private static final McpReadCall ORDER = new McpReadCall(ORDER_SUMMARY, "A1");
    private final String serviceToken = UUID.randomUUID().toString();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private McpCallTicketService tickets;

    @BeforeAll
    void connect() {
        var config = new RedisStandaloneConfiguration("127.0.0.1", 16379);
        config.setDatabase(13);
        factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        tickets = new McpCallTicketService(redis, Duration.ofSeconds(30));
    }

    @AfterAll
    void disconnect() {
        factory.destroy();
    }

    @Test
    void actionTicketIsSingleUseAndCannotChangeResourceOrPurpose() {
        // 合成已领取的动作，仅验证 Redis 票据授权。数据库中的确认审计由跨进程集成测试单独验证。
        String id = UUID.randomUUID().toString();
        var action = new AiActionRequest(id, USER.userId(), "chat", 1, AiActionType.CANCEL_ORDER,
                "payment", "{}", 1, "a".repeat(64), AiActionStatus.EXECUTING, null,
                UUID.randomUUID().toString(), null, "EXECUTING", 1);
        var cancel = new McpActionCall(McpActionCall.Operation.CANCEL, id);
        var lookup = new McpActionCall(McpActionCall.Operation.LOOKUP, id);
        var write = tickets.issueAction(action, cancel);
        var read = tickets.issue(USER, ORDER);
        var check = tickets.issueAction(action, lookup);
        assertThat(tickets.consumeAction(read, cancel)).isEmpty();
        assertThat(tickets.consume(write, ORDER)).isEmpty();
        assertThat(tickets.consumeAction(check, cancel)).isEmpty();
        assertThat(tickets.consumeAction(write, lookup)).isEmpty();
        // 相同动作编号也不能替换业务，失败尝试不能消费原有的有效关单票据。
        assertThat(tickets.consumeAction(write, new McpActionCall(McpActionCall.Operation.REFUND, id))).isEmpty();
        // 收货写入和查证也不能复用关单票，即使浏览器拿到了相同的动作编号。
        assertThat(tickets.consumeAction(write, new McpActionCall(McpActionCall.Operation.RECEIPT, id))).isEmpty();
        assertThat(tickets.consumeAction(check, new McpActionCall(McpActionCall.Operation.RECEIPT_LOOKUP, id))).isEmpty();
        assertThat(tickets.consumeAction(write, new McpActionCall(cancel.operation(), UUID.randomUUID().toString()))).isEmpty();
        assertThat(tickets.consumeAction(new McpCallTicket(write.value(), read.requestId()), cancel)).isEmpty();
        assertThat(tickets.consumeAction(write, cancel)).contains(McpActionCall.Grant.of(action));
        assertThat(tickets.consumeAction(write, cancel)).isEmpty();
        assertThat(tickets.consumeAction(check, lookup)).contains(McpActionCall.Grant.of(action));
        assertThat(tickets.consume(read, ORDER)).contains(USER.userId());
    }

    @Test
    void validatesOwnerRequestToolScopeAudienceAndExactResource() {
        var ticket = tickets.issue(USER, ORDER);
        String stored = redis.opsForValue().get(ticket.redisKey());
        assertThat(stored).doesNotContain(ticket.value());
        assertThat(ticket.redisKey()).doesNotContain(ticket.value());
        assertThat(tickets.consume(McpCallTicket.create(), ORDER)).isEmpty();
        assertThat(tickets.consume(new McpCallTicket(ticket.value(), McpCallTicket.create().requestId()), ORDER)).isEmpty();
        assertThat(tickets.consume(ticket, new McpReadCall(ORDER_SUMMARY, "A12"))).isEmpty();
        assertThat(tickets.consume(ticket, new McpReadCall(PRODUCT_DETAIL, "A1"))).isEmpty();
        // 精确替换隔离库中本测试创建的记录，分别验证目标服务、权限不匹配时没有用户返回。
        for (String invalid : List.of(stored.replace("easymall-mcp", "other-service"),
                stored.replace("order:read", "order:write"))) {
            redis.opsForValue().set(ticket.redisKey(), invalid, Duration.ofSeconds(10));
            assertThat(tickets.consume(ticket, ORDER)).isEmpty();
        }
        var product = new McpReadCall(PRODUCT_DETAIL, "123");
        var sameScope = tickets.issue(USER, product);
        assertThat(tickets.consume(sameScope, new McpReadCall(PRODUCT_STOCK, "123"))).isEmpty();
        assertThat(tickets.consume(sameScope, product)).contains(USER.userId());
        assertThat(tickets.consume(sameScope, product)).isEmpty();
    }

    @Test
    void expiredTicketIsRejectedByRedisClock() throws Exception {
        var shortLived = new McpCallTicketService(redis, Duration.ofSeconds(1));
        var ticket = shortLived.issue(USER, ORDER);
        assertThat(redis.getExpire(ticket.redisKey(), TimeUnit.MILLISECONDS)).isBetween(1L, 1000L);
        Thread.sleep(1200);
        assertThat(tickets.consume(ticket, ORDER)).isEmpty();
        assertThat(redis.hasKey(ticket.redisKey())).isFalse();
    }

    @Test
    void exactlyOneConsumerWinsWhenReplayedInParallel() throws Exception {
        var ticket = tickets.issue(USER, ORDER);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var workers = IntStream.range(0, 32).mapToObj(i -> pool.submit(() -> {
                start.await();
                return tickets.consume(ticket, ORDER);
            })).toList();
            start.countDown();
            int winners = 0;
            for (var worker : workers) {
                var owner = worker.get(10, TimeUnit.SECONDS);
                if (owner.isPresent()) {
                    assertThat(owner).contains(USER.userId());
                    winners++;
                }
            }
            assertThat(winners).isOne();
        }
    }

    @Test
    void realSdkAndWebClientInSeparateJvms(@TempDir Path dir) throws Exception {
        var configuration = new McpTransportConfiguration();
        var properties = new McpServerStreamableHttpProperties();
        properties.setMcpEndpoint("/mcp");
        var transport = configuration.verifiedTransport(new ObjectMapper(), properties);
        var observed = new ConcurrentHashMap<String, String>();
        var tool = McpSchema.Tool.builder().name(ORDER_SUMMARY.tool()).description("隔离测试订单")
                .inputSchema(new McpSchema.JsonSchema("object", Map.of("orderId", Map.of("type", "string")),
                        List.of("orderId"), false, null, null)).build();
        var probe = McpServerFeatures.SyncToolSpecification.builder().tool(tool).callHandler((exchange, request) -> {
            String owner = VerifiedMcpContext.requireOwner(exchange.transportContext(), request);
            String id = (String) request.arguments().get("orderId");
            // 仅在此测试夹具中 A 开头的订单属于 virtualA，B 开头的订单属于 virtualB。无真实订单或用户资料。
            if (!owner.equals("virtual" + id.charAt(0))) {
                return McpSchema.CallToolResult.builder().isError(true).addTextContent("denied").build();
            }
            observed.put(id, owner);
            return McpSchema.CallToolResult.builder().isError(false).addTextContent("ok").build();
        }).build();
        var server = McpServer.sync(transport).serverInfo("isolated-test", "1")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build()).tools(probe).build();
        var handler = WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(transport.getRouterFunction()))
                .filter(new McpServiceAuthenticationFilter(serviceToken),
                        configuration.mcpToolAuthorizationFilter(redis, java.util.Optional.empty()))
                .build();
        var listener = HttpServer.create().host("127.0.0.1").port(0)
                .handle(new ReactorHttpHandlerAdapter(handler)).bindNow(Duration.ofSeconds(10));
        try {
            checkHttpDenials(listener.port());
            runWebProcess(dir, listener.port(), serviceToken, "probe");
            assertThat(observed).hasSize(40).doesNotContainKey("B99");
            for (int i = 0; i < 20; i++) {
                assertThat(observed).containsEntry("A" + i, "virtualA").containsEntry("B" + i, "virtualB");
            }
        } finally {
            server.closeGracefully();
            listener.disposeNow(Duration.ofSeconds(10));
        }
    }

    private void checkHttpDenials(int port) throws Exception {
        var target = URI.create("http://127.0.0.1:" + port + "/mcp");
        var ticket = tickets.issue(USER, ORDER);
        try (var http = HttpClient.newHttpClient()) {
            String payload = """
                    {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"getMyOrderSummary","arguments":{"orderId":"A1"}}}
                    """;
            var request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload));
            var discard = HttpResponse.BodyHandlers.discarding();
            assertThat(http.send(request.build(), discard).statusCode()).isEqualTo(401);
            request.header("Authorization", "Bearer " + serviceToken);
            assertThat(http.send(request.build(), discard).statusCode()).isEqualTo(403);
            request.header(McpCallTicket.TICKET_HEADER, ticket.value())
                    .header(McpCallTicket.REQUEST_HEADER, ticket.requestId());
            var forged = payload.replace("\"A1\"", "\"A1\",\"userId\":\"virtualB\"");
            assertThat(http.send(request.copy().POST(HttpRequest.BodyPublishers.ofString(forged)).build(), discard)
                    .statusCode()).isEqualTo(400);
            assertThat(http.send(request.copy().header(McpCallTicket.TICKET_HEADER, ticket.value()).build(), discard)
                    .statusCode()).isEqualTo(403);
            // 同一凭据已在 Redis 核销，重放必须在进入协议处理器前被拒绝。
            assertThat(tickets.consume(ticket, ORDER)).contains(USER.userId());
            assertThat(http.send(request.build(), discard).statusCode()).isEqualTo(403);
        }
    }

    /** 两阶段复用同一套独立 JVM 启动与凭据隔离逻辑。模式仅决定子进程执行哪组测试断言。 */
    static void runWebProcess(Path dir, int port, String serviceToken, String mode) throws Exception {
        // 从 Web 的实际测试类路径启动独立 JVM，两个模块没有相互引入依赖。使用参数文件规避 Windows 命令行长度限制。
        var args = Path.of(System.getProperty("ai.mcp.web.args")).toAbsolutePath();
        var output = dir.resolve("web-probe.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args, "com.easymall.mcp.McpReadClientProbe", Integer.toString(port), mode, dir.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile());
        process.environment().put("EASYMALL_TEST_SERVICE", serviceToken);
        var child = process.start();
        try {
            assertThat(child.waitFor(60, TimeUnit.SECONDS)).isTrue();
            String log = Files.readString(output);
            assertThat(log.contains(serviceToken)).isFalse();
            // 断言只报告退出码；不要在测试失败时把整段客户端日志二次写进构建报告。
            assertThat(child.exitValue()).as("Web 调用子进程退出码").isZero();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
