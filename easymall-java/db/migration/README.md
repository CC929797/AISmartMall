# 数据库迁移记录

步骤 23 第四阶段 4.3 使用 [评价修订号迁移](V20261228_01__ai_review_revision.sql)。依赖第一阶段动作表，启用评价前在 MySQL 8.0.16+ 执行一次。历史动作按第 0 版保留。执行前后检查、兼容性及恢复边界见[商品评价验证说明](../../docs/verification/23-product-review.md)。

步骤 23 第一阶段使用 [AI 售后动作与审计迁移](V20261223_01__ai_action_request.sql)。依赖已完成会话迁移的 agent_message。MySQL 8.0.16+ 下备份并核对同名表后执行一次，再按需开启 Web 的 `ai.action.enabled`。默认关闭，当前没有注册真实写执行器。可关闭开关回退应用功能，保留审计和未决记录。

本目录在阶段 0 建立，用于保存后续经过验证的结构迁移。没有配置 Flyway / Liquibase 自动执行迁移，脚本需按对应验证记录单独执行。

步骤04新增 V20261103_01__expand_password_hash.sql，扩容现有密码列并调整为区分大小写的排序规则。已在隔离 easymall_test 验证；已有开发库需按[密码迁移记录](../../docs/verification/04-password-migration.md)单独执行，应用不会自动运行该脚本。

步骤11A新增 `V20261107_01__business_task.sql`，创建任务表、事件唯一键、到期/租约索引及状态约束，要求 MySQL 8.0.16+ / InnoDB。本轮仅在隔离 `127.0.0.1:13306/easymall_test` 的 MySQL 8.4.9 验证；未修改开发库。启用真实业务投递前，应先在目标库检查同名表不存在，再执行此单条 CREATE TABLE 并核对索引/约束。DDL 会隐式提交，不能通过业务事务回滚；应用回退时关闭新投递/Worker并保留任务表和数据，不自动删表。已有同名表时停止执行并人工核对，禁止通过清表后重建规避差异。详见[11A验证记录](../../docs/verification/11a-reliable-task.md)。

步骤 21 新增 [FAQ 与提示词版本迁移](V20261214_01__faq_prompt_versions.sql)。请先备份并执行一次 SQL，再启动管理端导入 V0，最后升级 Web、前端和补同步 FAQ。[升级与验收记录](../../docs/verification/21-faq-prompt.md)

若已执行不含提示词表注释的旧版步骤 21 脚本，核对表结构后仅执行[补充中文注释](V20261214_02__faq_prompt_comments.sql)。首次安装只需执行新版 V20261214_01。

## 使用顺序

步骤08新增 `V20261107_02__order_request.sql`，仅新增购买请求幂等表 `order_request`，不修改现有订单、明细、SKU字段。主键为 `(user_id, request_id)`，支付业务号另有唯一约束；要求MySQL 8.0.16+。需要先具备11A的 `business_task` 表，再部署并使用新下单接口；新增 `requestId` 为必填项，前后端应一起升级。本轮只在隔离测试库执行，日常开发库需打开SQL文件整段执行一次，不会随应用启动自动迁移。已有同名表时先核对结构，不通过删表重建处理。SQL全文、部署顺序和测试见[步骤08记录](../../docs/verification/08-checkout-idempotency.md)。

步骤09新增 [V20261114_01__refund_request.sql](V20261114_01__refund_request.sql)，在 MySQL 8.0.16+ 创建 `refund_request`，保存退款状态、原渠道退款号及待查证时间。此次在隔离库验证，开发库应在启动新应用前执行一次。现有退款记录无需回填。 [步骤09验证记录](../../docs/verification/09-refund.md)

步骤10新增 [V20261115_01__payment_close.sql](V20261115_01__payment_close.sql)。启动新版前执行一次，更新 `order_info` 字段注释并新增支付截止、表单签发、关单查证时间和配套索引。付款成功事件复用 11A 的 `business_task`。 [步骤10迁移及沙箱用例](../../docs/verification/10-payment-close.md)

步骤11B新增 [V20261122_01__search_sync_state.sql](V20261122_01__search_sync_state.sql)，按同步目标和业务编号保存搜索索引版本。目标库应先具备 11A 的 `business_task`。已在隔离库执行验证，开发库启动 11B 前需单独执行一次。 [11B 切换与验收](../../docs/verification/11b-reliable-sync.md)

步骤12新增 [V20261124_01__agent_message_execution.sql](V20261124_01__agent_message_execution.sql)，为 AI 消息增加错误码与关联 ID，将用户消息列扩大到 1000 字，并补充失败和超时状态的说明。先在目标库核对 `agent_message` 表结构，再执行一次。新后端依赖这两个新增列，迁移后同时更新用户端。 [步骤12验证记录](../../docs/verification/12-ai-execution.md)

步骤14新增 [V20261125_01__ai_conversation.sql](V20261125_01__ai_conversation.sql)，创建会话表与消息请求唯一键，按用户回填历史会话。停止旧版 web 写入并完成步骤12迁移后，在目标库执行一次。核对脚本末尾的计数后，再决定是否执行注释中的非空约束。 [步骤14迁移与验证](../../docs/verification/14-ai-conversation.md)

步骤15新增 [V20261129_01__ai_execution_recovery_index.sql](V20261129_01__ai_execution_recovery_index.sql)，为已超期的活动消息增加扫描索引。先完成步骤14迁移，再执行一次索引 SQL，然后启动新版 Web。 [步骤15验证](../../docs/verification/15-ai-execution-resources.md)

步骤20新增 [V20261210_01__ai_shopping_session_state.sql](V20261210_01__ai_shopping_session_state.sql)，为会话增加可空的导购状态 JSON。先完成步骤14迁移，再执行一次此 SQL，然后启动新版 Web。旧会话在下一次产生推荐结果时初始化状态。

1. 使用只读账号，在明确选中的测试库运行 `../inspection/schema-baseline.sql`，记录实际字段、长度、索引和约束。
2. 对照当前实体、Mapper 和业务规则说明需要修改的原因。源码不能代替实际 DDL；未检查的约束标记为未知。
3. 为一项独立改动编写迁移，建议命名为 `VYYYYMMDD_NN__description.sql`。命名约定不代表已经有自动迁移器。
4. 记录适用的数据库版本、前置结构、兼容窗口、预计锁表影响，以及异常时的恢复办法。
5. 先在独立测试库执行并验证结构、旧数据兼容性和相关业务测试，再决定后续环境的执行方式。
6. 将实际执行命令、时间、脚本版本、结果及限制记录到对应的 `docs/verification/` 工作包，不把“脚本已写”视为“数据库已升级”。

## 每次迁移应附带的信息

| 项目 | 要求 |
|---|---|
| 目的 | 明确对应路线图步骤和业务不变量 |
| 前置条件 | 已核对的数据库版本、表结构及已有约束 |
| 数据影响 | 说明是否需要回填、分批处理或处理历史重复数据 |
| 事务与重试 | 根据 MySQL 的实际 DDL 行为说明，不能假定所有结构变更均可事务回滚 |
| 验证 | 变更前后结构对比、关键读写及异常场景结果 |
| 恢复 | 明确可执行的恢复步骤及数据恢复边界，保留所需备份 |

结构记录只保存必要元信息。提交前去掉环境账号、主机、DEFINER、凭据及真实用户数据；连接密码通过本机私密配置或交互输入提供。

阶段 0 不猜测生产表结构，不自动修改已有开发库，不执行清库或批量文件清理。
