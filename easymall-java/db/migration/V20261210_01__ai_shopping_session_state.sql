-- 先完成步骤 14 的会话表迁移，再执行此脚本一次，最后启动新版 Web。
-- 历史会话允许为空。后续完成一轮导购时，按当前实际展示的 SKU 初始化带版本的状态。
ALTER TABLE ai_conversation
    ADD COLUMN shopping_state JSON NULL COMMENT '带版本的导购需求、推荐列表和选中规格';
