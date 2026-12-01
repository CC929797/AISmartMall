package com.easymall.configuration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 装配 AI 超期恢复所用的调度器及客户端超时默认值。
 * 通过属性源加载默认值，使使用外部 Web 配置文件启动时也能取得这些设置。
 */
@Configuration(proxyBeanMethods = false)
@PropertySource("classpath:ai-execution-transport.properties")
public class AiRecoveryConfiguration {
    /**
     * 创建 Spring 管理的恢复调度器，供 AiExecutionService 的定时方法按名称使用。
     * 恢复查询和终态推送走独立线程，避免占用订单调度或 AI 阻塞阶段的队列。
     */
    @Bean(defaultCandidate = false)
    public ThreadPoolTaskScheduler aiRecoveryScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("ai-recovery-");
        return scheduler;
    }
}
