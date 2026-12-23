package com.easymall.mcp;

import com.easymall.security.CurrentUser;
import com.easymall.entity.dto.ToolResult;
import com.easymall.mcp.ReadModels.OrderSummary;
import com.easymall.mcp.ReadModels.ProductDetail;
import com.easymall.mcp.ReadModels.ProductStock;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpTransportSessionNotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 商城内部只读调用的可信入口。默认关闭；开启后接管聊天中的指定主订单查询，列表仍在本地处理。
 * 只接受后端解析的 CurrentUser 和限定的只读操作。禁止将本类注册为模型工具或直接接收浏览器的身份字段。
 */
@Component
@ConditionalOnProperty(name = "ai.mcp.read-client.enabled", havingValue = "true")
public final class McpReadClient implements AutoCloseable {
    private static final String KEY = "easymall.call";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final McpCallTicketService mcpCallTicketService;
    private final McpAsyncClient mcpAsyncClient;
    private final Mono<McpSchema.InitializeResult> ready;

    public McpReadClient(StringRedisTemplate redis, @Value("${MCP_SERVICE_TOKEN:}") String serviceToken,
                         @Value("${ai.mcp.read-client.port:8084}") int port,
                         @Value("${ai.mcp.read-client.ticket-ttl-seconds:30}") int seconds) {
        if (!serviceToken.matches("[A-Za-z0-9_-]{32,128}") || port < 1 || port > 65535) {
            throw new IllegalArgumentException("MCP 内部服务配置无效");
        }
        mcpCallTicketService = new McpCallTicketService(redis, Duration.ofSeconds(seconds));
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
        mcpAsyncClient = McpClient.async(transport).initializationTimeout(Duration.ofSeconds(5))
                .requestTimeout(Duration.ofSeconds(10)).build();
        // 首次有调用时才初始化。只共享成功的协议握手，不缓存用户、票据、响应或握手失败。
        ready = Mono.defer(mcpAsyncClient::initialize).cache(result -> Duration.ofMillis(Long.MAX_VALUE),
                error -> Duration.ZERO, () -> Duration.ZERO);
    }

    /**
     * 查询单笔订单摘要。
     * 单笔订单只有一个资源目标。远端返回的主订单号必须与本次票据绑定的订单号完全一致。
     * @param user 当前用户
     * @param orderId 订单号
     */
    public Mono<Optional<OrderSummary>> order(CurrentUser user, String orderId) {
        return read(user, new McpReadCall(McpReadCall.Operation.ORDER_SUMMARY, orderId),
                OrderSummary.class, OrderSummary::orderId);
    }

    /**
     * 查询指定商品详情。
     * 给已经确定商品 ID 的调用方使用，关键词检索和批量 SKU 排序仍由原导购流程处理。
     * @param user 当前用户
     * @param productId 商品 ID
     */
    public Mono<Optional<ProductDetail>> detail(CurrentUser user, String productId) {
        return read(user, new McpReadCall(McpReadCall.Operation.PRODUCT_DETAIL, productId),
                ProductDetail.class, ProductDetail::productId);
    }

    /**
     * 查询指定商品各 SKU 的可售状态，不把整件商品的库存套用到某个规格。
     * @param user 当前用户
     * @param productId 商品 ID
     */
    public Mono<Optional<ProductStock>> stock(CurrentUser user, String productId) {
        return read(user, new McpReadCall(McpReadCall.Operation.PRODUCT_STOCK, productId),
                ProductStock.class, ProductStock::productId);
    }

    /**
     * 解析并验证工具返回结果
     * 只接受约定的一条文本结果，按当前工具对应的 DTO 反序列化。仅 NOT_FOUND 可视为正常空结果。
     * 对端异常、响应缺字段、返回其他资源等都不能直接发给用户，也不能回退到本地绕过权限检查。
     */
    private <T> Mono<Optional<T>> read(CurrentUser user, McpReadCall call, Class<T> type, Function<T, String> id) {
        // 管理调用流程和会话恢复后开始远程调用
        return call(user, call).map(result -> {
            if (Boolean.FALSE.equals(result.isError()) && result.content().size() == 1
                    && result.content().getFirst() instanceof McpSchema.TextContent text) {
                try {
                    // 解析工具返回结果
                    ToolResult<T> response = JSON.readValue(text.text(),
                            JSON.getTypeFactory().constructParametricType(ToolResult.class, type));
                    // 验证工具返回结果
                    if (!response.success() && "NOT_FOUND".equals(response.code()) && response.data() == null) {
                        return Optional.<T>empty();
                    }
                    // 验证工具返回结果
                    if (response.success() && "OK".equals(response.code()) && response.data() != null
                            && call.resourceId().equals(id.apply(response.data()))) {
                        return Optional.of(response.data());
                    }
                } catch (IOException invalid) {
                    // 解析异常可能携带远端内容，统一转为下面的固定错误。
                }
            }
            throw new IllegalStateException("MCP 只读响应无效");
        }).switchIfEmpty(Mono.error(new IllegalStateException("MCP 未返回响应")));
    }

    /**
     * 管理调用流程和会话恢复
     * 每次订阅单独签发。即使两个用户同时调用同一个工具，Redis 票据、请求号与传输上下文也相互独立。
     * 只将业务参数发送给 SDK，不透传原始模型参数。失败时不借用其他用户或跳过权限校验。
     */
    Mono<McpSchema.CallToolResult> call(CurrentUser user, McpReadCall call) {
        return ready.flatMap(ignored -> sendOnce(user, call)
                        // MCP 重启后旧协议会话已不存在。等待 SDK 的新握手，再为原用户和原资源重新签票。
                        // 恢复分支只调用 sendOnce，不递归进入 call。第二次失败直接上报，仍受外层查询超时约束。
                        .onErrorResume(this::lostSession, failure ->
                                mcpAsyncClient.initialize().flatMap(session -> sendOnce(user, call))))
                // SDK 异常可能包含远程响应或传输细节。对上层只提供稳定的错误，不传递原始异常链。
                .onErrorMap(error -> new IllegalStateException("MCP 只读调用未完成"));
    }

    /**
     * 签发票据并执行一次远程调用
     * 一次发送只绑定一张票。即使服务端在发现旧会话之前已经核销了票据，恢复请求也能独立通过授权。
     * 初始握手和恢复握手都在本方法外部完成，避免把本次订阅的用户票据带入协议初始化。
     */
    private Mono<McpSchema.CallToolResult> sendOnce(CurrentUser user, McpReadCall call) {
        // 签发票据
        return Mono.fromCallable(() -> mcpCallTicketService.issue(user, call))
                // 签发票据可能需要读 Redis
                .subscribeOn(Schedulers.boundedElastic())
                // 开始调用
                .flatMap(ticket -> mcpAsyncClient.callTool(new McpSchema.CallToolRequest(call.operation().tool(), call.arguments()))
                        .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, McpTransportContext.create(Map.of(KEY, ticket)))));
    }

    /**
     * SDK 0.17.0 收到会话失效的 404 时，会先清空初始化状态，再以普通异常结束正在等待的请求。
     * 除了明确的协议异常，只兼容该版本在清理等待队列时发出的固定信号。其他错误（包括 403、503、
     * 超时或查无订单）一律不触发重新签票。升级 SDK 时需回测跨进程的会话失效场景。
     */
    private boolean lostSession(Throwable failure) {
        return failure instanceof McpTransportSessionNotFoundException
                || (failure.getClass() == RuntimeException.class && !mcpAsyncClient.isInitialized()
                && "MCP session with server terminated".equals(failure.getMessage()));
    }

    private static boolean isCall(String body) {
        if (body == null) return false;
        try {
            return "tools/call".equals(JSON.readTree(body).path("method").asText());
        } catch (IOException invalid) {
            throw new IllegalArgumentException("MCP 请求类型无效");
        }
    }

    @Override
    public void close() {
        mcpAsyncClient.closeGracefully().block(Duration.ofSeconds(5));
    }
}
