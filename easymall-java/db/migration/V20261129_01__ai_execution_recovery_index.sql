-- 步骤 15 使用状态和截止时间按批扫描超期 AI 消息。
-- 先确认步骤 14 已新增 execution_deadline_at，再对目标库执行一次。
ALTER TABLE agent_message
    ADD INDEX idx_agent_message_execution_deadline (status, execution_deadline_at, message_id);
