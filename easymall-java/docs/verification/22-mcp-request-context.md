# 步骤 22 第一阶段 · MCP 请求上下文与并发隔离实验

2026-12-20 · [返回改造路线图](../智能商城项目改造路线图.md) · [最小客户端](../../easymall-mcp/src/test/java/com/easymall/mcp/McpProbeClient.java) · [集成测试](../../easymall-mcp/src/test/java/com/easymall/mcp/McpRequestContextTest.java)

**结论**　当前 Java SDK 的异步客户端与 WebFlux Streamable HTTP 服务端可以在同一个 MCP 会话内为不同工具调用传递独立上下文。20 轮 A/B 并发的 40 次调用全部匹配。可以继续验证后端签发的短期凭据。私有订单查询仍由 Web 本地执行。

## 1. 实验用的版本与边界

[父 POM](../../pom.xml) 维持 Java 21、Spring Boot 3.5.4、Spring AI 1.1.2，在依赖管理中将已使用的五个 MCP SDK 组件统一锁定为 0.17.0。测试类路径已核对 `mcp`、`mcp-core`、`mcp-spring-webflux`、`mcp-json`、`mcp-json-jackson2`。初始化请求声明的 MCP 协议版本为 `2025-06-18`。服务名称旁的版本号仅描述服务自身。

测试在同一个 JVM 中启动真实的客户端和 Reactor Netty 监听端口，走 `127.0.0.1` 随机端口上的 `/mcp`。直接组装 SDK 路由和项目现有的 [McpServiceAuthenticationFilter](../../easymall-mcp/src/main/java/com/easymall/config/McpServiceAuthenticationFilter.java)，不启动完整商城。客户端和探针都放在 `src/test`，没有给生产环境注册工具。

## 2. 一次调用怎样传递上下文

以 A、B 复用同一个客户端为例。测试先为两个虚拟用户各生成一个随机标记，保存在服务端模拟映射表中。请求参数只包含业务探针编号 `probeId`。客户端不会把用户、服务凭据或标记填进工具参数。

```text
McpProbeClient.initializeAndList()
    初始化一次，列出 readProbe 工具
              │
              ├── call(编号甲, 标记甲) ── 独立订阅甲
              └── call(编号乙, 标记乙) ── 独立订阅乙
                       │
                       ▼
contextWrite → McpTransportContext.KEY
                       │
httpRequestCustomizer → 仅在 tools/call 的 POST 请求附加 X-EasyMall-Probe
                       │
                       ▼
真实 HTTP → McpServiceAuthenticationFilter.filter() 校验固定服务凭据
                       │
WebFlux contextExtractor → extract() 用标记查出本次虚拟用户
                       │
readProbe() → 两个请求都进入工具 → 异步切换线程
                       │
exchange.transportContext() → 记录编号和实际用户 → 只返回 ok 或 denied
```

服务凭据在创建客户端时配置，负责整个连接生命周期的服务认证。用户标记跟随每次订阅。调用结束后下一次请求即使复用 MCP 会话，也要重新提供标记。测试中的映射表只负责模拟身份解析，**没有验证真实商城登录、票据过期、目标服务、scope 或订单归属**。

## 3. 如何判断测试是否有效

| 测试方法 | 实际操作和断言 |
|---|---|
| `serviceAuthenticationIsRequiredBeforeProtocolHandling` | 直接对本机 MCP 地址发送无服务凭据、错误服务凭据的 HTTP 请求，均为 401，工具未执行。 |
| `sameSessionDoesNotInheritTheLastSubject` | 检查工具仅声明 `probeId`。同一会话依次用 A、缺少标记、未知标记、B 调用，只有 A 和 B 成功。中间两次收到工具错误，不是 HTTP 401。 |
| `concurrentCallsKeepTheirOwnContextAcrossThreadSwitches` | 同一会话连续做 20 轮双请求，每轮交换左右两侧用户。40 条服务端观察记录全部匹配，标记全部消费。并发后再发一次无标记请求，仍被拒绝。 |

每轮有独立的 `PairGate`。只有两个请求都进入服务端工具，才放行读取身份的逻辑。若同一会话把两次调用串行执行，先到的请求会在 5 秒后超时，此轮失败。服务端观察记录由工具在切换调度线程后读取，断言同时检查探针编号、实际用户、会话数量及返回内容。该实验不代表吞吐量压测结果。

## 4. 本地复测

在 `easymall-java` 目录使用 JDK 21 和 Maven，允许本机回环通信。无需数据库、Redis、外部模型或开发环境令牌。

```powershell
mvn -pl easymall-mcp -am "-Dtest=McpRequestContextTest,McpServletIsolationTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dmaven.test.skip=false" "-DskipTests=false" test
```

组合运行时应看到新增 3 项和原有 4 项。单独核对 `easymall-mcp/target/surefire-reports/TEST-com.easymall.mcp.McpRequestContextTest.xml`，确认 3 项都执行且没有跳过。依赖模块可能没有同名测试，不能只看 Maven 最后一行。

本次全模块 Maven 离线回归共 779 项，778 项通过，0 失败，0 错误。仅需显式开启的 `Step17EvaluationTest` 跳过。MCP 模块 7 项全部通过。

## 5. 下一阶段的前提

保留请求级传递路径，把测试映射表换成由可信后端签发和校验的短期调用凭据，验证用途、目标、过期、重放与请求归属。接入 Web 和 MCP 两个独立进程后要重复并发实验，再验证跨用户访问订单、凭据脱敏与异常处理。不能直接把测试请求头作为生产身份，也不能仅凭这次实验开放私有数据或写操作。
