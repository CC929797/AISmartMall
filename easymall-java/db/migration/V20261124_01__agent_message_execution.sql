-- Run once against the selected EasyMall MySQL database before deploying step 12.
ALTER TABLE `agent_message`
    ADD COLUMN `error_code` VARCHAR(40) NULL COMMENT 'AI执行错误码',
    ADD COLUMN `trace_id` CHAR(36) NULL COMMENT 'AI执行关联ID',
    MODIFY COLUMN `user_message` VARCHAR(1000)
        CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '用户消息',
    MODIFY COLUMN `status` TINYINT(1) DEFAULT 1 COMMENT '0:用户取消 1:回答中 2:完成 3:失败 4:超时';
