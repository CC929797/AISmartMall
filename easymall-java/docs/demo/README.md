# 三分钟演示 · 从选规格到退款恢复

[返回项目首页](../../../README.md) · [逐题评测](../verification/25-evaluation.md) · [浏览器自动化](https://github.com/CC929797/AISmartMall/blob/master/tests/shopping.e2e.mjs)

本页可直接在 GitHub 上演示。[项目首页的九张截图](../../../README.md#界面预览)来自实际商城页面，订单号、明细号和买家昵称已遮挡。下方的商品比较与退款确认两张图来自 Chrome 中运行的用户端生产构建，使用合成 HTTP 数据和本机 WebSocket，未连接真实支付。

## 页面速查

| 演示主题 | 点击查看大图 | 讲解重点 |
|---|---|---|
| 选购 | [首页](storefront.png) · [助手推荐](shopping-assistant.png) · [购物车](cart.png) | 同一会话可以切换商品品类。卡片显示规格、库存和查询时间 |
| 查单与评价 | [本人订单](order-lookup.png) · [编辑评价与政策问答](review-policy.png) · [发表结果](review-status.png) | 评价绑定购买明细。生成确认卡和评价发表是两个步骤 |
| 管理与运营 | [经营看板](admin-dashboard.png) · [RAG 知识库](faq-library.png) · [提示词版本](prompt-management.png) | 将用户端的评价问答与后台知识条目对照，区分模板检查和回答质量 |

## 现场准备

提前打开本页、[第一轮逐题记录](../verification/25-0f8a1a7.csv)和[后续本地回归](../verification/25-99aa800.csv)。全程可以只用已有材料，无需开通模型、现场导入商品或修改订单。

如要现场展示自动化结果，在已安装依赖的 `master` 分支 `tests` 目录先执行 `npm run test:e2e`。它会自动操作无头 Chrome，结束后在终端给出两条断言结果。不要在开发账户里点击退款来代替这段验证。

## 讲解顺序

| 时间 | 画面与操作 | 要说明的业务判断 |
|---|---|---|
| 0:00–0:15 | 从[商城首页](storefront.png)指向右上角 AI 入口，打开[导购会话](shopping-assistant.png) | 用户用自然语言表达需求。先看一次跨品类切换，再用固定样本演示同款追问 |
| 0:15–0:45 | 打开[合成目录](../../evals/fixtures/catalog-v1.json)，对照「5000 元以内，给我找一台写代码的笔记本」和「还是这款，换成 32 GB」 | Dev14 的 16 GB 是 4699 元，32 GB 是 5599 元。保留原预算后，没有符合条件的这一款。这里讲预期约束，实际追问证据看 T090 |
| 0:45–1:05 | 在两份 CSV 内搜索 `T090,dialogue`。先问 Air13，再说「就这款，16GB 内存的」 | 早期版本混入其他型号。修复后同款引用在本地回归通过，尚未完成云端复验 |
| 1:05–1:25 | 打开下方对比图，指出重量和查询时间 | 两款都在 5000 元内，一款重量没有记录。页面保留「未提供」，不依据名称猜重量 |
| 1:25–1:50 | 展示[列表与单笔订单](order-lookup.png)，再看第一轮 CSV 的 `T099,dialogue` 和 `T103,dialogue`，对照[原题](../../evals/datasets/shopping-v2-test.jsonl) | 截图展示本人查单。另一组隔离评测验证查询他人订单时返回空结果，订单不变 |
| 1:50–2:15 | 放大退款卡，依次指出明细号、件数、金额、剩余时间与放弃按钮 | 发消息只准备提案。只有本人在有效期内确认，且当前订单仍符合快照时，才能领取执行权 |
| 2:15–2:45 | 展示浏览器断言和[退款恢复测试](../../easymall-common/src/test/java/com/easymall/task/RefundMySqlIT.java) | 双击只发一个确认请求。渠道结果待核实期间，刷新读取原动作，重新打开页面也不能再提交一次 |
| 2:45–3:00 | 回到[配对结果](../verification/25-evaluation.md) | 10 条多轮题从 2 条成功到 6 条。两路召回的真实商品 Recall@5 持平，下一步优先处理误过滤与歧义 |

## 商品比较

![Chrome 中的实际商品比较组件，展示两款 16 GB 笔记本](comparison.png)

这张图专门展示比较组件如何处理缺值。截图的查询时间与浏览器会话时间是不同字段。它没有验证实时检索或上游模型回答。

## 明细退款

![Chrome 中的实际确认卡，合成订单 DEMO-2086，退款 399 元](refund.png)

图中使用合成的一件耳机，金额为 399 元。自动化用例另用两件合计 24.68 元的样本，便于检查明细总额。两者均为模拟交易。

**可以直接展示的代码证据**

- [浏览器测试](https://github.com/CC929797/AISmartMall/blob/master/tests/shopping.e2e.mjs)检查连接次数、断线后补查次数、双击后只出现一次确认请求、刷新后旧按钮消失。
- [动作集成测试](../../easymall-common/src/test/java/com/easymall/task/AiActionMySqlIT.java)验证两个并发确认只有一个执行者，确认与撤销只能有一个赢家，已过期或金额变化的提案无法执行。
- [退款集成测试](../../easymall-common/src/test/java/com/easymall/task/RefundMySqlIT.java)验证渠道超时后复用原号、渠道成功而本地回滚、并发退款和库存只处理一次。

这三组证据分别回答「浏览器发了几次」「服务端允许几次」「资金结果如何恢复」。单独一张成功截图不能回答这三个问题。
