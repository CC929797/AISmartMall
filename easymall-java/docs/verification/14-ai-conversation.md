# 步骤 14 AI 会话归属与历史边界

## 升级数据库

1. 选中目标 MySQL 库并确认已执行步骤 12 的迁移。停止旧版用户端后端写入。在执行前记录 `SELECT COUNT(*) FROM agent_message;` 的结果。
2. 以 UTF-8 执行会话迁移文件一次。脚本建表、扩展消息字段和索引，再为每个有历史消息的有效用户建立一条「历史会话」。旧消息的 ID 和终态保留，停服前仍处于回答中的旧消息转成超时并保留提问。原记录没有可靠的完成时刻时，保留空值。 [会话迁移 SQL](../../db/migration/V20261125_01__ai_conversation.sql)
3. 核对消息总数与步骤 1 一致，脚本末尾的 `unassigned_messages`、`missing_conversations`、`owner_mismatches` 都为 `0` 后可执行最后一行注释中的非空约束。检查到没有有效归属的历史记录时，先保留原记录并确认归属。MySQL DDL 会隐式提交，运行中断后先检查表、列和回填进度。
4. 启动新版后端和购物端。迁移由管理员执行，应用启动时不会运行 SQL。

## 接口与流程

| 操作 | 请求 |
| --- | --- |
| 新建、列表 | `POST /agent/conversations`、`GET /agent/conversations` |
| 历史分页 | `POST /agent/loadHistoryMessage`，带 `conversationId` |
| 发送 | `POST /agent/sendMessage`，带 `conversationId`、`clientRequestId`、`message` |
| 取消 | `POST /agent/cancelMessage`，带 `conversationId`、`messageId` |
| 查询消息状态 | `GET /agent/messages/{id}` |
| 归档 | `POST /agent/conversations/{id}/archive` |

用户归属从登录态取。旧版发送和历史接口在省略会话 ID 时使用该用户的历史会话，新建会话相互隔离。会话有活动消息时，归档需要等回答结束或先取消。已归档会话可以继续读历史。

同一会话的受理、取消和归档串行持有会话行锁。受理事务写入消息和活动消息 ID，再由执行服务调度模型。同一会话里的请求 ID 重试返回已存在的消息。终态通过步骤 12 的条件更新写入，按该消息 ID 释放活动槽，事务提交后推送。后端再次查询或受理时可以恢复超过执行期限的占用。 [会话事务](../../easymall-web/src/main/java/com/easymall/service/AiConversationService.java) · [模型执行](../../easymall-web/src/main/java/com/easymall/service/AiExecutionService.java)

模型读取同一用户、同一会话中早于当前消息的已完成轮次，最多考察最近 10 轮。默认历史预算为 2048 个估算 Token，以完整的一问一答为单位保留。当前提问和当次检索结果有独立的请求内容。商品卡片历史只带当前在售商品 ID，订单卡片历史只带归属本人且未删除的订单 ID。 [历史上下文](../../easymall-web/src/main/java/com/easymall/component/AiHistoryContext.java)

购物端切换会话时重新加载历史，推送按 `conversationId` 和 `messageId` 关联。活动消息可以通过状态接口恢复终态。同一页面内切换会话后，网络未确认的发送会保留请求 ID 和输入，重试同一内容时复用该请求 ID。

## 2026-11-25 验证

| 项目 | 结果 |
| --- | --- |
| MySQL 8.4.9 隔离库迁移 | 合成旧问题和旧回答迁入「历史会话」，迁移前后的消息总数相同。停服前活跃的合成消息显示超时。无归属、缺失会话、属主不一致计数均为 `0`。 |
| 会话归属与并发 | 跨用户的查询、发送、取消和归档被拒绝。并发提交相同请求 ID 生成一条消息，仅一个调用获得执行权。另一会话可以独立发送。取消、完成、逾期恢复和迟到回调均通过。 |
| 模型历史 | 覆盖本会话已完成历史、按完整轮次截断、在售商品与本人订单的 ID 核对。 |
| 购物端 | 101 项测试通过，包含 GET 请求、旧会话迟到推送和请求 ID 重试。Vite 生产构建通过。 |
| Java 后端 | common 389 项、web 172 项通过，含隔离 MySQL 集成测试。 |

开发库待执行迁移。模型分支使用测试替身验证，开发页面联调可在实际迁移后进行。
