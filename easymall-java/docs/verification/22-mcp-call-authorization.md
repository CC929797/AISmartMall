# 步骤 22 第二阶段 · MCP 单次调用授权

2026-12-20 · [项目路线图](../智能商城项目改造路线图.md) · [第一阶段的传输实验](22-mcp-request-context.md)

**当前边界**　Web 与 MCP 已有跨进程传递和核销用户票据的代码。商城默认关闭远程客户端，正式环境未注册商品、订单或写工具。聊天中的订单查询仍由 Web 本地执行。这里采用内部服务认证与短期不透明票据，适用于封闭的同机部署，不提供第三方 OAuth 授权服务。

## 1. 一次请求经过哪些类

以 A 查询测试订单 A1 为例。A 是服务端确认的商城用户。模型可见的参数只有 `{"orderId":"A1"}`。下面的调用由集成测试触发，聊天页面还没有接入这个入口。

```text
Web 进程
  McpReadClient.call(CurrentUser, McpReadCall)
    ├─ 初始化协议，只有服务认证，不绑定用户
    ├─ McpCallTicketService.issue 生成随机票据、独立请求号，写入 Redis
    └─ contextWrite 将本次票据放入 SDK 请求上下文
         ↓ httpRequestCustomizer 只给 tools/call 增加两个内部请求头
       POST /mcp
         ↓
MCP 进程
  McpServiceAuthenticationFilter 校验服务凭据并移除 Authorization
    → McpToolAuthorizationFilter 解析真实工具名及资源参数
    → McpCallTicketService.consume 用 Redis Lua 核销，并从记录中取得 A
    → 从请求头移除票据和请求号，向请求属性写入 VerifiedMcpContext
    → McpTransportConfiguration 将该属性交给本次 SDK exchange
    → VerifiedMcpContext.requireOwner 核对 SDK 实际解析的参数，返回 A
    → 测试工具独立检查 A 是否能查看 A1
```

| 建议阅读顺序 | 重点 |
|---|---|
| [McpReadCall](../../easymall-common/src/main/java/com/easymall/mcp/McpReadCall.java) | 工具、scope 和唯一允许的资源字段。拒绝额外的 userId、未知写工具或空资源。 |
| [McpCallTicket](../../easymall-common/src/main/java/com/easymall/mcp/McpCallTicket.java) | 32 字节安全随机数、独立请求号、Redis 键摘要及脱敏输出。 |
| [McpCallTicketService](../../easymall-common/src/main/java/com/easymall/mcp/McpCallTicketService.java) | Web 签发与 MCP 核销共享同一套绑定规则。 |
| [McpReadClient](../../easymall-web/src/main/java/com/easymall/mcp/McpReadClient.java) | 共享客户端握手，按每次订阅签发，阻塞 Redis 工作移出事件循环。 |
| [服务认证](../../easymall-mcp/src/main/java/com/easymall/config/McpServiceAuthenticationFilter.java) 和 [工具授权](../../easymall-mcp/src/main/java/com/easymall/mcp/McpToolAuthorizationFilter.java) | 前后两道过滤，拒绝无授权的调用，避免将原始凭据继续传给工具。 |
| [传输配置](../../easymall-mcp/src/main/java/com/easymall/mcp/McpTransportConfiguration.java) 和 [身份上下文](../../easymall-mcp/src/main/java/com/easymall/mcp/VerifiedMcpContext.java) | 保留 Spring AI 的协议路由与专用 ObjectMapper，工具只从已验证的本次请求提取 owner。 |

## 2. 为什么一张票只能用一次

Web 用 `SET NX` 和过期时间一次写入。Redis 键为 `easymall:mcp:call:v1:<票据摘要>`，值按顺序绑定目标服务、权限、工具名、请求号、资源编号及用户。Redis 可见归属信息，应与会话数据一样限制访问。请求头不带用户 ID。服务认证、票据、请求号分别经 `Authorization`、`X-Mcp-Call-Ticket` 和 `X-Mcp-Request-Id` 传递。

核销脚本在 Redis 内检查剩余有效期和全部绑定，再删除匹配的记录并返回用户。绑定不匹配时不消耗正确请求的票据。成功核销后，即使工具执行失败也不会恢复旧票据。重试必须重新签发。两个并发请求无法同时从一条记录取到用户。

| 场景 | 处理 |
|---|---|
| 服务凭据缺失、错误或重复 | HTTP 401，不进入票据核销 |
| 浏览器 Origin、调用缺票、过期、重放、有效凭据与资源不匹配 | HTTP 403 |
| 非法 JSON、重复 JSON 键、不支持的工具、额外 userId 或凭据格式错误 | HTTP 400 |
| 请求正文超过 256 KiB | HTTP 413 |
| 核销时 Redis 故障 | HTTP 503，不执行工具 |
| A 手持为 B 的订单号签发的合法调用票据 | 票据只证明调用者为 A。工具还要查询 A 对该资源的权限。实验用虚拟订单拒绝，实际业务须用带 owner 的查询验证。 |

## 3. 配置与限制

- [Web 配置](../../easymall-web/src/main/resources/application.yml) 中 `ai.mcp.read-client.enabled` 默认 false，端口默认 8084，`ticket-ttl-seconds` 默认 30，允许 1 至 60。当前无须打开开关。只接受本机回环 HTTP 和固定路径，禁止重定向。
- 后续接入时，两个进程须共享隔离好的 Redis 实例和逻辑库，并从环境中读取相同的 `MCP_SERVICE_TOKEN`。凭据不得写入仓库、模型、聊天记录或外部客户端。
- `CurrentUser` 必须由可信后端提供。生产接入仍需确认登录会话有效、账号可用和请求归属。该内部凭据不替代订单归属查询，也不授予写权限。
- 应用内隐藏票据对象、移除请求头并对 Web 和 MCP 的日志消息及异常堆栈做脱敏。禁止打开底层 HTTP 明文抓包或向外部代理转发这些凭据。测试没有覆盖外部日志收集器。
- 未迁移 MySQL 表结构或业务数据。Redis 键按需创建、自动过期，无需建表 SQL。

## 4. 验证结果与复测方式

2026-12-20 全模块普通 Maven 回归共 784 项，783 项通过，失败和错误均为 0，跳过需显式开启的 `Step17EvaluationTest`。其中 MCP 模块 12 项通过，新增 [McpAuthorizationTest](../../easymall-mcp/src/test/java/com/easymall/mcp/McpAuthorizationTest.java) 5 项覆盖 Spring 装配、非法身份与工具、上下文复核、模拟 Redis 故障和日志脱敏。

另跑 [McpTicketRedisIT](../../easymall-mcp/src/test/java/com/easymall/mcp/McpTicketRedisIT.java) 4 项，使用本机隔离 Redis `127.0.0.1:16379` 的 DB 13。跨进程用例由 [Web 测试进程](../../easymall-web/src/test/java/com/easymall/mcp/McpReadClientProbe.java) 调用测试服务端，使用实际 Web 客户端、项目过滤器和同步 SDK 工具。服务令牌只在测试时产生。

| 验证项目 | 实测结果 |
|---|---|
| 绑定检查 | 错请求号、错资源、错权限、错目标和相同权限下换工具均被拒绝。正确票据仅第一次可用。 |
| 过期 | 1 秒有效期的票据在等待 1.2 秒后无法核销，Redis 键已失效。 |
| 并发重放 | 同一票据 32 路竞争，只有 1 路取得用户身份。 |
| 两个独立 JVM | 20 轮 A/B 各一次，共 40 个资源与用户全部对应。额外一次 A 查 B 的测试订单被工具拒绝。无认证、缺票、伪造 userId、重复票据头和已核销票据的 HTTP 请求都被拒绝。 |

以下 PowerShell 命令从 `easymall-java` 目录执行。使用 JDK 21 和 Maven。先完成全模块测试以生成 Web 的真实依赖路径，再执行独立集成测试。只允许使用指定端口的隔离 Redis，无需启动开发库或外部模型。

```powershell
mvn "-Dmaven.test.skip=false" "-DskipTests=false" test
if ($LASTEXITCODE -ne 0) { throw '普通回归未通过' }

# 使用 Web 的实际测试类路径启动子进程。参数文件只写入类路径，不包含任何凭据。
[xml]$suite = Get-Content -Encoding UTF8 'easymall-web/target/surefire-reports/TEST-com.easymall.component.faq.FaqContractTest.xml'
$webPath = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
$argFile = Join-Path (Resolve-Path 'easymall-web/target').Path 'step22-web-test.args'
[IO.File]::WriteAllText($argFile, ('-Dfile.encoding=UTF-8 -cp "' + $webPath.Replace('\','/') + '"'))

mvn -pl easymall-mcp -am "-Dtest=McpTicketRedisIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dai.mcp.redis.integration=true" "-Dai.mcp.web.args=$argFile" test
```

核对 MCP 的 Surefire 报告，应为 4 项通过、0 跳过。该测试验证服务间传输、模拟资源归属和真实 Redis 原子操作，没有使用页面登录、真实订单表、外部大模型或生产写工具。
