-- 步骤14：停止旧版 web 写入后，先在现有数据库执行本迁移。
-- legacy_owner_id 只在历史会话上有值。唯一键约束每个用户最多一条历史会话，
-- 普通会话的该列为 NULL，同一用户可以创建多个普通会话。
CREATE TABLE ai_conversation (
    conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    owner_id VARCHAR(15) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    title VARCHAR(100) NOT NULL,
    archived TINYINT(1) NOT NULL DEFAULT 0,
    is_legacy TINYINT(1) NOT NULL DEFAULT 0,
    legacy_owner_id VARCHAR(15) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin
        GENERATED ALWAYS AS (CASE WHEN is_legacy = 1 THEN owner_id ELSE NULL END) STORED,
    active_message_id INT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (conversation_id),
    UNIQUE KEY uk_ai_conversation_legacy_owner (legacy_owner_id),
    KEY idx_ai_conversation_owner_updated (owner_id, updated_at, conversation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 先允许旧消息的新增字段为空，回填会话并核对归属后再收紧约束。
-- 请求唯一键限定在同一用户和会话中，历史索引支持按会话分页和读取消息 ID 上界。
ALTER TABLE agent_message
    ADD COLUMN conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN client_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN completed_at DATETIME(6) NULL,
    ADD COLUMN execution_deadline_at DATETIME(6) NULL,
    ADD UNIQUE KEY uk_agent_message_request (user_id, conversation_id, client_request_id),
    ADD KEY idx_agent_message_conversation (user_id, conversation_id, message_id);

-- 同一用户的旧消息归入一个历史会话，最早和最晚提问时间用于建立会话时间。
START TRANSACTION;
INSERT INTO ai_conversation (conversation_id, owner_id, title, is_legacy, created_at, updated_at)
SELECT UUID(), user_id COLLATE utf8mb4_bin, '历史会话', 1,
       COALESCE(MIN(send_time), CURRENT_TIMESTAMP(6)),
       COALESCE(MAX(send_time), CURRENT_TIMESTAMP(6))
FROM agent_message
WHERE user_id IS NOT NULL AND TRIM(user_id) <> ''
GROUP BY user_id COLLATE utf8mb4_bin;

-- 回填旧消息的会话 ID。按区分大小写的用户 ID 匹配，以便和后端归属检查一致。
UPDATE agent_message AS m
JOIN ai_conversation AS c ON c.legacy_owner_id = m.user_id COLLATE utf8mb4_bin
SET m.conversation_id = c.conversation_id;

-- 停服前尚未完成的旧请求不会自动重放，保留原提问并在历史中显示超时。
UPDATE agent_message
SET status = 4, error_code = 'EXECUTION_TIMEOUT', completed_at = CURRENT_TIMESTAMP(6),
    assistant_message = '回答超时，请重新发送。', biz_type = NULL, biz_data = NULL
WHERE conversation_id IS NOT NULL AND status = 1;
COMMIT;

-- 分别检查无会话 ID、会话记录缺失和所有者不一致。三个计数均为 0 时可执行末尾的收紧语句。
SELECT
    COUNT(CASE WHEN m.conversation_id IS NULL THEN 1 END) AS unassigned_messages,
    COUNT(CASE WHEN m.conversation_id IS NOT NULL AND c.conversation_id IS NULL THEN 1 END) AS missing_conversations,
    COUNT(CASE WHEN c.conversation_id IS NOT NULL
                    AND NOT (BINARY c.owner_id <=> BINARY m.user_id) THEN 1 END) AS owner_mismatches
FROM agent_message AS m
LEFT JOIN ai_conversation AS c ON c.conversation_id = m.conversation_id;

-- ALTER TABLE agent_message MODIFY conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL;
