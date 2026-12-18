package com.easymall.service;

import com.easymall.entity.enums.PromptTypeEnum;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 旧 Redis 数据不在 SQL 迁移脚本内。仅由管理端完成一次导入，Web 服务只读取已发布的版本。
 */
@Component
public class PromptVersionBootstrap {
    private static final Logger LOG = LoggerFactory.getLogger(PromptVersionBootstrap.class);
    private final PromptVersionService promptVersionService;

    public PromptVersionBootstrap(PromptVersionService promptVersionService) {
        this.promptVersionService = promptVersionService;
    }

    /**
     * 初始化提示词模板
     */
    @EventListener(ApplicationReadyEvent.class)
    public void initialize() {
        for (var template : PromptTypeEnum.getPrompts()) {
            try {
                // 初始化提示词模板
                promptVersionService.initialize(template.key());
            } catch (org.springframework.data.redis.RedisConnectionFailureException unavailable) {
                // 连接中断时不把缺失的旧模板固化到数据库。其他已迁移的类型仍可正常使用。
                LOG.warn("旧模板 {} 暂时无法导入，请恢复 Redis 后重启管理端。", template.key());
            }
        }
    }
}
