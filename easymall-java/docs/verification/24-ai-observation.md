# 步骤 24 · AI 请求排查与模型回归

## 配置和数据库

不需要迁移。未改动 application-dev.yml。动作执行或查证完成后按消息号与所属用户读取 agent_message.trace_id。查不到旧消息时保留消息号，追踪查询失败不会重发动作。业务请求号、业务结果号和审计记录只用[只读 SQL](24-ai-lookup.sql)在受控数据库会话中查看，脚本同时提供失败任务查询。

新增可选配置 `ai.execution.stream-usage`，默认 false。确认供应商支持 OpenAI 的 stream_options.include_usage 后可设置为 true。无需为非流式用量开启它。没有费用单价或响应未返回用量时不推测成本。未新增公共缓存、管理端点或原文调试入口。

## 从消息号还原链路

在 easymall-java 下执行，路径换成实际 project.folder 下的日志。可按时间顺序传入多个不重复的日志文件。

```powershell
python -X utf8 -B scripts/ai-trace.py 1235 "D:/实际项目目录/logs/easymall-web.log"
```

按 traceId 和 messageId 关联，时钟从消息服务受理开始。accept 标注重复受理，queue 是每次出队等待，stage 包含排队、活动检查和阶段内重试，两个时长不能相加。prompt 记录真实读取的版本，model 每次调用一条，重试分别计费。index 的 raw 为原始文档数，visible 为可见文档数，候选以公开编号@同步版本表示，最多列 64 个不同组合，unknown 表示缺失。retrieval 将关键词和向量分开，hybrid 的 degraded 表示只靠可用通路返回了合格商品。空结果与 RETRIEVAL_FAILED、INVALID_INTENT_RESPONSE、INVALID_PRODUCT_RESPONSE 分开。MCP 返回 isError 时记录 rejected，远端统一失败响应不区分拒绝背后的具体原因。未找到和无权查看订单维持相同的 not_found 响应。

first 只计首次成功提交给转发层的非空白正文或非空卡片，终态补发不重复计数。它不含前端渲染或浏览器确认时间。terminal 以落库成功为准。重启后的 recovered 单独标记，不推算进程重启前的耗时。action 的 execute 和 lookup 分开，UNKNOWN 只能用原请求号查证。

业务日志应仅向运维授权人员开放。日志轮转、丢失或只选取部分日志会导致统计不全。金额是按单价估算的已知部分，不能替代供应商账单。为脚本追加 `--prices prices.json` 可计算每个模型的 subtotal。下面仅演示相同币种每百万 Token 的配置格式，价格为虚构示例。

```json
{"example-chat":{"input":1.2,"output":3.6},"example-embedding":{"input":0.5}}
```

missing 为用量缺失字段数，unpriced 表示有用量但缺少单价。Embedding 不计输出。所有样本都缺失时该方向为 null。混合已知和未知时只累加有数据的部分。

## Micrometer 与执行限制

| 指标 | 解释 |
|---|---|
| ai.accept.duration、ai.request.duration | 受理耗时、不同终态的整体耗时 |
| ai.queue.duration、ai.stage.duration | 排队与阶段耗时 |
| ai.retrieval.duration、ai.retrieval.visible | 各路耗时、可见文档数量 |
| ai.model.duration、ai.tokens、ai.tokens.unavailable | 分用途调用耗时、可观测用量、缺失次数 |
| ai.response.first.token、ai.response.first.card | 首正文与首张有效卡片 |
| ai.decision、ai.action.duration | 意图、重试、拒绝、降级等计数，写操作与查证耗时 |

复用 Actuator 的 MeterRegistry，未向公网开放指标。按 operation=USER_INTENT 查看分类调用开销。消息号、用户号、商品号、模型响应内容均不进入标签。

沿用 AiExecutionProperties 的默认值。每实例 8 个工作线程、16 个队列位置、最多 16 条在途消息、单用户 2 条。总时限 60 秒，意图、检索、查询、生成各 15、15、10、40 秒，连接与读取各 5、30 秒。最多 2048 输出 Token、12000 字符。只读阶段在未输出结果且发生暂时故障时最多补试一次，沿用原截止时间。AiStageRunnerTest 验证满队列、取消、单用户与总容量、阶段时限、重试和业务调用不重试。上述默认值是现有保护上限，未通过线上并发压测证明为最优值。

## 回归流程

见 [evals 说明](../../evals/README.md)。在同一配置下比较通过率、首响应、P95、用量可用范围和失败样本。模拟评测不代表真实模型质量或线上成本。发布前应确认隔离库模板版本与拟发布内容一致。

## 2026-12-29 隔离验证

- JDK 21 和 Maven 3.9.14 离线验证。common 400 条通过，包含 AiActionMySqlIT 的 11 条隔离 MySQL 用例。web 471 条通过，独立评测入口默认跳过 1 条。最终本地日志为 `runtime/step24-final.log`。
- 单独执行 `python -B evals/run.py --smoke --mode mock`，本机运行号 `071ae6c`。独立检索 7/7、完整对话 12/12。模拟总耗时 P95 为 662 ms，首卡片 P95 为 630 ms（9 条）。无首正文样本，另以单测验证空白分片和重复分片不误计。模拟接口没有真实 Token 用量，模型调用记录为 null。用模拟累计用量 41/9 验证不同线程消费、多次重复帧只计一次。
- 消息 1259 的模型、向量、候选版本和首卡片可以从 `evals/runs/20261229-121951-mock-hybrid-071ae6c/maven.log` 查询。消息 1280 在测试库保留了 PENDING_CONFIRMATION、EXECUTING、UNKNOWN、SUCCEEDED 的审计记录。三条 SQL 均已在 easymall_test 执行核验。编号只适用于本次本机夹具。
- 测试使用模拟执行器和本地模型替身，没有执行真实交易或调用付费模型。三台测试容器已恢复为停止状态。没有变更开发库或开发配置。
