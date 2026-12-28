# 步骤 23 · 4.3 商品文字首评

## 上线与恢复

1. 在 MySQL 8.0.16 或更高版本上核对下方结构，确保已完成步骤 23 的第一阶段迁移。备份动作及审计表，确认原唯一索引 `uk_action_message` 仅含 `message_id`，尚无 `review_revision` 字段。
2. 执行一次 [V20261228_01__ai_review_revision.sql](../../db/migration/V20261228_01__ai_review_revision.sql)。既有行与首次提案均为第 0 版，只有商品评价允许增加版次。核对历史行数和索引列顺序。DDL 可能等待元数据锁，遇到超时先核对结构，不盲目重复执行。
3. Web 和 MCP 两端 `application-dev.yml` 都在 `ai.action` 下设置了 `enabled: true`、`executor: mcp`、`review-enabled: true`。公共配置的评价开关默认关闭。开发配置受 Git 忽略，其他环境需自行设置。检查两端共用相同的服务凭据、Redis 和商城数据库，先重启 MCP，再重启 Web，最后刷新前端。
4. 回退功能时可先停止生成新提案，查清已执行和待核实动作，再关闭两端评价开关并重启。保留修订号、历史快照和审计记录。出现多个版次后不能直接恢复单列唯一键，结构恢复须使用迁移前备份并核对迁移后新增的业务记录。

```sql
SHOW CREATE TABLE ai_action_request;
SELECT COUNT(*) AS action_count FROM ai_action_request;
-- 迁移后核对两个索引列，首列为 message_id，次列为 review_revision。
SHOW INDEX FROM ai_action_request WHERE Key_name='uk_action_message';
```

## 调用链

```text
ChatComponent.answer → OrderReviewService.parse / prepare
  → OrderInfoMapper.reviewLines（本人已完成订单，主单未首评，明细正常）
  → review_proposal → ReviewCard.vue 选择商品、填写体验、选择星级
  → 可选 polish（只整理标点，失败保留原话）
  → OrderReviewController.draft → OrderReviewService.propose
  → AiActionService.create / reviseReview → PENDING_CONFIRMATION
  → 用户核对实际正文、星级、明细、实付金额和倒计时
  → AgentActionController.confirm → AiActionService.confirm
      ├─ local → LocalReviewExecutor
      └─ mcp → McpActionExecutor.review → McpActionClient
              → 独立票据 → McpActionTools → McpActionHandler → LocalReviewExecutor
  → 事务内锁定动作及主单，校验快照、绑定明细号、OrderCommentService.postItemComment
  → 评价成功；回执不明时通过 lookupProductReview 查证，不重发
```

- 主单仍以 `order_comment.order_id` 唯一。多明细可以选择具体商品和规格，但发表后同单其他明细也不再提供首评。候选按下单时间倒序，最多 20 条，较早订单可用明细号定位。
- 只说五星时不编写体验。模型整理仅在用户主动点击时调用，按字符核对输出，只允许添加中文逗号和句号。用户负责核实真实体验。星级为 1 至 5，正文最长 300 字。本阶段没有图片和追评入口。
- 编辑框的临时输入只保留在当前页面。点击“更新确认卡”后才在同一事务内撤销旧卡、写入下一版和新动作号。确认请求体为空，不能替换评价内容。重新打开会话按消息号读取最新提案。

## 页面验收

仅在可公开发布合成评价的测试环境执行最终发表。执行前准备一笔已完成且未评价的订单，最好有两条商品明细。

| 操作 | 预期 |
| --- | --- |
| 发送“帮我给刚刚购买的鱼竿写一个五星好评。” | 名称匹配到可评价鱼竿时预选五颗星，正文为空，不能直接发表。没有合格订单时给出提示 |
| 发送“我要评价”或“评价订单 A1” | 展示本人可选商品。A1 替换成实际测试订单号，多件时需要选择 |
| 发送“评价明细号：A1_2”，将 A1_2 换成第二条明细 | 显示第二件商品及其规格。不能选其他账号、未完成、已退款或已首评明细 |
| 输入“竿子轻握着顺手”，点击“AI 整理断句” | 可以补标点或返回原文，不增加包装、物流等体验，不自动提交 |
| 生成确认卡，另开页面保留原卡。回到当前页改为四星、修改正文，再更新确认卡 | 新卡展示新星级和原文，另一页面旧卡无法发表。刷新会话可恢复新卡 |
| 点击放弃或等五分钟过期，再尝试确认 | 不产生评价。再次评价需新发请求 |
| 重新生成并确认，连续点击、刷新会话 | 只写入一条首评，订单页和商品页核对目标、规格、正文与星级 |
| 询问“怎么评价订单？”或“查看评价” | 不创建评价提案。聊天中只输入“确认发表”不能执行写入 |

## 自动化覆盖边界

- `OrderReviewServiceTest` 和 `ChatResponseBoundaryTest` 验证请求识别、卡片协议、归属、草稿与模型输出限制。模型使用测试替身。
- `ReviewMySqlIT` 在隔离 MySQL 验证真实 Mapper 与事务，覆盖修订、并发、越权、过期、篡改、撤销、回滚和回执丢失。远程分支在进程内调用处理器。
- `McpActionToolsIT` 使用独立 Web JVM、真实 HTTP、Redis 与 MySQL 临时表，业务服务使用替身，验证工具权限、参数、重启和只读查证。
- 前端 `tests/action-review.test.mjs` 通过内存 DOM 操作实际 Vue 组件，网络请求使用替身。上述测试不代替真实模型和浏览器端到端验收。
