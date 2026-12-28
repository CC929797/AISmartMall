-- 升级前先执行 V20261223_01。历史动作和每条消息的首次提案均为 0，审计记录保持原样。
ALTER TABLE ai_action_request
    ADD COLUMN review_revision INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '评价提案修订号，初稿及其他动作固定为0' AFTER message_id,
    DROP INDEX uk_action_message,
    ADD UNIQUE KEY uk_action_message (message_id, review_revision),
    ADD CONSTRAINT chk_review_revision CHECK (review_revision = 0 OR action_type = 'PRODUCT_REVIEW');
