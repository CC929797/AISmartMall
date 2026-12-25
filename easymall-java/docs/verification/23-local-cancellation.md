# 步骤 23 第二阶段 · 本地取消待付款订单

## 使用前提

依赖[第一阶段迁移](../../db/migration/V20261223_01__ai_action_request.sql)，没有新增 DDL。开发环境的 Web 配置如下。个人配置文件未纳入本次 Git 跟踪，其他环境需自行核对配置。

```yaml
ai:
  action:
    enabled: true
    cancel-order-enabled: true
    confirmation-ttl: 5m
```

缺省关闭。只在 Web 中注册本地待付款取消执行器，MCP 仍只读。关闭取消开关会停止新的卡片和选择入口。停用前应先核查未决动作，执行器停用期间不能完成它们的后台查证。

## 业务流程

```mermaid
sequenceDiagram
    participant U as 用户
    participant C as ChatComponent
    participant S as OrderCancellationService
    participant A as AiActionService
    participant L as LocalCancellationExecutor
    participant O as OrderInfoServiceImpl
    U->>C: 要求取消订单
    C->>S: 本人消息和本轮主订单号线索
    alt 有多笔待付款主单
        S-->>U: 展示最多20笔候选
        U->>S: 选择卡片中的一笔
        S->>S: 校验本人已完成消息与原候选
    end
    S->>A: 创建整个支付组的待确认快照
    A-->>U: 返回待确认卡片
    alt 放弃本次提案
        U->>A: cancel
        A-->>U: CANCELLED，未操作订单
    else 点击确认
        U->>A: confirm，仅路径动作编号
        A->>L: 复核当前条件并领取执行权后执行
        L->>O: cancelConfirmed
        O->>O: 支付组加锁，复核快照，绑定本次取消
        O->>O: 走原关单与库存事务
        O-->>L: 订单状态
        L-->>A: SUCCEEDED / FAILED / UNKNOWN
        A-->>U: 最新动作状态
    end
```

- [聊天分流](../../easymall-web/src/main/java/com/easymall/component/ChatComponent.java)只接收当轮用户明确给出的主订单号。模型漏掉明确编号、只给支付单号或明细号、提供不在原文中的编号时不自动代选。取消规则、退款和商品筛选继续走原有入口。问法仍受模型分类和口语规则限制。
- [订单目标](../../easymall-web/src/main/java/com/easymall/service/OrderCancellationService.java)以登录用户和主订单查候选。候选显示主单小计。仅允许选择已展示的一笔，不能直接覆盖金额。最终卡片展示同一支付单下所有主订单及明细，不支持仅关其中一笔。未明确编号时最多展示最近 20 笔，历史缺少固定支付截止时间的订单暂不开放。
- [执行器](../../easymall-common/src/main/java/com/easymall/action/LocalCancellationExecutor.java)与[关单服务](../../easymall-common/src/main/java/com/easymall/service/Impl/OrderInfoServiceImpl.java)复用订单原有的关单和支付查证。领取关单权时在同一事务将支付号写入 business_result_id，状态不一致时不接管其他渠道的取消。订单状态未决时保留库存，等待原支付补偿任务查证。动作查证不主动重提关单。
- 历史消息使用 GET /agent/actions/messages/{messageId} 恢复已选动作。选择使用 POST /agent/actions/messages/{messageId}/select/{orderId}。确认及放弃沿用第一阶段空请求体接口。若重试时需要重新选单，请重新发起一条聊天消息。

## 页面复测

仅使用允许取消的测试订单。最后一步会真实关闭该支付组。

| 顺序 | 用户操作 | 预期 |
|---|---|---|
| 1 | 创建一组含两笔主单的待付款订单，发送“帮我取消订单” | 展示候选，订单与库存不变 |
| 2 | 选择任一笔 | 两笔主单均展示，金额为各明细小计之和，明确提示整组影响 |
| 3 | 点击“暂不取消”，重新打开会话 | 仍显示放弃操作，订单仍待付款 |
| 4 | 新发“帮我取消订单”并附完整主订单号 | 直接展示对应支付组，等待确认 |
| 5 | 点击“确认全部取消”，刷新页面 | 只产生一次关单效果；未决时显示结果确认中 |
| 6 | 另建一笔订单，在确认前支付或等待提案过期 | 拒绝旧提案，不重复释放库存 |

## 测试边界

- 最终 Maven package 共 811 项，810 项通过，Step17EvaluationTest 跳过 1 项。下列 MySQL 集成测试单独执行。按应用时间筛选候选的修订完成后，再次使用最终构建包和新订单验证选单、放弃、重新发起和确认，查库结果与下文一致。
- 隔离 MySQL 使用真实下单、动作、库存、可靠任务和支付补偿代码，支付渠道使用替身。AiActionMySqlIT 10 项、LocalCancellationMySqlIT 6 项、PaymentLifecycleMySqlIT 10 项，共 26 项通过。
- 支付生命周期首轮 3 项失败。当时隔离库有 102 组到期待查记录，每批只取最早 8 组。将测试合成订单的查证时间前移，保留生产批量上限和原断言，重跑通过。另补充截止时间和确认后付款抢先到账的验证。
- 真实浏览器组件测试中模拟接口，核对 390 像素窄屏、明细合计、刷新恢复、空请求体、UNKNOWN 转成功和放弃操作。前端构建成功，已有前端测试 21 项通过。
- 隔离商城使用真实页面、WebSocket、登录、Web 和 MySQL，本地意图替身固定返回 CANCEL_ORDER。测试用未签发支付表单的合成订单，查库确认先放弃后成功，两个主单变为 4，库存 3 恢复到 5，仅一个 ORDER_CANCELLED 任务。首次直接插入的 UTC 夹具与商城 GMT+8 不一致时触发了超时关闭，未计为成功，改用正确时区的新订单复验。
- 未对真实模型分类准确率、支付宝沙箱或远程 MCP 写执行作出验收结论。
