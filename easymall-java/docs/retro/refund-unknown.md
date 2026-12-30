# 渠道可能已退款，为什么页面还在「确认中」

[首页](../../../README.md) · [明细退款设计](../verification/23-refund.md) · [退款并发与补偿用例](../../easymall-common/src/test/java/com/easymall/task/RefundMySqlIT.java)

## 一笔 24.68 元退款的故障窗口

同一条明细购买两件商品，每件 12.34 元。用户确认退这条明细，渠道收到的总额应为 24.68 元。假设渠道已经受理，响应却在网络中丢失。本地能确定的是「还没有可验证的结果」。此时直接标成失败并允许重新发起，可能给同一笔业务生成第二个渠道号。

## 把用户确认和资金结果分开处理

| 记录 | 回答的问题 | 保护方式 |
|---|---|---|
| 动作提案 | 谁确认了什么 | 绑定本人、原会话、消息、明细、金额与有效期。确认时重新读取业务事实并争取执行权 |
| 退款单 | 这次申请对应哪笔渠道请求 | 事务内锁定订单、占用明细、创建退款单并绑定固定请求号 |
| 渠道结果 | 钱是否已退 | 提交本地事务后访问渠道，按原号查证，使用版本条件写回结果 |

同一张卡双击由动作层拦截。如果用户从订单页和聊天页分别操作，还需要业务层检查明细占用。前端禁用按钮无法处理两个客户端并发，动作号也无法天然覆盖不同入口的请求。

## 结果恢复决策

1. **提交本地记录后进程退出。** 到期的 `PROCESSING` 也进入查证任务，避免只扫描 `UNKNOWN` 导致永久卡住。
2. **远程请求超时。** 保留原退款号和金额，向用户展示结果待确认。优先向渠道查询。只有明确返回未找到才允许按原号重发。
3. **渠道成功，本地更新回滚。** 保留可恢复的退款记录。再次查到成功后按版本更新结算，重复处理不能再次增加库存。
4. **远程 MCP 回包丢失。** 动作层查询已绑定的业务结果。没有可验证绑定时保持待核实，不能换本地执行器再发一笔退款。

## 为什么不在一个数据库事务里等待渠道

远程调用耗时不可控，会延长订单锁的持有时间。即使本地事务回滚，已在外部完成的退款也不会跟着撤销。拆开两个本地事务后，需要额外维护中间状态和补偿任务，但每次恢复都可以找到原业务号。长期查不到权威结果的请求仍需人工核对。

## 复验方法

- [AiActionMySqlIT](../../easymall-common/src/test/java/com/easymall/task/AiActionMySqlIT.java) 中的 `concurrentConfirmOnlyExecutesOnce`、`changedAmountIsNotDisplayedOrExecuted` 覆盖并发确认与快照变化。
- [RefundMySqlIT](../../easymall-common/src/test/java/com/easymall/task/RefundMySqlIT.java) 中的 `timeoutRecoversUsingOriginalChannelNumber`、`channelSuccessSurvivesLocalTransactionRollback` 和 `concurrentRequestsForOneItemShareOneRefundAndReturnStockOnce` 覆盖原号查证、落库回滚与并发库存。
- [RefundService](../../easymall-common/src/main/java/com/easymall/refund/RefundService.java) 处理业务退款，[AiActionService](../../easymall-common/src/main/java/com/easymall/action/AiActionService.java) 管理动作状态。以上集成用例使用隔离 MySQL 和渠道替身，尚不能证明真实渠道在所有异常下都符合预期。
