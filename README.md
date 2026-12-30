# AISmartMall · 智能商城

**一套能连续追问、核对商品规格、查询本人订单，并在用户确认后办理售后的 Java 商城。**

[界面预览](#界面预览) · [三分钟演示](easymall-java/docs/demo/README.md) · [系统架构](#系统架构) · [快速开始](#快速开始) · [评测与失败样本](#评测与失败样本) · [技术复盘](#技术复盘) · [前端源码](https://github.com/CC929797/AISmartMall/tree/master)

在商城首页，用户可以按分类浏览，也可以点「AI 智能购物」直接说出需求。助手把候选商品显示为卡片，列出具体规格、价格、库存和查询时间。购买后，用户可以在会话中查订单、编辑评价或申请售后。

## 界面预览

| 商城首页 · 分类、轮播与热门商品 | AI 导购 · 从女装切换到牛肉 |
|:---:|:---:|
| [![EasyMall 首页，含分类导航、搜索框、轮播与热门商品](easymall-java/docs/demo/storefront.png)](easymall-java/docs/demo/storefront.png) | [![同一会话中分别询问女装和牛肉，返回不同品类的商品卡片](easymall-java/docs/demo/shopping-assistant.png)](easymall-java/docs/demo/shopping-assistant.png) |

下方可展开查看用户端与管理端的实际页面。点击图片可放大，订单号、明细号和买家昵称已遮挡。

<details>
<summary><strong>购物车与查单</strong> · 核对选购规格，从近 15 天订单中定位一笔订单</summary>

购物车逐行列出商品属性、数量和价格。图中尚未勾选商品，右侧结算金额为 0 元。

[![购物车中的四件商品、数量选择器及结算明细](easymall-java/docs/demo/cart.png)](easymall-java/docs/demo/cart.png)

用户先问「查看我的订单」，再指定其中一笔订单。助手显示明细、订单状态和实际付款金额。服务端按当前登录身份核验归属，详见[近期订单查询][recent]。

[![购物助手先列出近 15 天的本人订单，再按订单号查询明细](easymall-java/docs/demo/order-lookup.png)](easymall-java/docs/demo/order-lookup.png)

</details>

<details>
<summary><strong>商品评价与政策问答</strong> · 区分编辑、确认和已发表三个阶段</summary>

用户说「帮我给鱼竿写一个五星好评」，页面先让用户选择购买明细、填写使用体验。接着询问「在哪里查看我发表的评价？」，助手展示适用条件、查看路径和来源标记 `[F1]`。

[![编辑商品评价的表单与引用 FAQ 回答的商城政策卡片](easymall-java/docs/demo/review-policy.png)](easymall-java/docs/demo/review-policy.png)

**生成确认卡后仍需点击确认发表。** 下图中，4.8 米鱼竿的评价已发表，2.7 米鱼竿的评价仍在编辑。相同商品的不同购买明细分别显示状态。

[![同一会话中，两条不同规格鱼竿的评价分别处于已发表与编辑状态](easymall-java/docs/demo/review-status.png)](easymall-java/docs/demo/review-status.png)

</details>

<details>
<summary><strong>管理端</strong> · 经营看板、RAG 知识库与 Prompt 版本</summary>

**经营看板** 汇总当日销售、订单、新增用户与退款，下方展示近七日趋势、待发货订单和库存预警。截图中的数值仅用于展示页面布局。

[![管理端经营看板中的趋势图、待发货列表和库存预警](easymall-java/docs/demo/admin-dashboard.png)](easymall-java/docs/demo/admin-dashboard.png)

**RAG 知识库** 中的「查看已发表的商品评价」对应上面的用户提问。运营人员可以为同一条政策维护多种问法，查看启用状态和更新时间。

[![RAG 知识库中的评价查看、修改与追加评价等条目及相似问题](easymall-java/docs/demo/faq-library.png)](easymall-java/docs/demo/faq-library.png)

**提示词管理** 按全局、用户意图、商品搜索、商城政策问答与普通聊天分组。页面中的 `3/3` 指模板渲染与输出契约检查通过。真实回答质量另见[逐题评测](easymall-java/docs/verification/25-evaluation.md)。

[![提示词管理的生效版本、修改原因、草稿入口与模板检查记录](easymall-java/docs/demo/prompt-management.png)](easymall-java/docs/demo/prompt-management.png)

</details>

另有两张使用合成数据的交互示例，展示[两款 SKU 的规格比较](easymall-java/docs/demo/README.md#商品比较)和[明细退款确认](easymall-java/docs/demo/README.md#明细退款)。退款示例未连接支付渠道。

> **仓库导航**　`main` 维护 Java 后端、评测数据与技术文档。当前用户端、管理端和浏览器测试位于同一仓库的 [`master` 分支](https://github.com/CC929797/AISmartMall/tree/master)。`main/easymall-front` 是旧副本，联调请使用下文的双目录方式。

## 可以做什么

| 场景 | 用户或运营人员能看到什么 | 从哪里读代码 |
|---|---|---|
| 条件导购 | 识别预算、型号、用途和规格，先查候选，再核对上架状态、库存与实价 | [需求提取][extractor] · [召回融合][search] · [SKU 核验][facts] |
| 连续追问与比较 | 理解「刚才那款」「换成 16 GB」，保留仍有效的条件。按同一组属性对比两款，目标不唯一时澄清 | [会话状态][shopping] · [比较结果][compare] |
| 政策问答 | 展示来源、适用条件与回答时的 FAQ 版本。依据不足时保留不确定性 | [检索][faq-search] · [回答][faq-answer] |
| 多会话聊天 | 新建、切换、归档、取消生成。普通文本分段显示，商品、订单和动作使用结构化卡片 | [会话服务][conversation] · [执行与终态][execution] |
| 订单与履约 | 购物车、下单、查单、支付通知、关闭、收货、退款、评价。订单查询绑定当前登录人 | [订单接口][orders] · [近期订单][recent] · [支付通知][notify] |
| 确认后办理 | 支持取消订单、按明细退款、确认收货、商品文字首评。各能力独立配置，先展示操作对象与后果 | [动作配置][switches] · [确认接口][actions] · [执行协调][action-service] |
| 商家管理 | 维护商品和 FAQ，处理订单，查看经营数据，管理 Prompt 版本、冒烟验证与发布 | [管理端接口][admin] · [Prompt 版本][prompts] |
| 异步任务与排查 | 处理到期订单、同步索引、重试失败任务。按 traceId 串联模型、检索、工具与消息终态 | [任务 Worker][worker] · [追踪记录][trace] · [排查手册][observe] |

## 系统架构

```mermaid
flowchart TB
  U["用户端 Vue 3"] -->|"HTTP 登录态"| W["Web 6050 · 鉴权与资源归属"]
  W -->|"一次性票据"| WS["Netty 6051 · 消息推送"]
  WS -->|"进度 / 分片 / 终态"| U
  A["管理端 Vue 3"] -->|"管理身份"| ADM["Admin 6061"]
  W --> AI["AI 编排 · 会话、意图、条件"]
  AI --> L["Spring AI · 对话与向量模型"]
  AI --> S["商品与 FAQ 检索"]
  S --> ES[("Elasticsearch · 关键词与向量")]
  S -->|"回查当前 SKU"| B["业务服务 · 商品、订单、退款"]
  AI -->|"只读查询"| B
  AI -->|"准备提案"| P["待确认动作 · 快照与有效期"]
  W -->|"用户点击确认"| C["复核本人、快照与执行权"]
  P --> C
  C -->|"本地执行器"| B
  C -->|"可选远程执行器"| M["MCP 8084 · 服务认证与单次票据"]
  AI -->|"可选只读工具"| M
  M --> B
  W --> R[("Redis · 会话与票据")]
  M --> R
  ADM --> B
  B --> D[("MySQL · 业务数据与审计")]
  B -->|"同事务写入"| T[("MySQL · business_task")]
  T --> K["Worker · 领取、租约、重试"]
  K -->|"回源处理"| B
  K -->|"发布索引版本"| ES
```

图中箭头表示调用或数据流。业务服务分布在现有 Maven 模块中，图中的检索、确认和任务组件无须各自部署为微服务。MCP 是可选的跨进程路径。

| 模块 | 主要职责 | 本地入口 |
|---|---|---|
| [easymall-web](easymall-java/easymall-web/) | 用户 API、会话编排、检索、WebSocket | HTTP `6050/api`，WS `6051/ws/` |
| [easymall-admin](easymall-java/easymall-admin/) | 商品、订单、运营、知识与模板维护 | HTTP `6061/api` |
| [easymall-common](easymall-java/easymall-common/) | 共享模型、Mapper、交易与任务基础能力 | 由各模块引用，另有 [Worker 入口][worker-app] |
| [easymall-mcp](easymall-java/easymall-mcp/) | 受限只读工具和已确认动作的执行 | 可选 `8084/mcp` |
| [用户端](https://github.com/CC929797/AISmartMall/tree/master/easymall-front-web) / [管理端](https://github.com/CC929797/AISmartMall/tree/master/easymall-front-admin) | Vue 3、Pinia、Element Plus、Vite | `6001` / `6002` |

### 导购怎样避免推荐错误的规格

以[合成商品目录](easymall-java/evals/fixtures/catalog-v1.json)为例。用户先问「5000 元以内，想买一台写代码的笔记本」，再问「还是这款，换成 32 GB 呢？」。星桥 Dev14 的 16 GB 版本售价 4699 元，32 GB 版本售价 5599 元。预算不变时，两项条件无法同时满足。推荐卡不能把低配的价格和高配的内存拼在一起。

1. **解析需求。** 将预算、规格等硬条件与用途、偏好分开。多轮只覆盖本轮明确修改的字段，历史选择保留商品和规格引用。
2. **找候选。** 普通导购使用关键词与向量两路召回。商品级候选展开到可选 SKU 后，按 `productId + skuHash` 合并。RRF 对每一路累加 `1 / (60 + 排名)`，避免直接比较两种引擎的原始分数。
3. **回查事实。** 校验索引版本、当前上架状态、规格、价格及库存。通过条件的 SKU 才能进入推荐卡。比较时缺失的字段明确显示「未提供」。
4. **处理空结果。** 区分没有合格商品、检索服务异常和用户指代不清。检索失败不能作为商品不存在的证据。

实现细节见[混合召回与排序](easymall-java/docs/verification/19-hybrid-retrieval.md)和[向量文档生命周期](easymall-java/docs/verification/13-vector-document-lifecycle.md)。两路融合的实际收益见下文配对评测。

### 消息断线后怎样恢复

一次提问用 `clientRequestId` 标识，一条已受理消息用 `messageId` 标识。HTTP 返回受理结果，WebSocket 负责推送，两者可能乱序。客户端按消息合并事件，断线后读取持久化快照。服务端使用条件更新提交终态，旧回调不能释放新消息占用的会话。

| 时刻 | 调用方式，路径已含 `/api` | 关键约束 |
|---|---|---|
| 建立会话 | `POST /api/agent/conversations` | 用户身份来自服务端登录态 |
| 获取推送票据 | `POST /api/agent/ws-ticket` | 短期、单次使用，重连重新申请 |
| 发送问题 | `POST /api/agent/sendMessage` | 表单参数 `message`、`conversationId`、`clientRequestId` |
| HTTP 回包丢失 | `GET /api/agent/conversations/{id}/requests/{clientRequestId}` | 按原请求号查受理结果 |
| 断线补查 | `GET /api/agent/messages/{id}` | 核验本人消息，恢复已落库的状态 |
| 查看动作 | `GET /api/agent/actions/{id}` | 读取当前状态，历史消息里的卡片只提供引用 |
| 确认或放弃 | `POST /api/agent/actions/{id}/confirm` 或 `POST /api/agent/actions/{id}/cancel` | 执行前重新校验 |

完整参数见 [AgentController][agent] 和 [AgentActionController][actions]。前端处理见 [消息状态合并](https://github.com/CC929797/AISmartMall/blob/master/easymall-front-web/src/views/agent/chatMessageState.js)。

### 下单遇到网络重试，支付遇到超时关单

假设购物车提交后浏览器没有收到响应。用户再次点击时，商城要区分一次重试和一笔新订单。支付通知也可能恰好在关单时到达，这时库存能否归还取决于支付结果。

| 风险 | 处理方式 | 可复查的用例 |
|---|---|---|
| 重试导致二次扣库存 | 按当前用户和 `requestId` 保存请求摘要与固定支付号，响应丢失后用 `/api/order/getOrderRequest` 查询原结果 | [下单与库存并发](easymall-java/easymall-common/src/test/java/com/easymall/task/OrderCheckoutMySqlIT.java) |
| 支付成功与超时取消同时发生 | 锁定支付组，先进入待确认状态，在事务外查渠道。结果不明确时保留库存，确认可关单后才归还 | [支付与关闭竞态](easymall-java/easymall-common/src/test/java/com/easymall/task/PaymentLifecycleMySqlIT.java) |
| 已付款，但进程在通知履约前退出 | 付款状态与 `ORDER_PAID` 任务同事务提交。Worker 按租约领取任务，失败可重试，业务处理需幂等 | [任务领取与恢复](easymall-java/easymall-common/src/test/java/com/easymall/task/BusinessTaskMySqlIT.java) |

实现见 [OrderInfoServiceImpl](easymall-java/easymall-common/src/main/java/com/easymall/service/Impl/OrderInfoServiceImpl.java) 和[支付关单记录](easymall-java/docs/verification/10-payment-close.md)。沙箱特有的查无交易处理条件不能套用到真实支付。

### 一次退款怎样避免重复执行

```mermaid
sequenceDiagram
    participant U as 用户
    participant W as Web 与动作服务
    participant O as 订单与退款服务
    participant P as 支付渠道
    U->>W: 请求退一条商品明细
    W->>O: 按登录身份查询可退明细
    O-->>W: 明细、件数与实付快照
    W-->>U: 展示待确认卡片
    U->>W: 确认 actionId
    W->>W: 校验归属、有效期、快照并领取执行权
    W->>O: 本地或经 MCP 执行已确认动作
    O->>O: 事务内锁单、绑定退款号与金额
    O->>P: 事务提交后按固定退款号申请
    alt 结果明确
        P-->>O: 成功或明确拒绝
        O-->>W: 持久化结果
    else 超时或本地落库失败
        O-->>W: UNKNOWN 结果待确认
        O->>P: 补偿任务按原退款号查询
    end
    U->>W: 刷新或重新打开
    W-->>U: 读取同一动作的最新结果
```

- **身份边界**　服务端从登录态获取用户身份。MCP 先校验服务凭据，再核销绑定用户、工具与目标的单次票据。详见[工具授权](easymall-java/docs/verification/22-mcp-call-authorization.md)。
- **确认边界**　文字请求只形成候选或提案。金额、商品或状态发生变化时，原确认不能直接生效。远程写请求已发送后，不自动切换到本地再执行一次。
- **资金边界**　退款范围是单条明细的全部件数。渠道超时保留原退款号。只有渠道明确返回未找到时，补偿流程才允许按原号和原金额重发。详见[退款实现][refund]与[并发和恢复测试][refund-test]。

## 快速开始

**第一次看项目，建议先跑常规回归或浏览器演示。** 这两条路径都不需要模型 Key、支付证书或运行中的数据库。首次下载依赖需要联网。以下命令以 Windows 和 PowerShell 7 为例。

| 用途 | 准备环境 | 入口 |
|---|---|---|
| 后端常规回归 | JDK 21、Maven 3.9、Python 3.13，设置 `JAVA_HOME` 和 PATH | [verify.py](easymall-java/scripts/verify.py) |
| 前端与浏览器测试 | Node.js 22.15.0、npm 10、已安装 Chrome | [前端运行说明](https://github.com/CC929797/AISmartMall/blob/master/README.md) |
| 隔离集成、固定评测 | Docker Compose、MySQL 客户端、PowerShell 7、上述后端工具 | [隔离环境](#隔离环境) |

后端版本见 [pom.xml](easymall-java/pom.xml)。核心依赖包括 Spring Boot 3.5.4、Spring AI 1.1.2、MyBatis、Netty 与 MCP Java SDK 0.17.0。

### 1. 获取两个分支

```powershell
git clone --branch main --single-branch https://github.com/CC929797/AISmartMall.git AISmartMall
git clone --branch master --single-branch https://github.com/CC929797/AISmartMall.git AISmartMall-ui
```

两个目录放在同一级即可。只运行后端测试时可以省略第二条。

### 2. 验证后端

在 `AISmartMall` 根目录执行。

```powershell
python -B -X utf8 easymall-java/scripts/verify.py
```

检查四个模块本轮生成的 Surefire 报告，再运行 Python 测试。输出中应看到 `missing` 和 `emptyModules` 为空、Maven 退出码为 0、Python 返回 `OK`。Windows 文件边界测试需要允许创建目录链接。已有步骤 0 缓存时可追加 `--offline --maven-repo runtime/phase0/maven-repository`，Maven 不在 PATH 时使用 `--maven` 指定路径。

### 3. 在浏览器跑一次导购与售后

在全新检出的 `AISmartMall-ui` 根目录安装锁文件中的依赖。已有依赖的工作区可直接从 `Set-Location tests` 开始。

```powershell
npm ci --prefix easymall-front-web --no-audit --no-fund
npm ci --prefix easymall-front-admin --no-audit --no-fund
npm ci --prefix tests --ignore-scripts --no-audit --no-fund
Set-Location tests
npm test
npm run test:e2e
```

[浏览器用例](https://github.com/CC929797/AISmartMall/blob/master/tests/shopping.e2e.mjs)在内存中构建两个应用，驱动无头 Chrome，模拟业务 HTTP 响应，并通过本机 WebSocket 测试断线补查和重复确认。运行结束看终端断言结果，浏览器不会停留在操作页面。现场讲解可直接打开[带图演示脚本](easymall-java/docs/demo/README.md)。

若同时检出了两个分支，从 `AISmartMall` 根目录核对前端 API 声明与控制器路径。

```powershell
python -B -X utf8 easymall-java/scripts/check-api.py ../AISmartMall-ui
```

该脚本检查可识别的路径和直接引用。HTTP 方法、参数、权限与返回内容由协议测试和联调验证。

## 隔离环境

需要验证真实 MySQL 事务、Redis 票据、ES 索引和 MCP 跨进程调用时使用本节。下列后端命令均在 `AISmartMall/easymall-java` 中运行。

### 1. 首次准备

[compose.baseline.yml](easymall-java/compose.baseline.yml) 只使用本地镜像。缺少镜像时先准备所需版本，ES 使用与服务端版本配套的 [IK 插件镜像](easymall-java/elasticsearch/Dockerfile)。

```powershell
docker pull mysql:8
docker pull redis:8.2.0
docker build -t local/elasticsearch-analysis-ik:9.2.1 ./elasticsearch
./scripts/prepare-baseline-config.ps1
docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml up -d --wait
docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml ps
```

| 服务 | 隔离地址 | 用途 |
|---|---|---|
| MySQL 8 | `127.0.0.1:13306/easymall_test` | 合成商品、用户、订单、动作和任务 |
| Redis 8.2.0 | `127.0.0.1:16379` | 会话、票据与集成用例 |
| Elasticsearch 9.2.1 + IK | `http://127.0.0.1:19200` | 搜索与向量索引 |
| 本机模型替身 | `http://127.0.0.1:18080` | 固定协议响应，按需单独启动 |

准备脚本生成被 Git 忽略的 `../runtime/phase0/baseline.env` 和 `config/local/{web,admin,mcp}.yml`，保留已有文件。复用旧配置前先核对连接目标与模型地址。初始化依赖 PATH 中的 `mysql.exe`，仅当目标为**全新的零表隔离库**时执行一次。

```powershell
./scripts/initialize-baseline-db.ps1 -PrivateEnvFile ../runtime/phase0/baseline.env
```

初始化只导入 [16 表基线和合成数据](easymall-java/db/baseline/)。项目没有自动执行后续迁移。按[迁移目录](easymall-java/db/migration/)的版本顺序逐项核对已有结构、前置数据和迁移说明，补齐缺失版本，当前至 `V20261228_01__ai_review_revision.sql`。已有库不要重复导入基线或重复执行 DDL。测试会写入合成记录，切勿指向开发或生产库。

### 2. 配置和启动应用

可对照 [Web 样例](easymall-java/config/local/web.example.yml)、[Admin 样例](easymall-java/config/local/admin.example.yml)和 [MCP 样例](easymall-java/config/local/mcp.example.yml)。下方为本机联调的关键配置摘录，完整连接参数由准备脚本生成。

```yaml
spring:
  ai:
    openai:
      base-url: http://127.0.0.1:18080
      chat:
        options:
          model: baseline-chat
      embedding:
        options:
          model: baseline-embedding
ai:
  action:
    enabled: false
  mcp:
    read-client:
      enabled: false
project:
  auto-checkpay: false
```

**隔离启动要显式指定配置。** 仓库中的 [Web 通用配置](easymall-java/easymall-web/src/main/resources/application.yml)启用了 MCP 读客户端和取消订单动作。下面使用 `spring.config.location` 指向生成的本地文件，并在启动参数中关闭远程读取和 AI 写操作。不要把默认开发启动方式当作只读演示。

```powershell
# 先打包。完成后，在各自终端从 easymall-java 目录启动下面三个进程
./scripts/verify-baseline.ps1 -Package

# 终端 A · 本地模型协议替身
node ./scripts/mock-model-server.mjs

# 终端 B · 管理端
java -jar ./easymall-admin/target/easymall-admin-1.0.0.jar --spring.config.location=file:./config/local/admin.yml --spring.profiles.active=baseline

# 终端 C · 用户端 API，使用本地只读路径
java -jar ./easymall-web/target/easymall-web-1.0.0.jar --spring.config.location=file:./config/local/web.yml --spring.profiles.active=baseline --ai.action.enabled=false --ai.mcp.read-client.enabled=false
```

使用 `Invoke-RestMethod http://127.0.0.1:18080/health` 检查模型替身，再核对服务启动日志和监听端口。该替身只用于验证协议，不能按任意自然语言稳定复现完整导购效果。隔离测试的登录数据和前置条件见[基线说明](easymall-java/db/baseline/README.md)。

前端分别在两个新终端从 `AISmartMall-ui` 根目录启动。Vite 将 `/api` 代理到对应后端，用户端直连本地 WebSocket。

```powershell
# 终端 D
$env:VITE_WS = 'ws://127.0.0.1:6051/ws/'
npm --prefix easymall-front-web run dev -- --host 127.0.0.1

# 终端 E
npm --prefix easymall-front-admin run dev -- --host 127.0.0.1
```

打开 `http://127.0.0.1:6001/agent` 或 `http://127.0.0.1:6002/`。若 Vite 换了端口，需同步核对 `ws.allowed-origins`。需要单独验证 MCP 时，优先使用下方集成测试。手动联调见 [MCP 身份与工具配置](easymall-java/docs/verification/22-mcp-read-tools.md)，Web 和 MCP 需共用隔离库、Redis 及私密的 `MCP_SERVICE_TOKEN`，先启动 MCP 再启动 Web。

### 3. 执行隔离测试

已有容器且已停止时用第一条启动。建议与手动联调分开执行，避免多个进程同时消费测试任务。固定评测自行管理本机代理。

```powershell
docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml start --wait
python -B -X utf8 scripts/verify.py --integration
python -B -X utf8 evals/run.py --smoke --mode mock
```

需要单独启动管理端与模型替身的 `BaselineSmokeIT` 参见[脚本手册](easymall-java/scripts/README.md)。只在自己为此次验证启动的环境中，结束后执行以下命令停止容器并保留数据。

```powershell
docker compose -p easymall-baseline --env-file ../runtime/phase0/baseline.env -f compose.baseline.yml stop
```

### 4. 分清测试替身、沙箱与真实服务

| 环境 | 实际覆盖 | 使用限制 |
|---|---|---|
| 常规回归与浏览器 E2E | 逻辑、协议、前端事件和 UI | 不需要供应商凭据，不能据此证明线上连通性 |
| 隔离集成与 Mock 评测 | 真实数据库、缓存、索引、业务代码及固定输入 | 模型、支付等依场景使用替身，不能外推真实回答质量 |
| 支付沙箱 | 独立的外部网关与沙箱凭据 | `sandbox` 仍会访问外部网络，示例占位符不能完成支付 |
| 真实模型与渠道 | 供应商契约与实际计费 | 单独授权、配置预算和私密凭据。常规 CI 不注入这些密钥 |

请勿提交 `application-dev.yml`、`baseline.env`、证书、服务令牌或用户会话。公开问题时优先给出脱敏的请求阶段、错误类型和用例编号。

## 评测与失败样本

**多轮状态改善了部分追问，混合召回在这批真实模型样本上没有显示额外收益。** 这两项结论来自同一套样本的配对比较。旧版 [30 题基线](easymall-java/evals/runs/baseline-v1/report.md)使用不同数据和代码，仅保留为历史参考。

- **固定数据**　[测试集 v2](easymall-java/evals/datasets/shopping-v2-test.jsonl) 包含 108 题，覆盖 68 条商品、14 条政策、4 条澄清、10 条多轮和 12 条订单及禁写场景。`catalog-v1` 包含 10 件合成商品、4 条 FAQ 和 3 笔订单。
- **模型与模板**　历史云测使用 `qwen3.7-plus`、`text-embedding-v4`，向量维度 1024，单机串行。代码基线 `ba2fb78`，Prompt 模板摘要前缀 `06977570`。[数据冻结清单](easymall-java/evals/datasets/phase25-v2.json)和[完整摘要](easymall-java/docs/verification/25-results.json)可用于核对版本。
- **评分方法**　检索检查目标是否进入前五个可见候选，完整对话还检查意图、事实、前序轮次及执行状态。确认和退款另有 25 条隔离测试，不计入 108 题。

| 历史实测 | 第一轮 [逐题结果](easymall-java/docs/verification/25-0f8a1a7.csv) | 第二轮 [逐题结果](easymall-java/docs/verification/25-64c3d32.csv) |
|---|---:|---:|
| 完整对话通过 | 88/108 | 92/108 |
| 商品 Recall@5 · 仅向量 / 混合 | 97.5% / 97.5% | 97.5% / 97.5% |
| SKU Recall@5 · 仅向量 / 混合 | 83.33% / 83.33% | 83.33% / 83.33% |
| 多轮任务成功 · 文本历史 → 结构化状态 | 2/10 → 6/10 | 2/10 → 6/10 |
| 有解却返回空结果 · 文本历史 → 结构化状态 | 2/9 → 3/9 | 2/9 → 3/9 |
| FAQ 独立命中与对话引用正确 | 命中 12/12，引用 10/12 | 命中 12/12，引用 10/12 |

商品召回统计 40 题，SKU 召回只有 6 题。结构化状态组能完成更多多轮任务，同时也多出现了 1 次有解却返回空结果的情况，后续需要检查哪些偏好被错误地当作硬条件。

[第三轮](easymall-java/docs/verification/25-de45e10.csv)遭遇供应商欠费拒绝，108 题中完成 42 题、通过 32 题，不参与正常质量对比。修复「这款」指代后，[本地 Mock 回归](easymall-java/docs/verification/25-99aa800.csv)通过 95/108，尚未用同一云模型复验。Mock 意图使用样本标注，不能通过这组数字估算云端准确率。

| 失败样本 | 观察到的行为 | 工程判断 |
|---|---|---|
| `T090` 先指定 Air13，再问「就这款，16GB 内存的」 | 返回了其他型号 | 单独识别短追问中的指代与规格，已补本地回归 |
| `T066` 找 32 GB 的 Render16 | 两路都有召回，规格核验后为空 | 旧规格解析不适配带独显的三段描述。优先完善字段映射 |
| `T077` 付款后发货与预售差异 | 检索能命中政策，对话却进入商品比较 | 补路由反例，单独检查「款」和「区别」的语境 |

[完整实验与误差分析](easymall-java/docs/verification/25-evaluation.md) · [运行与复算说明](easymall-java/evals/README.md) · [评分代码](easymall-java/evals/score25.py)

## 工程验证

以下是 2026-12-29 的本机验收记录。各行验证的对象不同，回归通过率与模型回答质量分开看。

| 检查项 | 结果 | 说明 |
|---|---:|---|
| Java 常规 | 926 通过，1 跳过 | 评测入口需要独立环境，另行执行 |
| Python | 6/6 | 评测脚本与统计校验 |
| 隔离集成 | 129/129 | 真实 MySQL、Redis、ES，包含 MCP 跨进程测试 |
| 前端 Node | 145/145 | 消息、登录、结算、售后、组件注册 |
| Chrome | 2/2 | 用户端操作链路与管理端两张周报图 |
| 固定 Mock 冒烟 | 检索 7/7，对话 12/12 | 本地流程回归 |

按需注册 Element Plus、精简 ECharts 模块并延迟加载 Markdown 后，用户端入口静态 JS 从 1,163,622 降至 630,824 字节，管理端从 1,162,673 降至 836,718 字节。减少比例分别为 **45.8%** 和 **28.0%**。这些数字只统计入口及其静态 JS 依赖，未测量网络耗时，Markdown 文件在渲染时仍需下载。

[本地验收报告](easymall-java/docs/verification/26-automation.md) · [原始统计](easymall-java/docs/verification/26-results.json) · [后端工作流](.github/workflows/backend-checks.yml) · [前端工作流](https://github.com/CC929797/AISmartMall/blob/master/.github/workflows/frontend-checks.yml)

## 技术复盘

| 要解决的问题 | 关键选择 | 深入阅读 |
|---|---|---|
| 商品修改后，旧向量仍可能命中 | 同步版本、租约和查询侧可见性校验，兼容旧索引时保留补同步路径 | [RAG 旧数据](easymall-java/docs/retro/index-version.md) |
| WebSocket 终态先于 HTTP 到达 | 请求号关联、终态保护、断线后查快照 | [消息乱序与重连](easymall-java/docs/retro/message-race.md) |
| 支付渠道完成退款，本地却超时 | 保留原退款号、按原单查证、条件落库 | [退款幂等与 UNKNOWN](easymall-java/docs/retro/refund-unknown.md) |

## 已知限制

- 评测使用合成小样本。多轮对照只有 10 题，独立人工评分和修复后的云端复验尚未完成。没有基于这些数据推算生产流量或用户规模。
- 明细退款覆盖该行全部件数，不支持按件拆分或任意指定金额。商品评价限已实现的文字首评范围。
- 演示截图、浏览器模拟、真实中间件测试和供应商契约分别验证不同环节。最近一轮未执行独立 `BaselineSmokeIT`、真实支付渠道验收及完整跨端资金矩阵。
- 已提供两个分支的 CI 配置。全新机器从零搭建和 GitHub 托管工作流的结果仍需单独验证。

[extractor]: easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/RequirementExtractor.java
[search]: easymall-java/easymall-web/src/main/java/com/easymall/service/ProductSearchService.java
[facts]: easymall-java/easymall-web/src/main/java/com/easymall/service/ProductFactService.java
[shopping]: easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingSessionState.java
[compare]: easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ComparisonResult.java
[faq-search]: easymall-java/easymall-web/src/main/java/com/easymall/component/faq/FaqRetrievalService.java
[faq-answer]: easymall-java/easymall-web/src/main/java/com/easymall/component/faq/FaqAnswerService.java
[conversation]: easymall-java/easymall-web/src/main/java/com/easymall/service/AiConversationService.java
[execution]: easymall-java/easymall-web/src/main/java/com/easymall/service/AiExecutionService.java
[orders]: easymall-java/easymall-web/src/main/java/com/easymall/controller/OrderController.java
[recent]: easymall-java/easymall-web/src/main/java/com/easymall/service/order/RecentOrderService.java
[notify]: easymall-java/easymall-web/src/main/java/com/easymall/controller/notify/AlipayNotifyController.java
[switches]: easymall-java/easymall-web/src/main/java/com/easymall/configuration/AiActionConfiguration.java
[actions]: easymall-java/easymall-web/src/main/java/com/easymall/controller/AgentActionController.java
[action-service]: easymall-java/easymall-common/src/main/java/com/easymall/action/AiActionService.java
[admin]: easymall-java/easymall-admin/src/main/java/com/easymall/controller/
[prompts]: easymall-java/easymall-common/src/main/java/com/easymall/service/PromptVersionService.java
[worker]: easymall-java/easymall-common/src/main/java/com/easymall/task/BusinessTaskWorker.java
[worker-app]: easymall-java/easymall-common/src/main/java/com/easymall/task/BusinessTaskWorkerApplication.java
[trace]: easymall-java/easymall-common/src/main/java/com/easymall/observation/AiTrace.java
[observe]: easymall-java/docs/verification/24-ai-observation.md
[agent]: easymall-java/easymall-web/src/main/java/com/easymall/controller/AgentController.java
[refund]: easymall-java/easymall-common/src/main/java/com/easymall/refund/RefundService.java
[refund-test]: easymall-java/easymall-common/src/test/java/com/easymall/task/RefundMySqlIT.java
