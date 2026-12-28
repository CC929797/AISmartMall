-- 仅用于本项目开发库的 FAQ 27，MySQL 8。通过 mysql 客户端执行，遇错停止并回滚，不使用 --force。
-- 已在后台保存过第 2 版的环境无需重复执行。知识、请求版本和任务同一事务提交，发布版本由 Worker 写入。
SET NAMES utf8mb4;
START TRANSACTION;
SET @faq_old = '已发货订单可办理确认收货。部分退款订单还需剩余商品已发货，物流处于运输中或已送达。已退款明细不参与收货，存在退款处理中的明细时整单暂不能确认。请在实际收到全部待收商品后操作。';
SET @faq_new = '待付款、待发货的订单不能确认收货。已发货订单可以确认收货，请在实际收到并核对全部待收商品后操作。部分退款后，剩余商品必须已发货且物流处于运输中或已送达，已退款明细不参与收货。只要有明细正在退款，整笔订单暂时不能确认收货。';
-- 同时锁定原题和已发布版本。编号复用、内容已改或仍有未发布修改时跳过，避免误改其他政策。
UPDATE rag_question q JOIN search_sync_state s ON s.task_type='FAQ_VECTOR' AND s.biz_key='27'
SET q.answer=@faq_new, q.applicable_conditions='商城订单各状态下的确认收货规则', q.update_time=NOW(),
    s.requested_version=2, s.updated_at=UTC_TIMESTAMP(6)
WHERE q.question_id=27 AND q.enabled=1 AND q.question='哪些订单可以确认收货？部分退款后还能确认收货吗？'
  AND q.applicable_conditions='已发货或部分退款的商城订单' AND BINARY q.answer=BINARY @faq_old
  AND s.requested_version=1 AND s.published_version=1;
SET @faq_changed = ROW_COUNT();
-- 与 BusinessTaskService 投递的空 JSON 任务一致。后台必须先写入向量，才会将 published_version 推进至 2。
INSERT INTO business_task (task_id,task_type,biz_key,biz_version,payload,payload_hash,status,attempts,max_attempts,next_run_at,created_at,updated_at)
SELECT REPLACE(UUID(),'-',''),'FAQ_VECTOR','27',2,'{}',SHA2('{}',256),'READY',0,3,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)
WHERE @faq_changed > 0;
COMMIT;
SELECT @faq_changed AS affected_rows, requested_version,published_version FROM search_sync_state WHERE task_type='FAQ_VECTOR' AND biz_key='27';
