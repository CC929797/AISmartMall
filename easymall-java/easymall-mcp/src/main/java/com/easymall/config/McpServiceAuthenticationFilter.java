package com.easymall.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.regex.Pattern;

/**
 * MCP 模块仅供受控服务调用，所有请求在进入协议处理前校验凭据。
 */
@Component
// 先检查固定服务凭据，再由工具过滤器读取请求正文和访问 Redis，未认证请求不消耗用户票据。
@Order(Ordered.HIGHEST_PRECEDENCE)
public class McpServiceAuthenticationFilter implements WebFilter {
    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    private static final String BEARER_PREFIX = "Bearer ";
    private final byte[] expectedToken;

    public McpServiceAuthenticationFilter(@Value("${MCP_SERVICE_TOKEN:}") String configuredToken) {
        expectedToken = TOKEN_FORMAT.matcher(configuredToken).matches()
                ? configuredToken.getBytes(StandardCharsets.US_ASCII) : null;
    }
    /**
     * 验证身份服务

     * 收到 HTTP 请求
     *        ↓
     * 获取 Authorization
     *        ↓
     * 验证服务认证凭据
     *        ↓
     * 是否为可信服务
     *    ┌───┴───┐
     *    否      是
     *    ↓       ↓
     *  拒绝请求   继续执行
     */

    /**
     * 检查请求头中的凭据。
     * @param exchange 请求和响应对象
     * @param chain 过滤器链
     * @return 满足条件的请求允许继续处理，否则返回错误响应。
     */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        // 本阶段仅开放服务调用，拒绝带浏览器来源的请求。
        if (headers.containsKey(HttpHeaders.ORIGIN)) {
            exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return exchange.getResponse().setComplete();
        }

        // 获取 Authorization 头
        List<String> authorization = headers.getOrEmpty(HttpHeaders.AUTHORIZATION);
        // 只允许一个凭据
        // 校验请求头中的凭据格式和内容
        if (authorization.size() != 1 || !matchesToken(authorization.getFirst())) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"easymall-mcp\"");
            return exchange.getResponse().setComplete();
        }
        // 认证完成后下游只需要知道过滤器已放行，协议处理器和工具不需要接触长期服务凭据。
        var sanitized = exchange.getRequest().mutate().headers(h -> h.remove(HttpHeaders.AUTHORIZATION)).build();
        // 继续执行下游过滤器
        return chain.filter(exchange.mutate().request(sanitized).build());
    }

    /**
     * 校验请求头中的凭据是否匹配。
     */
    private boolean matchesToken(String header) {
        if (expectedToken == null || header.length() > BEARER_PREFIX.length() + 128
                || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return false;
        }
        String supplied = header.substring(BEARER_PREFIX.length());
        return TOKEN_FORMAT.matcher(supplied).matches()
                && MessageDigest.isEqual(expectedToken, supplied.getBytes(StandardCharsets.US_ASCII));
    }
}
