-- 步骤 21，MySQL 8。先备份并在目标库执行一次，再启动新版管理端和 Web。
-- 存量 FAQ 没有修改时间，第一次用创建时间回填。没有时间依据的记录在后台确认后再参与回答。
ALTER TABLE rag_question
    ADD COLUMN title VARCHAR(150) NULL COMMENT '来源标题，缺省展示问题',
    ADD COLUMN applicable_conditions VARCHAR(500) NULL COMMENT '政策适用条件与例外',
    ADD COLUMN enabled TINYINT NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
    ADD COLUMN effective_from DATETIME NULL COMMENT '开始生效，含边界',
    ADD COLUMN effective_to DATETIME NULL COMMENT '停止生效，不含边界',
    ADD COLUMN update_time DATETIME NULL COMMENT '最后编辑时间',
    ADD CONSTRAINT chk_faq_window CHECK (effective_to IS NULL OR effective_from IS NULL OR effective_to > effective_from);
UPDATE rag_question SET update_time = create_time WHERE update_time IS NULL;
ALTER TABLE rag_question MODIFY update_time DATETIME NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后编辑时间';

-- 当前指针行同时用于按类型加锁。第 0 版是初始化时保存的模板，保证第一次发布后也能回退。
CREATE TABLE ai_prompt_current (
    prompt_type VARCHAR(40) NOT NULL PRIMARY KEY COMMENT '提示词类型，对应 PromptTypeEnum 的 key',
    version_no BIGINT NOT NULL DEFAULT 0 COMMENT '当前生效的版本号，与提示词类型共同定位 ai_prompt_version 中的模板，0 为初始版本',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '当前生效版本记录的最后更新时间'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 提示词当前生效版本，每种提示词类型一条记录';

-- 内容不可覆盖。评测 ID、结果、执行者与内容摘要联合定位一次模板冒烟检查。
CREATE TABLE ai_prompt_version (
    prompt_type VARCHAR(40) NOT NULL COMMENT '提示词类型，对应 PromptTypeEnum 的 key',
    version_no BIGINT NOT NULL COMMENT '类型内的版本号，0 为初始版本，每次保存新草稿时递增',
    content TEXT NOT NULL COMMENT '该版本的提示词模板原文，保留命名占位符',
    content_hash CHAR(64) NOT NULL COMMENT '模板原文的 SHA-256 十六进制摘要，用于校验缓存及发布内容',
    change_note VARCHAR(300) NOT NULL COMMENT '创建此版本的原因或初始模板的来源说明',
    created_by VARCHAR(128) NOT NULL COMMENT '版本创建人账号，系统初始化时为 system',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '版本创建时间',
    evaluation_id CHAR(36) NULL COMMENT '本版本首次通过模板冒烟检查时生成的唯一编号，重复检查沿用，未通过时为空',
    smoke_result VARCHAR(500) NULL COMMENT '最近一次通过模板冒烟检查的结果摘要',
    tested_by VARCHAR(128) NULL COMMENT '最近一次通过模板冒烟检查的执行人账号',
    tested_at DATETIME NULL COMMENT '最近一次通过模板冒烟检查的时间',
    published_by VARCHAR(128) NULL COMMENT '最近一次将此版本设为生效版本的操作人账号，未发布时为空',
    published_at DATETIME NULL COMMENT '最近一次将此版本设为生效版本的时间，未发布时为空',
    PRIMARY KEY (prompt_type, version_no),
    UNIQUE KEY uk_prompt_evaluation (evaluation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 提示词版本，保存模板正文、修改说明、冒烟检查和最近发布信息';

-- 每次切换均记录新旧版本，包括回退。同一版本可以多次上线。
CREATE TABLE ai_prompt_release (
    release_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY COMMENT '发布或回退记录的自增主键',
    prompt_type VARCHAR(40) NOT NULL COMMENT '本次切换的提示词类型，对应 PromptTypeEnum 的 key',
    from_version BIGINT NOT NULL COMMENT '切换前生效的版本号',
    to_version BIGINT NOT NULL COMMENT '切换后生效的版本号，回退时指向选定的历史版本',
    evaluation_id CHAR(36) NOT NULL COMMENT '目标版本通过冒烟检查的编号，关联 ai_prompt_version.evaluation_id',
    operator_name VARCHAR(128) NOT NULL COMMENT '执行发布或回退的管理员账号',
    released_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本次发布或回退的操作时间',
    KEY ix_prompt_release (prompt_type, release_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 提示词发布与回退记录，每次切换生效版本追加一条记录';
