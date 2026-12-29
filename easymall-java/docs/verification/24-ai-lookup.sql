-- 仅供有权限的运维人员在商城库只读排查。将 1235 换成实际 messageId。
-- 不返回用户原文、动作快照、地址、Token 或执行票据。业务号只在受控数据库会话中查看。
SELECT m.message_id, m.trace_id, m.status AS message_status, m.biz_type, m.error_code,
       a.action_id, a.action_type, a.status AS action_status, a.business_request_id,
       a.business_result_id, h.version, h.tool_name, h.from_status, h.to_status, h.result, h.created_at
FROM agent_message m
LEFT JOIN ai_action_request a ON a.message_id = m.message_id AND a.owner_id = m.user_id
LEFT JOIN ai_action_audit h ON h.action_id = a.action_id AND h.owner_id = a.owner_id
WHERE m.message_id = 1235
ORDER BY a.created_at, a.action_id, h.version;

-- 确定异常的写动作只查证，不能按此列表直接重放。
SELECT message_id, action_id, action_type, status, result, updated_at
FROM ai_action_request
WHERE status IN ('UNKNOWN', 'FAILED')
ORDER BY updated_at DESC LIMIT 50;

SELECT task_id, task_type, attempts, max_attempts, status, last_error, updated_at
FROM business_task
WHERE status IN ('RETRY', 'DEAD')
ORDER BY updated_at DESC LIMIT 50;
