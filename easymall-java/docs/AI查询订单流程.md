# AI 查询订单流程

本文对应步骤 22 和随后补充的订单号漏提保护。阅读时先区分两个入口。用户说“我的订单”时，Web 在本地查近期列表。用户指定了主订单号，且 Web 启用了只读客户端时，才发起 MCP 单笔查询。两种结果使用同一套订单卡片。

## 1. 架构与信任边界

```mermaid
flowchart TD
  UI[聊天页面] -->|HTTP 发送消息| AC
  subgraph Web[easymall-web]
    AC[AgentController] --> EX[AiExecutionService]
    EX --> REG[AiTaskRegistry.Execution]
    EX --> CHAT[ChatComponent.answer]
    CHAT --> INT[answerByIntent / analyzeIntent]
    INT --> Q[queryOrder]
    Q -->|目标有误或疑似漏号| ASK[请补充主订单号]
    Q -->|近期列表| L[recentOrders]
    Q -->|指定主订单且启用客户端| C[McpReadClient.order]
    REG -->|requireCaller| C
    C --> T[McpCallTicketService.issue]
    CARD[orderCards] --> END[AiExecutionService.complete]
  end
  T -->|存放短期绑定| R[(Redis)]
  C -->|Streamable HTTP tools/call| F
  subgraph MCP[easymall-mcp]
    F[McpServiceAuthenticationFilter] --> A[McpToolAuthorizationFilter]
    A -->|原子核销| R
    A --> V[VerifiedMcpContext]
    V --> H[McpReadTools.callHandler]
  end
  H --> S[McpReadService.findOwnedOrder]
  Q -->|指定主订单但未启用客户端| S
  S --> DB[(MySQL)]
  L --> DB
  S -.本地返回或经 MCP 回传.-> CARD
  L --> CARD
  END -->|WebSocket 完成事件| UI
```

Redis 保管短期授权记录。真正发起 HTTP 请求的是 Web 中的 SDK 客户端。公共模块中的 McpReadService 在本地和远程分别运行于 Web 和 MCP 进程。

| 信息 | 来源 | 用途 |
|---|---|---|
| currentUser | Web 登录态 | 确定当前用户 |
| conversationId、messageId | 会话和消息记录 | 关联问题、历史和异步任务 |
| clientRequestId | 页面发送前生成 | 同一次消息重发时查重 |
| orderId | 用户原话经意图提取 | 指明要查哪笔主订单，不能证明所有权 |
| MCP_SERVICE_TOKEN | 两端服务配置 | 识别可信服务调用方 |
| 一次性票据、请求号 | Web 后端按次生成 | 绑定用户、工具和资源，不能跨请求借用 |
| MCP 协议会话 | SDK 初始化 | 复用协议连接，不保存商城用户身份 |

## 2. 从用户输入到分流

以用户 A 发送“帮我查询订单 A123 的状态”为例。A123 是示意编号，实际能否查到取决于数据库。

1. [AgentController.sendMessage](../easymall-web/src/main/java/com/easymall/controller/AgentController.java) 接收 `POST /agent/sendMessage`。从登录态取得 CurrentUser，检查正文。HTTP 返回已受理的消息，最终结果异步发送。
2. [AiExecutionService.sendMessage](../easymall-web/src/main/java/com/easymall/service/AiExecutionService.java) 检查用户角色，调用 tasks.prepare 和 conversations.accept。重复发送同一请求返回原消息。新消息提交后执行 execution.register(messageId)，发送 ACCEPTED 并监听阶段变化。
3. [ChatComponent.answer](../easymall-web/src/main/java/com/easymall/component/ChatComponent.java) 先处理上下文和导购分支。普通查单进入 answerNewOrLegacy → answerByIntent → analyzeIntent → decodeIntent。意图结果示意如下。
   
```json
{"intent":"QUERY_ORDER","orderId":"A123"}
```

4. 解析得到 IntentResult，target 为 OrderToolTarget，orderId 为 A123，payOrderId、orderItemId 均为空。模型不能额外附带 userId 决定归属。queryOrder 在 QUERY 阶段按以下顺序分流。

```text
QUERY_ORDER
  ├─ invalidOrderLookup()，例如传入支付单号或明细号
  │    └─ INVALID_ARGUMENT，提示提供主订单号
  ├─ 缺少 orderId，原话又命中 mentionsSingleOrder()
  │    └─ 请求澄清，不调用远程工具或本地列表
  ├─ 缺少 orderId，普通列表请求
  │    └─ recentOrders → OrderInfoService.findListByParam
  └─ 有合法 orderId
       ├─ mcpReadClient 未注入 → 本地 findOwnedOrder
       └─ mcpReadClient 已注入 → requireCaller → McpReadClient.order
```

近期列表设置当前用户、起止日期、按下单时间倒序、加载明细和排除删除状态。返回后再次过滤归属。LATEST_ORDER_DAYS 为 15，日期起点是今天减 15 天。列表没有经过向量库。单笔 MCP 调用失败不会自动换成本地查单。

## 3. 客户端如何找到工具

```mermaid
sequenceDiagram
    participant W as ChatComponent
    participant C as McpReadClient
    participant R as Redis
    participant M as MCP 过滤器和 SDK
    participant T as McpReadTools
    participant D as McpReadService / MySQL
    W->>C: order(登录用户A, A123)
    C->>M: 首次调用时 initialize
    C->>R: issue 保存本次绑定
    C->>M: callTool 工具名、orderId，凭据放请求头
    M->>R: consume 核验绑定并核销
    R-->>M: 可信 owner A
    M->>T: 按工具名分发到注册的 callHandler
    T->>D: findOwnedOrder(A, A123)
    D-->>T: Optional of OrderSummary
    T-->>C: CallToolResult 中的 ToolResult JSON
    C-->>W: Mono 包含 Optional 订单摘要
```

### 3.1 服务启动时注册

[McpReadTools.mallReadTools](../easymall-mcp/src/main/java/com/easymall/mcp/McpReadTools.java) 调用 tool 方法，构建三个 SyncToolSpecification。每份定义包含名称、参数 Schema、说明和 callHandler 回调。

| 枚举 | MCP 工具名 | 参数 |
|---|---|---|
| ORDER_SUMMARY | getMyOrderSummary | orderId |
| PRODUCT_DETAIL | getProductDetail | productId |
| PRODUCT_STOCK | queryProductStock | productId |

**SyncToolSpecification 在注册时创建。** 查询结束后返回的是 CallToolResult。可以把注册过程理解为建立“工具名 → 执行方法”的映射。

### 3.2 Web 发起一次调用

[McpReadClient](../easymall-web/src/main/java/com/easymall/mcp/McpReadClient.java) 的 order → read → call → sendOnce 依次负责选择工具、指定返回类型、管理 SDK 会话、签票并发送。execution.requireCaller 核对消息与任务身份，创建 McpReadCall(ORDER_SUMMARY, "A123")。

```java
mcpAsyncClient.callTool(
    new McpSchema.CallToolRequest(call.operation().tool(), call.arguments())
)
```

这是 SDK 工具调用入口。Reactor 订阅后实际发出请求。下方只展示业务体，省略 JSON-RPC 请求编号等字段。

```json
{"method":"tools/call","params":{"name":"getMyOrderSummary","arguments":{"orderId":"A123"}}}
```

[McpCallTicketService.issue](../easymall-common/src/main/java/com/easymall/mcp/McpCallTicketService.java) 为每次发送独立签票。contextWrite 把票据放进本次订阅的 McpTransportContext。HTTP 定制器只在对应的 tools/call POST 中附加 X-Mcp-Call-Ticket 和 X-Mcp-Request-Id。服务凭据另放 Authorization 头。初始化和其他用户的调用不会继承本次用户凭据。

### 3.3 MCP 校验后执行

1. McpServiceAuthenticationFilter 校验服务凭据。
2. [McpToolAuthorizationFilter.authorize](../easymall-mcp/src/main/java/com/easymall/mcp/McpToolAuthorizationFilter.java) 从实际请求解析工具和资源，调用 consume 原子核销。无有效绑定时拒绝，票据服务不可用时返回服务异常。
3. 通过校验后将 VerifiedMcpContext 放入本次 exchange 的 attributes，并向下游转发原请求体。传输上下文提取器把已验证对象交给 SDK。
4. SDK 按 getMyOrderSummary 找到 callHandler。VerifiedMcpContext.requireOwner 再核对实际请求，返回 A。工具只取 orderId，随后调用 findOwnedOrder。
5. [McpReadService.findOwnedOrder](../easymall-common/src/main/java/com/easymall/service/McpReadService.java) 拒绝空身份、校验编号，通过 OrderInfoMapper.selectOwnedSummary 查询本人、指定编号、未删除、时间在今天减 15 天起至明天零点前的订单。返回后再次核对归属、主订单号和删除状态。

## 4. 结果怎样回到页面

```text
订单记录 → OrderSummary.from
         → ToolResult → JSON 文本 → CallToolResult
         → SDK 返回 Web → McpReadClient.read 检查错误标志、内容数量和返回编号
         → Optional<OrderSummary> → 0 或 1 条记录
         → ChatComponent.orderCards → Answer.card(QUERY_ORDER, 摘要列表, 实际命中编号)
         → AiExecutionService.complete / finish → 消息持久化与完成事件
         → ChatItem.vue 根据 bizType=query_order 渲染 OrderList.vue
```

本地列表和单笔查询从 orderCards 汇合。未命中时不会把用户猜测的订单号作为真实结果保存。查询到的订单摘要直接构造卡片，无需再发给模型重新撰写。断线后可以用 GET /agent/messages/{id} 查本人消息，发送回包丢失也可按会话和 clientRequestId 找回。

## 5. 跟着一笔模拟订单走一遍

假设今天是 12 月 23 日，A 的主订单 A123 在 12 月 20 日下单，含一根 18.16 元的 3.6 米鱼竿。B 也知道 A123 这个编号。下表是便于打断点的模拟值，不代表开发库中的真实记录。

| 断点 | A 查询 A123 | B 查询 A123 |
|---|---|---|
| execution.requireCaller | 登录用户 A | 登录用户 B |
| McpReadCall.arguments | orderId=A123 | orderId=A123 |
| issue | 请求号 R1、票据 T1 | 请求号 R2、票据 T2 |
| consume 后 requireOwner | A | B |
| selectOwnedSummary | owner=A 且 orderId=A123 | owner=B 且 orderId=A123 |
| 回调结果 | 一条摘要，包含鱼竿明细 | NOT_FOUND |
| orderCards | 1 张卡，命中编号列表为 [A123] | 0 张卡，编号列表为空 |

[实际 Mapper 查询](../easymall-common/src/main/resources/com/easymall/mappers/OrderInfoMapper.xml#L69) 用 LEFT JOIN 关联 order_info 和 order_item。即使一笔主订单有多条明细，返回的仍是这笔订单及其明细集合。这个例子的 SQL 日期区间为 12 月 8 日零点（含）至 12 月 24 日零点（不含）。

Web 端 subscribe 的成功回调进入 complete，失败回调进入 fail。拿到 NOT_FOUND 是正常的空查询，和 SDK 抛出异常走失败回调是两条不同路径。如果只看到空卡，先核对归属、日期和删除状态，再检查打印断点处的工具名及返回码，不要打印原始 HTTP 头。

## 6. 复测和断点

| 场景 | 预期及定位 |
|---|---|
| 我的订单 | recentOrders，本地查询，不能据此判断 MCP 是否开启 |
| 查询本人近期主订单 | queryOrder → sendOnce → authorize → callHandler → selectOwnedSummary |
| A 查 B 的订单、编号不存在或超出时间范围 | 均无订单摘要，不透露订单是否属于他人 |
| “我的订单我的订单A1现在是什么状态？”且模型漏号 | mentionsSingleOrder 命中，要求补充编号。此规则只保护漏号，不能保证所有口语都能命中 |
| A、B 共享客户端并发查询 | 分别签票、分别核销，核对订单号和金额，交叉查询应为空 |
| MCP 重启 | lostSession 识别协议会话丢失后重新 initialize、为原用户重新签票，仅补发一次 |
| 403、503、超时或响应编号不符 | 不能当成空订单或普通会话重连，调用异常走 ORDER_LOOKUP_FAILED |
| 用户要求退款或取消 | 步骤 22 只提供操作指引，原只读工具不执行写操作 |

Web 的 application-dev.yml 中 ai.mcp.read-client.enabled 当前为 true。实际运行还要检查激活的 profile、外部覆盖和客户端 Bean 是否注入。两端需要匹配的服务凭据及共享票据存储，排查时不要输出凭据。

进一步阅读 [请求上下文](verification/22-mcp-request-context.md)、[调用授权](verification/22-mcp-call-authorization.md)、[只读工具](verification/22-mcp-read-tools.md)、[验收证据与限制](verification/22-mcp-acceptance.md)。
