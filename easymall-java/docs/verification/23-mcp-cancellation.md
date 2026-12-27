# 步骤 23 第三阶段 · 经 MCP 取消待付款支付组

## 使用范围

沿用[第二阶段的确认卡及订单选择](23-local-cancellation.md)和[第一阶段的动作表与审计表](../../db/migration/V20261223_01__ai_action_request.sql)。本阶段增加 Mapper 查询，无需再迁移数据库。只开放待付款支付组取消和结果查证，退款、收货、评价均未接入。模型不能持有内部票据或自行确认。

## 配置和切换

两端公共 application.yml 默认关闭动作。开发配置 application-dev.yml 在本地生效，未纳入 Git。Web 和 MCP 的开发配置都使用以下选项，Web 另外保留 confirmation-ttl 为 5m。

```yaml
ai:
  action:
    enabled: true
    cancel-order-enabled: true
    executor: ${AI_ACTION_EXECUTOR:local}
```

1. 默认 local 由 Web 执行，MCP 仅公布三个只读工具。只读客户端的 enabled 开关不决定动作执行模式。
2. 在两端配置相同的 MCP_SERVICE_TOKEN、业务数据库、Redis 库和支付环境。Web 的 ai.mcp.read-client.port 指向本机 MCP 端口，默认 8084，ticket-ttl-seconds 默认 30。确认 MCP 使用匹配的支付宝应用私钥和应用证书。不要把这些值写进文档、提示词或测试报告。
3. 测试远程执行时，先给 MCP 进程设置 AI_ACTION_EXECUTOR=mcp 并重启，再对 Web 做同样操作。MCP 应公布五个工具，仅 cancelConfirmedPaymentGroup 具有写入能力。
4. 回切时先把 Web 改回 local 并重启，再关闭 MCP 动作工具。未决动作只按原记录查证。直接关闭动作总开关或取消开关会使查证暂停，停用前先核对未决记录。

## 一次确认的调用过程

```mermaid
sequenceDiagram
    participant U as 用户
    participant W as Web / AiActionService
    participant C as McpActionExecutor / McpActionClient
    participant R as Redis
    participant M as MCP 过滤器与工具
    participant D as 动作表与审计表
    participant O as OrderInfoService
    U->>W: 确认卡片，只提交 actionId
    W->>D: 锁定本人动作，校验期限、摘要与订单事实
    W->>D: 原子领取 EXECUTING，记录 USER 确认并提交
    W->>C: 仅领取成功者进入 execute
    C->>M: 初始化独立会话，确认服务开放工具
    C->>R: 签发单次动作票据
    C->>M: tools/call，正文只含 actionId
    M->>R: 按用途、工具名、请求号和动作号核销
    M->>D: 核验确认时间、审计、归属、支付组、业务号和快照
    M->>O: 锁定支付组，复核明细，绑定动作，执行原关单流程
    M-->>C: 动作号、固定业务号、用途和状态
    C-->>W: 核对响应，返回业务结果
    W->>D: 按版本保存结果并审计
    opt 已发出但结果不明
        W->>C: recoverDue 仅调用 lookup
        C->>M: 新会话与查证票，lookupPaymentGroupCancellation
        M->>O: 只读已绑定支付组的状态
        M-->>W: 经客户端返回原动作结果
    end
```

## 故障判断

| 情况 | 处理 |
| --- | --- |
| 尚未发送写请求，握手失败、工具未开放或无法签票 | 本次确认失败，不转本地执行。重新操作需再次确认 |
| 重复点击、同票重放、已绑定动作再次到达 | 分别返回当前动作、拒绝重放、查证原结果。不会重复归还库存 |
| 已开始发送后超时、回执不匹配、渠道结果不明 | 保存 UNKNOWN。按原动作查证，不自动切换路径或更换业务号 |
| 查证时 MCP 不可用 | 保持未决，等下次查证。已确定的终态不被晚到结果覆盖 |
| 无本动作的业务绑定 | 不能把其他页面的取消认作本动作的成功。长期未决时人工核对动作、审计和订单事实，不手动补发 |
| 支付渠道仍待处理 | 原支付补偿任务推进支付状态。AI 动作扫描只读关单结果 |

## 联调检查

复用[页面用例](23-cancel-page-tests.md)。分别在 local 和 mcp 模式新建测试订单，验证多主单共用支付组、重复点击、跨用户访问、确认前付款、刷新后状态。不要用已执行过的同一个动作尝试另一条路径。

在动作审计中，用户确认对应 local.cancelPaymentGroup 或 cancelConfirmedPaymentGroup。远程恢复成功时，最终系统审计应出现 lookupPaymentGroupCancellation。下方查询仅用于核对自己的测试动作。

```sql
SELECT version, actor_type, tool_name, from_status, to_status, result, created_at
FROM ai_action_audit
WHERE action_id = '替换为测试动作编号'
ORDER BY version;
```

## 自动化验证范围

- LocalCancellationMySqlIT 和 AiActionMySqlIT 使用隔离 MySQL。真实订单服务验证库存、支付组锁、业务绑定和任务记录，支付渠道使用测试替身。远程契约直接连接服务端处理器。
- McpActionToolsIT 存取隔离 MySQL 的连接级临时表。独立 Web JVM 调用真实 HTTP 服务、Redis 和 Spring AI 工具。测试替换订单查询和关单服务，使用真实 Mapper 绑定动作。取得首个有效回执后主动模拟丢失，关闭再创建 MCP 服务上下文，验证新会话只查证。
- McpTicketRedisIT、McpReadToolsIT 和 McpAuthorizationTest 覆盖一次性票据、读写隔离、服务只读配置和越权拒绝。AgentActionControllerTest 覆盖 Web 装配开关及接口边界。
- 这些检查未覆盖真实支付宝渠道、开发进程重启和浏览器点击。

## 本次回归记录

| 验证项 | 通过 | 失败 | 跳过 |
| --- | ---: | ---: | ---: |
| Maven 默认测试，四个业务模块 | 815 | 0 | 1 |
| AiActionMySqlIT | 10 | 0 | 0 |
| LocalCancellationMySqlIT | 15 | 0 | 0 |
| McpActionToolsIT | 1 | 0 | 0 |
| McpReadToolsIT | 1 | 0 | 0 |
| McpTicketRedisIT | 5 | 0 | 0 |

默认测试中 Step17EvaluationTest 需要显式启用独立评估环境，本轮未运行。首次跨进程测试因 MySQL 不接受同名源表和目标表而中断。改成先创建不同名称的临时表再重命名后，单独重跑和整组重跑均通过。上表统计最后一轮，未重复计数。

隔离集成测试使用本机 13306 的 easymall_test 和 16379 的 Redis DB 13。运行前需准备第一阶段的表和消息表，并先编译 Web 测试类。ai.mcp.web.args 指向包含 Web 测试类路径的 Java 参数文件。以下为仓库根目录下的 Maven 参数示例，环境文件仅用于隔离测试。

```powershell
$envFile = (Resolve-Path ../runtime/phase0/baseline.env).Path
$webArgs = (Resolve-Path ../runtime/step23-p3-web.args).Path
mvn -pl easymall-mcp,easymall-web -am test `
    "-Dtest=LocalCancellationMySqlIT,AiActionMySqlIT,McpActionToolsIT,McpTicketRedisIT,McpReadToolsIT" `
    "-Dsurefire.failIfNoSpecifiedTests=false" "-Dorder.mysql.integration=true" `
    "-Dtask.mysql.integration=true" "-Dtask.mysql.env-file=$envFile" "-Dai.mysql.env-file=$envFile" `
    "-Dai.mcp.web.args=$webArgs" "-Dai.mcp.business.integration=true" "-Dai.mcp.redis.integration=true"
```
