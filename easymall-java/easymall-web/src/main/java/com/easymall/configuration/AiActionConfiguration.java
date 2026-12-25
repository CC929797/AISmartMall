package com.easymall.configuration;

import com.easymall.action.ActionExecutor;
import com.easymall.action.LocalCancellationExecutor;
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
    /**
     * 双开关控制本地取消，绝不把此执行器注册成模型可直接调用的工具。
     */
    @Bean
    @ConditionalOnProperty(name = "ai.action.cancel-order-enabled", havingValue = "true")
    public LocalCancellationExecutor localCancellationExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders,
                                                                OrderInfoService orderService) {
        return new LocalCancellationExecutor(orders, orderService);
    }

    @Bean
    public AiActionService aiActionService(AiActionMapper mapper, PlatformTransactionManager manager,
            ObjectProvider<ActionExecutor> executors, @Value("${ai.action.confirmation-ttl:5m}") Duration lifetime) {
        return new AiActionService(mapper, manager, executors.orderedStream().toList(), lifetime);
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
