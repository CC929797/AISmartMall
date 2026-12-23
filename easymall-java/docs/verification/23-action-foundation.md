# 步骤 23 第一阶段 · 售后动作基础设施

2026-12-23。范围为确认工作流，尚未接入聊天提案、前端卡片、真实订单执行器或 MCP 写工具。步骤 22 的只读能力和操作指引保持原样。

## 部署与入口

1. 核对步骤 14 的 agent_message 具备 conversation_id、user_id 和 message_id。在 MySQL 8.0.16+ 备份并执行一次[动作及审计迁移](../../db/migration/V20261223_01__ai_action_request.sql)。脚本只建两张表。同名表已存在时先检查结构，不要重复建表。
2. Web 默认不注册动作接口与恢复任务。仅在迁移完成后按需配置 ai.action.enabled=true，ai.action.confirmation-ttl 默认为 5m。单独启用开关不会注册业务执行器，也不会产生可供点击的真实卡片。
3. 未来由服务端用本人会话、消息、已核验的目标和快照调用 AiActionService.create。无对外创建接口。每条消息只允许一个最终确认提案，重新选择或重做提案需要新消息。
4. 本人登录后使用 GET /agent/actions/{id}，以及空请求体且无查询参数的 POST /agent/actions/{id}/confirm 或 /cancel。路径相对于 Web 上下文。cancel 只表示放弃提案。

## 阅读顺序

- [状态机](../../easymall-common/src/main/java/com/easymall/action/AiActionStatus.java) 和 [快照](../../easymall-common/src/main/java/com/easymall/action/ActionSnapshot.java)
- [执行器契约](../../easymall-common/src/main/java/com/easymall/action/ActionExecutor.java) 和 [动作服务](../../easymall-common/src/main/java/com/easymall/action/AiActionService.java)
- [Mapper XML](../../easymall-common/src/main/resources/com/easymall/mappers/AiActionMapper.xml) 和 [控制器](../../easymall-web/src/main/java/com/easymall/controller/AgentActionController.java)

确认事务锁定本人记录，检查截止时间、快照和业务条件，以旧版本和旧状态进行条件更新，并在同一事务记录审计。提交后只有本次成功领取者能调用 execute。结果单独提交。执行中或未知的记录在 60 秒后可查证，调度间隔 15 秒，每次最多处理 50 条。lookup 不得创建业务。若执行权已提交但业务尚未受理且无法查到证据，动作会保持 UNKNOWN，须继续核查。后续业务接入必须在业务事务内复核事实，并用原业务请求号幂等。

## 验证记录

- 离线 Maven package 成功。common 389、admin 35、web 366、mcp 12 项通过，合计 802 项通过。Step17EvaluationTest 跳过，未计为通过。
- Web 的 [AgentActionControllerTest](../../easymall-web/src/test/java/com/easymall/controller/AgentActionControllerTest.java) 已计入常规测试。使用 MockMvc 和模拟身份验证路由、缺失身份、拒绝额外参数及开关配置。没有运行浏览器或真实登录会话。
- 另跑 [AiActionMySqlIT](../../easymall-common/src/test/java/com/easymall/task/AiActionMySqlIT.java) 共 10 项通过。使用隔离库 127.0.0.1:13306/easymall_test、真实 Mapper、事务和交付 SQL。验证重复创建与跨用户隔离、过期、业务条件变化、快照金额被改、8 线程确认、取消与确认竞争、响应丢失、执行中断、审计冲突回滚和数据库注释。测试替身模拟业务受理结果及中断，新建服务实例执行查证，未重启真实商城进程。
- 复测时启动项目隔离 MySQL，在 Maven 中选择 easymall-common 的 AiActionMySqlIT，启用测试并传入 task.mysql.integration=true 及 task.mysql.env-file 指向本机 runtime/phase0/baseline.env 的绝对路径。连接仅允许固定隔离库。测试保留合成消息及审计记录。
- 未对日常开发库执行迁移，未调用真实订单、支付、退款或 MCP 写工具。后续需单独验收支付组范围、支付竞争、实际库存及资金结果。
