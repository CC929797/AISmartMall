package com.easymall.mcp;

import com.easymall.action.ActionExecutor;
import com.easymall.action.LocalCancellationExecutor;
import com.easymall.action.LocalRefundExecutor;
import com.easymall.action.LocalReceiptExecutor;
import com.easymall.action.LocalReviewExecutor;
import com.easymall.service.OrderCommentService;
import org.springframework.transaction.PlatformTransactionManager;
import com.easymall.mappers.RefundRequestMapper;
import com.easymall.refund.RefundService;
import com.easymall.action.McpActionHandler;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.service.OrderInfoService;
import java.util.Optional;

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
    McpToolAuthorizationFilter mcpToolAuthorizationFilter(StringRedisTemplate redis, Optional<McpActionTools> actions) {
        // MCP 只使用核销逻辑。有效期以 Web 创建的 Redis 键剩余时间为准。
        return new McpToolAuthorizationFilter(new McpCallTicketService(redis, Duration.ofSeconds(30)), actions.map(McpActionTools::operations).orElseGet(java.util.Set::of));
    }

    /** 取消与退款分别受开关控制，未启用的操作不注册执行器、工具或票据核销权限。 */
    @Bean
    @ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "cancel-order-enabled"}, havingValue = "true")
    @ConditionalOnProperty(name = "ai.action.executor", havingValue = "mcp")
    LocalCancellationExecutor cancelHandler(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, OrderInfoService service) {
        return new LocalCancellationExecutor(orders, service);
    }

    @Bean
    @ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "refund-enabled"}, havingValue = "true")
    @ConditionalOnProperty(name = "ai.action.executor", havingValue = "mcp")
    LocalRefundExecutor refundHandler(RefundRequestMapper requests, RefundService service) {
        return new LocalRefundExecutor(requests, service);
    }

    /** 同时满足动作总开关、收货开关和远程模式才暴露两个收货工具。绑定和订单更新共用事务管理器。 */
    @Bean
    @ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "confirm-receipt-enabled"}, havingValue = "true")
    @ConditionalOnProperty(name = "ai.action.executor", havingValue = "mcp")
    LocalReceiptExecutor receiptHandler(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, AiActionMapper actions,
                                        OrderInfoService service, PlatformTransactionManager manager) {
        return new LocalReceiptExecutor(orders, actions, service, manager);
    }

    /** 总开关、评价授权和远程模式均生效时才注册发表与查证工具。 */
    @Bean
    @ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "review-enabled"}, havingValue = "true")
    @ConditionalOnProperty(name = "ai.action.executor", havingValue = "mcp")
    LocalReviewExecutor reviewHandler(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, AiActionMapper actions,
                                      OrderCommentService comments, PlatformTransactionManager manager) {
        return new LocalReviewExecutor(orders, actions, comments, manager);
    }

    /** MCP 进程中的执行器只调用本进程业务服务。没有业务开关时，工具集合为空。 */
    @Bean
    @ConditionalOnProperty(name = "ai.action.enabled", havingValue = "true")
    @ConditionalOnProperty(name = "ai.action.executor", havingValue = "mcp")
    McpActionTools mcpActionTools(AiActionMapper actions, org.springframework.beans.factory.ObjectProvider<ActionExecutor> enabled) {
        return new McpActionTools(new McpActionHandler(actions, enabled.stream().toArray(ActionExecutor[]::new)));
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
