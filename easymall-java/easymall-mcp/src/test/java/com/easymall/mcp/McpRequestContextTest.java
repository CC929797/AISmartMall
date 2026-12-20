package com.easymall.mcp;

import com.easymall.config.McpServiceAuthenticationFilter;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.transport.WebFluxStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.easymall.mcp.McpProbeClient.TIMEOUT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 步骤 22 第一阶段。使用 SDK 的真实 Streamable HTTP 会话、WebFlux 路由与项目服务认证过滤器。
 * 不扫描业务 Bean，不加载开发环境的 Redis、数据库或大模型。探针只存在于测试类路径。
 * 本实验回答“每次调用的上下文能否到达对应工具”，不验证生产票据的签发、时效或订单归属。
 */
class McpRequestContextTest {
    private static final String SUBJECT = "probeSubject";
    private final String serviceToken = UUID.randomUUID().toString();

    // 只有测试端知道随机标记对应哪个虚拟用户。工具仅接收解析后的上下文，不能按 probeId 推断用户。
    private final Map<String, String> fixtures = new ConcurrentHashMap<>();
    private final Map<String, String> observations = new ConcurrentHashMap<>();
    private final Set<String> sessions = ConcurrentHashMap.newKeySet();
    private final Map<String, PairGate> gates = new ConcurrentHashMap<>();
    private McpAsyncServer server;
    private DisposableServer listener;
    private McpProbeClient client;

    @BeforeEach
    void start() {
        var transport = WebFluxStreamableServerTransportProvider.builder()
                .jsonMapper(McpJsonMapper.getDefault()).messageEndpoint("/mcp")
                .contextExtractor(this::extract).build();
        var tool = McpSchema.Tool.builder().name(McpProbeClient.TOOL)
                .description("仅供本地集成测试验证请求上下文")
                .inputSchema(new McpSchema.JsonSchema("object", Map.of("probeId", Map.of("type", "string")),
                        List.of("probeId"), false, null, null)).build();
        var probe = McpServerFeatures.AsyncToolSpecification.builder()
                .tool(tool).callHandler(this::readProbe).build();
        server = McpServer.async(transport).serverInfo("easymall-probe", "1.0.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .tools(probe).build();

        // 用内核分配的空闲端口隔离每个用例，不依赖或占用开发环境的 8084。
        var handler = WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(transport.getRouterFunction()))
                .filter(new McpServiceAuthenticationFilter(serviceToken)).build();
        listener = HttpServer.create().host("127.0.0.1").port(0)
                .handle(new ReactorHttpHandlerAdapter(handler)).bindNow(TIMEOUT);
        client = new McpProbeClient(listener.port(), serviceToken);
    }

    @AfterEach
    void stop() {
        // 先发会话关闭请求，再关服务端和监听端口。某一层失败时仍然释放其余资源。
        try {
            if (client != null) client.close();
        } finally {
            try {
                if (server != null) server.closeGracefully().block(TIMEOUT);
            } finally {
                if (listener != null) listener.disposeNow(TIMEOUT);
            }
        }
    }

    private McpTransportContext extract(ServerRequest request) {
        var values = request.headers().header(McpProbeClient.HEADER);
        if (values.size() != 1) return McpTransportContext.EMPTY;
        // 每个标记只对应一次实验。用完即移出测试表，若复用旧请求头，即使连续两次是同一用户也会失败。
        // 这张表仅用于核对实验输入，不承担跨进程认证、授权或过期校验。
        String subject = fixtures.remove(values.getFirst());
        return subject == null ? McpTransportContext.EMPTY : McpTransportContext.create(Map.of(SUBJECT, subject));
    }

    private Mono<McpSchema.CallToolResult> readProbe(McpAsyncServerExchange exchange, McpSchema.CallToolRequest request) {
        String id = (String) request.arguments().get("probeId");
        PairGate gate = gates.get(id);
        // 模拟异步业务切换线程，等两个请求都已进入同一工具之后，才从各自的 exchange 读取上下文。
        Mono<Void> ready = gate == null ? Mono.empty() : gate.arrive();
        return ready.publishOn(Schedulers.parallel()).then(Mono.fromSupplier(() -> {
            sessions.add(exchange.sessionId());
            if (!(exchange.transportContext().get(SUBJECT) instanceof String subject)) {
                return McpSchema.CallToolResult.builder().isError(true).addTextContent("denied").build();
            }
            // 只在测试进程内记录工具实际看到的用户。响应不回显身份或标记，同一编号重复执行也会失败。
            if (observations.putIfAbsent(id, subject) != null) {
                throw new IllegalStateException("探针编号重复执行");
            }
            return McpSchema.CallToolResult.builder().isError(false).addTextContent("ok").build();
        }));
    }

    private String markerFor(String subject) {
        String marker = UUID.randomUUID().toString();
        fixtures.put(marker, subject);
        return marker;
    }

    @Test
    void serviceAuthenticationIsRequiredBeforeProtocolHandling() throws Exception {
        var uri = URI.create("http://127.0.0.1:" + listener.port() + "/mcp");
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET();
            assertThat(http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            request.header("Authorization", "Bearer " + UUID.randomUUID());
            assertThat(http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        }
        assertThat(observations).isEmpty();
    }

    @Test
    void sameSessionDoesNotInheritTheLastSubject() {
        var tools = client.initializeAndList().tools();
        assertThat(tools).singleElement().satisfies(tool -> {
            assertThat(tool.name()).isEqualTo(McpProbeClient.TOOL);
            assertThat(tool.inputSchema().properties()).containsOnlyKeys("probeId");
        });
        assertOk(client.call("first", markerFor("A")).block(TIMEOUT));
        assertThat(client.call("missing", null).block(TIMEOUT).isError()).isTrue();
        assertThat(client.call("unknown", UUID.randomUUID().toString()).block(TIMEOUT).isError()).isTrue();
        assertOk(client.call("last", markerFor("B")).block(TIMEOUT));
        assertThat(observations).containsExactlyInAnyOrderEntriesOf(Map.of("first", "A", "last", "B"));
        assertThat(sessions).hasSize(1);
    }

    @Test
    void concurrentCallsKeepTheirOwnContextAcrossThreadSwitches() {
        client.initializeAndList();
        for (int round = 0; round < 20; round++) {
            String left = UUID.randomUUID().toString();
            String right = UUID.randomUUID().toString();
            PairGate gate = new PairGate();
            gates.put(left, gate);
            gates.put(right, gate);
            // 每轮交换两侧的用户，防止按调用顺序分配身份的错误实现碰巧得到正确结果。
            String first = round % 2 == 0 ? "A" : "B";
            String second = round % 2 == 0 ? "B" : "A";
            var pair = Mono.zip(client.call(left, markerFor(first)), client.call(right, markerFor(second)))
                    .block(TIMEOUT);
            assertOk(pair.getT1());
            assertOk(pair.getT2());
            assertThat(observations).containsEntry(left, first).containsEntry(right, second);
        }
        assertThat(observations).hasSize(40);
        assertThat(fixtures).isEmpty();
        // 同一会话经多次并发调用后，缺少标记的请求仍不能借用最后一个完成的请求身份。
        assertThat(client.call("after-pairs", null).block(TIMEOUT).isError()).isTrue();
        assertThat(observations).doesNotContainKey("after-pairs");
        assertThat(sessions).hasSize(1);
    }

    private static void assertOk(McpSchema.CallToolResult result) {
        assertThat(result.isError()).isFalse();
        assertThat(result.content()).containsExactly(new McpSchema.TextContent("ok"));
    }

    /** 非阻塞双请求屏障。若传输层把同一会话的请求串行化，第一个请求会超时，不能误报并发通过。 */
    private static final class PairGate {
        private final Sinks.One<Void> bothEntered = Sinks.one();
        private final AtomicInteger arrived = new AtomicInteger();

        Mono<Void> arrive() {
            if (arrived.incrementAndGet() == 2) bothEntered.tryEmitEmpty();
            return bothEntered.asMono().timeout(Duration.ofSeconds(5));
        }
    }
}
