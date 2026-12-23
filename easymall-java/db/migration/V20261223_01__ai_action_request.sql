-- 步骤 23 第一阶段，MySQL 8.0.16+。手工执行一次，仅新增动作及审计表。
-- UTC 时间统一由数据库生成。原始 JSON 用 TEXT 保存，避免 MySQL JSON 重排键后影响摘要复核。
CREATE TABLE ai_action_request (
    action_id CHAR(36) NOT NULL COMMENT '服务端生成的动作 UUID，供确认、放弃和查询使用',
    owner_id VARCHAR(15) NOT NULL COMMENT '发起动作的商城用户，取自服务端登录态',
    conversation_id CHAR(36) NOT NULL COMMENT '来源聊天会话编号',
    message_id INT NOT NULL COMMENT '来源消息编号，同一消息只创建一个待确认动作',
    action_type VARCHAR(32) NOT NULL COMMENT '动作类型，预留取消订单、明细退款、确认收货和评价',
    target_id VARCHAR(64) NOT NULL COMMENT '经后端核验的业务目标编号，具体含义由动作类型决定',
    parameters_snapshot TEXT NOT NULL COMMENT '不可变参数原文，包含规则版本及用户确认的完整业务范围',
    snapshot_version INT NOT NULL COMMENT '参数结构版本，未知版本禁止执行',
    parameters_hash CHAR(64) NOT NULL COMMENT '动作、身份、目标、业务号与参数原文的 SHA-256 摘要',
    status VARCHAR(24) NOT NULL COMMENT '动作状态，独立于消息生成状态',
    expires_at DATETIME(6) NOT NULL COMMENT '允许确认的截止时间 UTC，到点即失效',
    business_request_id CHAR(36) NOT NULL COMMENT '创建时固定的业务幂等请求号，重试和查证沿用',
    business_result_id VARCHAR(64) NULL COMMENT '实际业务编号，例如渠道查证使用的原退款单号',
    result VARCHAR(48) NOT NULL COMMENT '可公开的结果码，不保存模型原文、异常或凭据',
    version BIGINT NOT NULL DEFAULT 0 COMMENT '状态版本号，用于条件更新并关联审计',
    confirmed_at DATETIME(6) NULL COMMENT '用户成功领取执行权的时间 UTC',
    next_check_at DATETIME(6) NULL COMMENT '执行超时或结果待查证时的下次核查时间 UTC',
    created_at DATETIME(6) NOT NULL COMMENT '提案创建时间 UTC',
    updated_at DATETIME(6) NOT NULL COMMENT '最后一次状态变化时间 UTC',
    finished_at DATETIME(6) NULL COMMENT '成功、失败、放弃或过期的终态时间 UTC',
    PRIMARY KEY (action_id),
    UNIQUE KEY uk_action_message (message_id),
    UNIQUE KEY uk_action_business (business_request_id),
    KEY idx_action_owner (owner_id, conversation_id, message_id),
    KEY idx_action_expire (status, expires_at),
    KEY idx_action_check (next_check_at),
    CONSTRAINT chk_ai_action_status CHECK (status IN
        ('PENDING_CONFIRMATION','EXECUTING','SUCCEEDED','FAILED','UNKNOWN','CANCELLED','EXPIRED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='AI 售后动作提案、确认和执行状态';

-- 每次状态变更和相应审计在同一事务提交。只记录必要编号，避免复制评价正文和用户敏感信息。
CREATE TABLE ai_action_audit (
    action_id CHAR(36) NOT NULL COMMENT '关联动作编号',
    version BIGINT NOT NULL COMMENT '本次变更后的动作版本，零为创建记录',
    owner_id VARCHAR(15) NOT NULL COMMENT '动作所属用户，用户确认时即为确认人',
    actor_type VARCHAR(12) NOT NULL COMMENT 'USER 表示本人确认或放弃，SYSTEM 表示系统处理',
    action_type VARCHAR(32) NOT NULL COMMENT '动作类型',
    target_id VARCHAR(64) NOT NULL COMMENT '业务目标编号',
    business_request_id CHAR(36) NOT NULL COMMENT '本次动作固定业务请求号',
    tool_name VARCHAR(64) NOT NULL COMMENT '执行工具或内部处理步骤名称',
    from_status VARCHAR(24) NULL COMMENT '变更前状态，创建时为空',
    to_status VARCHAR(24) NOT NULL COMMENT '变更后状态',
    result VARCHAR(48) NOT NULL COMMENT '脱敏后的固定结果码',
    created_at DATETIME(6) NOT NULL COMMENT '审计记录时间 UTC',
    PRIMARY KEY (action_id, version),
    KEY idx_action_audit_owner (owner_id, created_at),
    CONSTRAINT fk_action_audit_request FOREIGN KEY (action_id) REFERENCES ai_action_request(action_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='AI 售后动作状态变更及确认审计';
