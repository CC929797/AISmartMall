-- 仅用于已执行旧版 V20261214_01 且表结构未另行修改的 MySQL 8 数据库。
-- 新版 V20261214_01 已包含全部注释，首次安装无需再执行本脚本。
-- MODIFY COLUMN 保留原有列定义，主键和索引沿用已有约束，无需重建表或重新导入数据。

-- 旧脚本最后一次 MODIFY 未声明 COMMENT，需恢复创建列时的注释。
ALTER TABLE rag_question
    MODIFY COLUMN update_time DATETIME NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后编辑时间';

ALTER TABLE ai_prompt_current
    COMMENT = 'AI 提示词当前生效版本，每种提示词类型一条记录',
    MODIFY COLUMN prompt_type VARCHAR(40) NOT NULL COMMENT '提示词类型，对应 PromptTypeEnum 的 key',
    MODIFY COLUMN version_no BIGINT NOT NULL DEFAULT 0 COMMENT '当前生效的版本号，与提示词类型共同定位 ai_prompt_version 中的模板，0 为初始版本',
    MODIFY COLUMN updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '当前生效版本记录的最后更新时间';

ALTER TABLE ai_prompt_version
    COMMENT = 'AI 提示词版本，保存模板正文、修改说明、冒烟检查和最近发布信息',
    MODIFY COLUMN prompt_type VARCHAR(40) NOT NULL COMMENT '提示词类型，对应 PromptTypeEnum 的 key',
    MODIFY COLUMN version_no BIGINT NOT NULL COMMENT '类型内的版本号，0 为初始版本，每次保存新草稿时递增',
    MODIFY COLUMN content TEXT NOT NULL COMMENT '该版本的提示词模板原文，保留命名占位符',
    MODIFY COLUMN content_hash CHAR(64) NOT NULL COMMENT '模板原文的 SHA-256 十六进制摘要，用于校验缓存及发布内容',
    MODIFY COLUMN change_note VARCHAR(300) NOT NULL COMMENT '创建此版本的原因或初始模板的来源说明',
    MODIFY COLUMN created_by VARCHAR(128) NOT NULL COMMENT '版本创建人账号，系统初始化时为 system',
    MODIFY COLUMN created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '版本创建时间',
    MODIFY COLUMN evaluation_id CHAR(36) NULL COMMENT '本版本首次通过模板冒烟检查时生成的唯一编号，重复检查沿用，未通过时为空',
    MODIFY COLUMN smoke_result VARCHAR(500) NULL COMMENT '最近一次通过模板冒烟检查的结果摘要',
    MODIFY COLUMN tested_by VARCHAR(128) NULL COMMENT '最近一次通过模板冒烟检查的执行人账号',
    MODIFY COLUMN tested_at DATETIME NULL COMMENT '最近一次通过模板冒烟检查的时间',
    MODIFY COLUMN published_by VARCHAR(128) NULL COMMENT '最近一次将此版本设为生效版本的操作人账号，未发布时为空',
    MODIFY COLUMN published_at DATETIME NULL COMMENT '最近一次将此版本设为生效版本的时间，未发布时为空';

ALTER TABLE ai_prompt_release
    COMMENT = 'AI 提示词发布与回退记录，每次切换生效版本追加一条记录',
    MODIFY COLUMN release_id BIGINT NOT NULL AUTO_INCREMENT COMMENT '发布或回退记录的自增主键',
    MODIFY COLUMN prompt_type VARCHAR(40) NOT NULL COMMENT '本次切换的提示词类型，对应 PromptTypeEnum 的 key',
    MODIFY COLUMN from_version BIGINT NOT NULL COMMENT '切换前生效的版本号',
    MODIFY COLUMN to_version BIGINT NOT NULL COMMENT '切换后生效的版本号，回退时指向选定的历史版本',
    MODIFY COLUMN evaluation_id CHAR(36) NOT NULL COMMENT '目标版本通过冒烟检查的编号，关联 ai_prompt_version.evaluation_id',
    MODIFY COLUMN operator_name VARCHAR(128) NOT NULL COMMENT '执行发布或回退的管理员账号',
    MODIFY COLUMN released_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本次发布或回退的操作时间';
