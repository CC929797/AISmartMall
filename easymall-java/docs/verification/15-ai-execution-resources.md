# 步骤 15 AI 取消、阶段超时及资源管理

## 行为与配置

- 受理事务先按步骤 14 查重并确认会话可以发送，再校验本实例的用户和全局容量。请求满载时返回繁忙。已受理的重复请求仍返回原消息。事务失败时归还已预留的容量。
- DB 终态胜出后才推送取消，并主动停止本实例的订阅与当前模型的 HTTP 流。排队任务从有界队列移除，正在阻塞的阶段收到中断信号。每个耗时阶段开始前再次核对持久化状态，流式分片用本地标记快速拦截。
- 终态落库沿用消息 ID 与会话占用的条件更新。容量在处理完成、失败、取消或超时后归还。同步驱动仍通过客户端超时和有界线程数限制资源占用。
- 总时限沿用数据库中持久化的截止时间，阶段超时还会记录 `INTENT_TIMEOUT`、`RETRIEVAL_TIMEOUT`、`QUERY_TIMEOUT` 或 `GENERATION_TIMEOUT`。供应商生成和本地流式累计各有长度上限。
- 后台定时分批处理超期活动消息，写入超时终态并释放对应会话。扫描上界与截止时间使用同一 JDBC 时间转换，避免 JVM 与 MySQL 会话时区不同导致漏扫。恢复只收尾超期请求。

| 配置前缀 `ai.execution` | 默认值 |
| --- | --- |
| `workers` / `queue-capacity` | 8 / 16 |
| `max-in-flight` / `max-in-flight-per-user` | 16 / 2 |
| `timeout-seconds` | 60 秒总时限 |
| `intent-timeout-seconds` / `retrieval-timeout-seconds` / `query-timeout-seconds` / `generation-timeout-seconds` | 15 / 15 / 10 / 40 秒 |
| `connect-timeout-seconds` / `read-timeout-seconds` | AI HTTP 连接 5 秒 / 读取 30 秒 |
| `max-output-tokens` / `max-output-chars` | 2048 / 12000 |
| `recovery-interval-ms` / `recovery-batch-size` | 5000 毫秒 / 50 条 |

取消句柄和并发计数按 Web 实例管理。模型替身能证明客户端关闭其 HTTP 流。生产供应商的计算和计费由供应商决定。普通 AI 回答沿用订单页指引，退款状态由退款服务管理。

## 数据库

目标库应用步骤 14 后，执行以下迁移一次，再启动新版 Web。脚本为超期扫描增加联合索引，复用原有截止时间及终态字段。 [步骤 15 SQL](../../db/migration/V20261129_01__ai_execution_recovery_index.sql)

## 2026-11-29 回归验证

- common 389 项、web 178 项通过。用例覆盖取消移除排队任务、阶段超时中断阻塞调用、检索后取消时跳过二次模型调用、流式正文上限、并发容量和迟到回调。
- 隔离 MySQL 验证索引迁移、满载拒绝时不留消息和活动位置，以及模拟重启后的超期扫描和释放。重复扫描不重复发布终态。
- 完整 Web 烟测 1 项通过。Spring Boot 在隔离 MySQL、Redis、Elasticsearch 和本机模型替身上启动。模型保持 HTTP 流打开时，经取消接口写入 `status=0`，模型替身观测到连接在自行结束前关闭。同一会话随后可提交新问题，新消息完成并保存完整回答。
- Maven `verify` 通过。迁移已在隔离库验证，开发库待执行索引 SQL。
