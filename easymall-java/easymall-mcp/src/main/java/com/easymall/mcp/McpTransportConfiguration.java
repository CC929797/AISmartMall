package com.easymall.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.transport.WebFluxStreamableServerTransportProvider;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/** 内部 Streamable HTTP 入口只负责请求认证和上下文提取，三个只读工具由 McpReadTools 显式注册。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "spring.ai.mcp.server", name = "protocol", havingValue = "STREAMABLE")
public class McpTransportConfiguration {
    @Bean
    McpToolAuthorizationFilter mcpToolAuthorizationFilter(StringRedisTemplate redis) {
        // MCP 只使用核销逻辑。有效期以 Web 创建的 Redis 键剩余时间为准。
        return new McpToolAuthorizationFilter(new McpCallTicketService(redis, Duration.ofSeconds(30)));
    }

    @Bean
    WebFluxStreamableServerTransportProvider verifiedTransport(
            @Qualifier("mcpServerObjectMapper") ObjectMapper mapper, McpServerStreamableHttpProperties properties) {
        // Spring AI 1.1.2 在缺少同类 Bean 时才创建默认传输。保留它的路由、心跳和会话关闭配置，
        // 只补充每次请求的上下文提取器。会话初始化、心跳等控制报文没有用户上下文。
        return WebFluxStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(mapper))
                .messageEndpoint(properties.getMcpEndpoint())
                .keepAliveInterval(properties.getKeepAliveInterval())
                .disallowDelete(properties.isDisallowDelete())
                .contextExtractor(request -> VerifiedMcpContext.extract(request.attributes()))
                .build();
    }
}
