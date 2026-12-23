package com.easymall.mcp;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.util.Map;

import static com.easymall.mcp.McpCallTicket.REQUEST_HEADER;
import static com.easymall.mcp.McpCallTicket.TICKET_HEADER;

/**
 * 固定服务认证通过后，区分协议控制报文与真正的 tools/call。
 * 在进入 SDK 前按本次 HTTP 正文核销票据，避免把一个用户的身份缓存到整个 MCP 会话。
 * 此模块只提供 MCP 接入。请求体限制与 WebFlux 默认缓冲上限一致，拒绝批量报文和重复 JSON 键。
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public final class McpToolAuthorizationFilter implements WebFilter {
    private static final int MAX_BYTES = 256 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final McpCallTicketService mcpCallTicketService;

    McpToolAuthorizationFilter(McpCallTicketService mcpCallTicketService) {
        this.mcpCallTicketService = mcpCallTicketService;
    }

    /**
     * 检查请求头中的凭据。
     * @param exchange 请求和响应对象
     * @param chain 过滤器链
     * @return 满足条件的请求允许继续处理，否则返回错误响应。
     */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        if (request.getMethod() != HttpMethod.POST) {
            // SSE 订阅和关闭会话只需要服务认证，不能借这些请求传递或保留用户身份。
            return hasCredentials(request.getHeaders()) ? reject(exchange, HttpStatus.FORBIDDEN) : chain.filter(exchange);
        }
        // 请求体只能消费一次。复制到有界数组并释放 Netty 缓冲区，授权通过后再把相同字节交给 SDK。
        return DataBufferUtils.join(request.getBody(), MAX_BYTES)
                .map(buffer -> {
                    try {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        return bytes;
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                })
                .defaultIfEmpty(new byte[0])
                // 授权工具调用
                .flatMap(bytes -> authorize(exchange, chain, bytes))
                .onErrorResume(DataBufferLimitException.class, e -> reject(exchange, HttpStatus.PAYLOAD_TOO_LARGE));
    }

    /**
     * 授权工具调用。
     * @param exchange 请求和响应对象
     * @param chain 过滤器链
     * @param body 请求体
     * @return 满足条件的请求允许继续处理，否则返回错误响应。
     */
    private Mono<Void> authorize(ServerWebExchange exchange, WebFilterChain chain, byte[] body) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        McpCallTicket ticket;
        McpReadCall call;
        try {
            Map<?, ?> rpc = JSON.readValue(body, Map.class);
            //
            if (rpc == null) {
                return reject(exchange, HttpStatus.BAD_REQUEST);
            }
            if (!"tools/call".equals(rpc.get("method"))) {
                // initialize、tools/list、通知和客户端返回的响应等不获得用户权限。
                return hasCredentials(headers) ? reject(exchange, HttpStatus.FORBIDDEN)
                        : forward(exchange, chain, body);
            }
            // 检查请求头和请求体的格式
            if (headers.getOrEmpty(TICKET_HEADER).size() != 1 || headers.getOrEmpty(REQUEST_HEADER).size() != 1
                    || !(rpc.get("params") instanceof Map<?, ?> params)
                    || !(params.get("name") instanceof String name)
                    || !(params.get("arguments") instanceof Map<?, ?> arguments)) {
                return reject(exchange, HttpStatus.FORBIDDEN);
            }
            // 严格校验实际请求的名称和参数
            call = McpReadCall.from(name, arguments);
            // 创建McpCallTicket对象，包含凭据
            ticket = new McpCallTicket(headers.getFirst(TICKET_HEADER), headers.getFirst(REQUEST_HEADER));
        } catch (IOException | IllegalArgumentException invalid) {
            // 解析异常可能带有请求片段，不向客户端或日志回显原始请求。
            return reject(exchange, HttpStatus.BAD_REQUEST);
        }

        // StringRedisTemplate 是同步接口，不能阻塞 Netty 事件循环。只有 Redis 原子核销成功才能进入工具。
        // 核销凭据
        return Mono.fromCallable(() -> mcpCallTicketService.consume(ticket, call))
                // 在单独的线程中执行核销操作
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(owner -> {
                    // 如果核销结果为空，则拒绝请求
                    if (owner.isEmpty()) {
                        return reject(exchange, HttpStatus.FORBIDDEN);
                    }
                    // 将核销结果和请求信息存储在请求属性中，供后续处理
                    exchange.getAttributes().put(VerifiedMcpContext.KEY, new VerifiedMcpContext(owner.get(), call));
                    // 继续处理请求
                    return forward(exchange, chain, body);
                })
                .onErrorResume(McpCallTicketService.Unavailable.class,
                        unavailable -> reject(exchange, HttpStatus.SERVICE_UNAVAILABLE));
    }

    /**
     * 检查请求头中是否包含凭据。
     * @param headers HTTP 请求头
     * @return 是否包含凭据
     */
    private static boolean hasCredentials(HttpHeaders headers) {
        return headers.containsKey(TICKET_HEADER) || headers.containsKey(REQUEST_HEADER);
    }

    /**
     * 将请求体转发给下游过滤器。
     * @param exchange 请求和响应对象
     * @param chain 过滤器链
     * @param body 请求体
     * @return 下游过滤器的处理结果
     */
    private static Mono<Void> forward(ServerWebExchange exchange, WebFilterChain chain, byte[] body) {
        var sanitized = exchange.getRequest().mutate().headers(h -> {
            h.remove(TICKET_HEADER);
            h.remove(REQUEST_HEADER);
        }).build();
        var replay = new ServerHttpRequestDecorator(sanitized) {
            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(body)));
            }
        };
        return chain.filter(exchange.mutate().request(replay).build());
    }

    /**
     * 拒绝请求并返回指定状态码。
     * @param exchange 请求和响应对象
     * @param status HTTP 状态码
     * @return 拒绝请求的响应
     */
    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }
}
