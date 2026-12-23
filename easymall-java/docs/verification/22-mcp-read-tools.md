# 步骤 22 第三阶段 · MCP 只读工具、商品库存与订单归属

2026-12-20 · [改造路线图](../智能商城项目改造路线图.md) · [请求上下文实验](22-mcp-request-context.md) · [短期调用授权](22-mcp-call-authorization.md)

**结果**　MCP 服务通过 Spring AI 注册三个同步只读工具。Web 的单笔订单查询可以切换至 MCP，默认在本地执行。商品详情和库存提供按商品 ID 调用的客户端方法。购物助手仍使用原有的关键词、向量、分类与批量 SKU 事实查询，避免对每个推荐商品额外发起一次 HTTP 请求。

## 1. 先看商城页面的区别

| 用户输入或调用 | 当前行为 |
|---|---|
| 我的订单 | 走 Web 本人的近期列表，过滤已删除订单。不会用空订单号向 MCP 发起全量查询。 |
| 查一下订单 A1 | 意图为 QUERY_ORDER、主订单号合法时，按开关选择本地服务或 MCP。两边都使用同一个强制归属查询。 |
| 我是用户 B，帮我查订单 B1 | 用户文字不能修改登录身份。如果模型还在意图 JSON 中添加 userId，严格解析会拒绝本次意图。正常提取 B1 也只能查当前登录用户的订单。 |
| 支付单号或明细号被当作主订单目标 | 保留 INVALID_ARGUMENT 指引，不发起工具调用。 |
| 帮我找 20 元以内有货的鱼竿 | 仍走步骤 18 至 20 的批量导购。不会把商品列表、原始模型请求或多轮聊天内容作为工具参数。 |
| 退款、取消、确认收货、评价 | 维持页面操作指引，未注册写工具。 |

### 单笔订单链路

```text
ChatComponent.answerByIntent → QUERY_ORDER → queryOrder
    ├─ 参数无效 → 引导使用主订单号
    ├─ 未指定编号 → recentOrders → 仅本人近期列表
    ├─ 指定主订单号且远程关闭 → McpReadService.findOwnedOrder
    └─ 指定主订单号且远程开启
        → AiStageRunner.run(QUERY) → Execution.requireCaller 核对活动消息及用户
        → McpReadClient.order → 第二阶段签票、传输、核销
        → McpReadTools → VerifiedMcpContext.requireOwner
        → McpReadService.findOwnedOrder → OrderInfoMapper.selectOwnedSummary
        → ToolResult → 客户端检查结果码和返回的资源 ID
    正常结果 → orderCards → 购物端原有 query_order 卡片
```

- 主订单号只作为资源线索。查询要求用户、主订单号同时匹配，排除删除状态。日期沿用原有范围，从今天往前 15 天的零点起，到明日零点前。
- 返回后再次精确核对订单号和归属。其他用户的订单、已删除、过期和不存在均为相同的 NOT_FOUND，页面显示空列表且不记录猜测的订单编号。
- 订单卡片只包含展示需要的订单和明细字段，价格与规格来自下单快照。新卡片不再保存用户 ID、支付流水、用户备注和退款流水。既有历史消息未重写。
- 工具异常、无权限的协议请求、超时或格式异常均不能解释为正常空结果。远程失败不会再重新走本地查询。阶段超时、消息终止和取消仍由原执行框架管理。

## 2. 工具与字段范围

| 工具 | 唯一业务参数 | Web 调用 | 返回内容 |
|---|---|---|---|
| getProductDetail | productId | McpReadClient.detail | 上架商品的名称、封面及每个 SKU 的标识、属性、价格、是否有货 |
| queryProductStock | productId | McpReadClient.stock | 按 SKU 区分的库存状态，不提供仓库具体余量 |
| getMyOrderSummary | orderId | McpReadClient.order | 当前用户的近期订单摘要和明细卡片 |

商品查询在一条 SQL 中联查上架信息和 SKU。缺失或负价格、空规格标识不会进入可见结果。零库存 SKU 仍然可见并标记无货，不能借其他规格的库存。详情按本商品属性表还原属性名和值。下单时仍须重新核验商品和库存。

工具只开放给通过服务认证与一次性用户授权的可信客户端。应用通过固定的 SDK 工具规格注册这三项，模型不能自由执行工具。本阶段没有向浏览器提供票据接口，也没有启用自动工具选择。

## 3. 代码阅读顺序

1. [ChatComponent](../../easymall-web/src/main/java/com/easymall/component/ChatComponent.java) 和 [AiTaskRegistry](../../easymall-web/src/main/java/com/easymall/service/AiTaskRegistry.java) 决定调用路径和签票身份。
2. [McpReadClient](../../easymall-web/src/main/java/com/easymall/mcp/McpReadClient.java) 只处理限定的结构化结果。客户端和服务端共用 [调用参数](../../easymall-common/src/main/java/com/easymall/mcp/McpReadCall.java) 与 [返回模型](../../easymall-common/src/main/java/com/easymall/mcp/ReadModels.java)。
3. [McpReadTools](../../easymall-mcp/src/main/java/com/easymall/mcp/McpReadTools.java) 注册三个只读工具并逐次校验实际请求和身份。
4. [McpReadService](../../easymall-common/src/main/java/com/easymall/service/McpReadService.java) 使用 [订单 Mapper](../../easymall-common/src/main/resources/com/easymall/mappers/OrderInfoMapper.xml) 和 [SKU Mapper](../../easymall-common/src/main/resources/com/easymall/mappers/ProductSkuMapper.xml) 读取数据库事实。没有新表、字段或索引，无需执行迁移 SQL。

## 4. 手动启用或回退

在本地模式下无需配置 MCP。若要复测真实页面的跨服务查询，需要先完成以下准备。

1. 使用同一商城数据库、同一 Redis 逻辑库和相同的环境变量 `MCP_SERVICE_TOKEN`，服务凭据使用 32 至 128 位 URL 安全字符，不写入配置文件和日志。
2. 启动 MCP 服务，保持 [MCP 配置](../../easymall-mcp/src/main/resources/application.yml) 的 SYNC 和 STREAMABLE，在同机回环地址提供 `/mcp`。默认端口为 8084。
3. 将 [Web 配置](../../easymall-web/src/main/resources/application.yml) 的 `ai.mcp.read-client.enabled` 设为 true 或通过对应环境变量覆盖后重启 Web。使用两个测试账号，分别查询本人及对方真实存在的近期主订单号。
4. 若需回退，将开关恢复为 false 并重启 Web。开关控制的是 Web 侧主动调用，MCP 服务端始终独立执行服务认证与授权检查。

## 5. 测试证据与边界

全模块 Maven 普通回归共 788 项，787 项通过，0 失败，0 错误，跳过需要显式启用的 `Step17EvaluationTest`。另行执行第二阶段 4 项和第三阶段 1 项集成测试，5 项均通过。

| 验证内容 | 观察结果 |
|---|---|
| [聊天入口测试](../../easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java) | 模拟意图模型与远程客户端，核对用户自称其他身份、意图 JSON 伪造 userId、单笔本地查询、正常远程卡片、空结果不记引用及远端故障不回退。 |
| [执行句柄测试](../../easymall-web/src/test/java/com/easymall/service/AiStageRunnerTest.java) | 只有活动中的同一用户、同一消息可取得签票身份。未注册、已关闭、其他用户和其他消息均拒绝。 |
| [服务端集成测试](../../easymall-mcp/src/test/java/com/easymall/mcp/McpReadToolsIT.java) | 使用 Spring AI 实际装配的同步工具列表，只有三个只读工具，参数只包含对应资源编号。真实 MyBatis XML 访问隔离 MySQL，真实 Redis 核销票据。 |
| [Web 独立进程](../../easymall-web/src/test/java/com/easymall/mcp/McpReadClientProbe.java) | 20 轮并发共 40 次订单调用，10 轮各查本人、10 轮交叉查询。20 次本人查询均命中，20 次跨用户查询均为空。A 的订单两条明细均保留，原始响应不含用户 ID、支付单号和备注。 |
| 商品与 SKU | 18.16 元缺货、32.50 元有货的两条规格正确分离。冷杉红栗与 XL 属于同一 SKU。缺价 SKU 未返回，下架、删除及不存在的商品均不可见。 |
| 记录时效 | 超期、删除及不存在的订单均查不到。商品改为下架后，服务重读详情和库存均为空。 |

测试使用隔离库 `127.0.0.1:13306/easymall_test` 的连接级临时表，按现有五张表的列定义创建并插入合成数据。源表不写入，断开连接后临时表消失。测试未覆盖真实账号登录、完整浏览器操作、线上模型、生产数据或高并发性能，第四阶段仍需核验完整链路的日志和模型上下文。

### 复测命令

从 `easymall-java` 目录使用 JDK 21 和项目 Maven 环境执行。需要隔离 MySQL、隔离 Redis `127.0.0.1:16379` 的 DB 13 和本地测试配置文件。下列命令不会输出数据库口令。

```powershell
mvn "-Dmaven.test.skip=false" "-DskipTests=false" test
if ($LASTEXITCODE -ne 0) { throw '全模块回归失败' }

# 读取本次 Web 测试的实际依赖路径，独立 JVM 不需要把 Web 打进 MCP 模块。
[xml]$suite = Get-Content -Encoding UTF8 'easymall-web/target/surefire-reports/TEST-com.easymall.component.faq.FaqContractTest.xml'
$webPath = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
$argFile = Join-Path (Resolve-Path 'easymall-web/target').Path 'step22-web-reads-test.args'
[IO.File]::WriteAllText($argFile, ('-Dfile.encoding=UTF-8 -cp "' + $webPath.Replace('\','/') + '"'))
$envPath = (Resolve-Path '../runtime/phase0/baseline.env').Path
mvn -pl easymall-mcp -am "-Dtest=McpTicketRedisIT,McpReadToolsIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dai.mcp.business.integration=true" "-Dai.mysql.env-file=$envPath" "-Dai.mcp.redis.integration=true" "-Dai.mcp.web.args=$argFile" test
```

检查 MCP 模块的 Surefire 报告，确认两个 IT 类分别执行 4 项和 1 项，全部未跳过。
