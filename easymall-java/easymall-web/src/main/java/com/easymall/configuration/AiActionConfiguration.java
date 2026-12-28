package com.easymall.configuration;

import com.easymall.action.ActionExecutor;
import com.easymall.action.LocalCancellationExecutor;
import com.easymall.action.LocalRefundExecutor;
import com.easymall.action.LocalReceiptExecutor;
import com.easymall.action.LocalReviewExecutor;
import com.easymall.service.OrderCommentService;
import com.easymall.mappers.RefundRequestMapper;
import com.easymall.refund.RefundService;
import com.easymall.action.McpActionExecutor;
import com.easymall.mcp.McpActionClient;
import com.easymall.mcp.McpCallTicketService;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.service.OrderInfoService;
import com.easymall.action.AiActionService;
import com.easymall.mappers.AiActionMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Duration;

/**
 * 未显式开启时不启动动作接口或查证任务，允许先部署代码再迁移数据库。
 * 即使打开基础设施开关，也只有注册了 ActionExecutor 的动作能创建提案。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "ai.action.enabled", havingValue = "true")
public class AiActionConfiguration {
    /** 远程模式按需创建一个无用户状态的客户端。每次发送仍会独立握手、签票和校验响应。 */
    @Bean
    @org.springframework.context.annotation.Lazy
    @ConditionalOnProperty(name = "ai.action.executor", havingValue = "mcp")
    public McpActionClient actionClient(StringRedisTemplate redis, @Value("${MCP_SERVICE_TOKEN:}") String token,
            @Value("${ai.mcp.read-client.port:8084}") int port,
            @Value("${ai.mcp.read-client.ticket-ttl-seconds:30}") int seconds) {
        return new McpActionClient(new McpCallTicketService(redis, Duration.ofSeconds(seconds)), token, port);
    }

    /** 每个动作只选择一条路径，远端故障不能自动切回本地。 */
    @Bean
    @ConditionalOnProperty(name = "ai.action.cancel-order-enabled", havingValue = "true")
    public ActionExecutor cancellationExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders,
            OrderInfoService orderService, ObjectProvider<McpActionClient> client,
            @Value("${ai.action.executor:local}") String executor) {
        return switch (executor) {
            case "local" -> new LocalCancellationExecutor(orders, orderService);
            case "mcp" -> new McpActionExecutor(orders, client.getObject());
            default -> throw new IllegalArgumentException("ai.action.executor 仅支持 local 或 mcp");
        };
    }

    /** 退款权限单独开启。远程分支只读取本地订单事实，资金操作由 MCP 端既有退款服务执行。 */
    @Bean
    @ConditionalOnProperty(name = "ai.action.refund-enabled", havingValue = "true")
    public ActionExecutor refundExecutor(RefundRequestMapper requests, RefundService refunds,
            ObjectProvider<McpActionClient> client, @Value("${ai.action.executor:local}") String executor) {
        return switch (executor) {
            case "local" -> new LocalRefundExecutor(requests, refunds);
            case "mcp" -> McpActionExecutor.refund(requests, client.getObject());
            default -> throw new IllegalArgumentException("ai.action.executor 仅支持 local 或 mcp");
        };
    }

    /** 收货单独授权。远程模式只装配 MCP 执行器，遇到超时不能切换到本地再确认一次。 */
    @Bean
    @ConditionalOnProperty(name = "ai.action.confirm-receipt-enabled", havingValue = "true")
    public ActionExecutor receiptExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, AiActionMapper actions,
            OrderInfoService service, PlatformTransactionManager manager, ObjectProvider<McpActionClient> client,
            @Value("${ai.action.executor:local}") String executor) {
        return switch (executor) {
            case "local" -> new LocalReceiptExecutor(orders, actions, service, manager);
            case "mcp" -> McpActionExecutor.receipt(orders, client.getObject());
            default -> throw new IllegalArgumentException("ai.action.executor 仅支持 local 或 mcp");
        };
    }

    @Bean
    public AiActionService aiActionService(AiActionMapper mapper, PlatformTransactionManager manager,
            ObjectProvider<ActionExecutor> executors, @Value("${ai.action.confirmation-ttl:5m}") Duration lifetime) {
        return new AiActionService(mapper, manager, executors.orderedStream().toList(), lifetime);
    }

    /** 每次部署只启用一种评价执行路径。MCP 不可用时不会改走本地补发。 */
    @Bean
    @ConditionalOnProperty(name = "ai.action.review-enabled", havingValue = "true")
    public ActionExecutor reviewExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, AiActionMapper actions,
            OrderCommentService comments, PlatformTransactionManager manager, ObjectProvider<McpActionClient> client,
            @Value("${ai.action.executor:local}") String executor) {
        return switch (executor) {
            case "local" -> new LocalReviewExecutor(orders, actions, comments, manager);
            case "mcp" -> McpActionExecutor.review(orders, client.getObject());
            default -> throw new IllegalArgumentException("ai.action.executor 仅支持 local 或 mcp");
        };
    }

    /**
     * 独立线程执行查证，避免阻塞支付补偿、退款补偿和聊天超时清理。
     */
    @Bean(defaultCandidate = false)
    public ThreadPoolTaskScheduler aiActionScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("ai-action-check-");
        return scheduler;
    }

    @Bean
    public Recovery aiActionRecovery(AiActionService aiActionService) {
        return new Recovery(aiActionService);
    }

    /**
     * 仅查证已有结果，不为过期提案或未决动作重新提交业务。
     */
    public record Recovery(AiActionService aiActionService) {
        @Scheduled(initialDelay = 15000, fixedDelay = 15000, scheduler = "aiActionScheduler")
        public void check() {
            aiActionService.recoverDue();
        }
    }
}
