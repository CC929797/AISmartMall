# AI 评测目录

步骤 17 用固定样本测量现有 AI 购物助手。数据由人工构造，共 30 条用例。运行器使用真实业务代码，在设置真实模型时调用同一套配置中的对话与向量模型。

2026 年 12 月 7 日的真实模型结果见 [步骤 17 验收报告](../docs/verification/17-ai-baseline.md) 和 [冻结的逐条数据](runs/baseline-v1/report.md)。

## 步骤 24 模型与 Prompt 冒烟

每次修改 Prompt、模型或模型路由后，在隔离环境运行以下命令。前置条件同下文。模拟模式验证接口、业务断言和回归流程，发布前用目标模型和对应模板复验，检查报告中的模板版本、内容摘要、模型、失败样本及耗时。发布判断由维护者做出，脚本不会修改发布指针。

```powershell
python -B evals/run.py --smoke --mode mock
python -B evals/run.py --smoke --mode real --provider-config easymall-web/src/main/resources/application-dev.yml
```

真实模式会向配置的供应商发送合成样本并产生费用。固定集合 `step24-v1` 使用 hybrid 和双套件。覆盖 P01、P04、P07、P11、P14、P16、F01、F05、C01、O01、O04、O06。12 条完整对话中有 7 条另做独立检索。未测、判定失败、执行出错或缺版本文件都会返回非零退出码。每次生成独立的 run.json、prompt-versions.json、results.json 和 report.md。修改样本集合需升级版本。该集合不替代写确认与 UNKNOWN 查证测试，后者由 AiActionMySqlIT 单独验证。

## 运行

使用 JDK 21、Maven、Python 3 和阶段 0 的隔离 MySQL、Redis、Elasticsearch。隔离库需已应用步骤 11A、13、14、15 的迁移，并准备 `config/local/web.yml`。容器与配置的入口见 [脚本说明](../scripts/README.md#独立联调准备)。从后端项目根目录执行。

```powershell
python -B evals/run.py --mode mock
python -B evals/run.py --mode mock --cases P07 P08 P09 O04 --suites retrieval dialogue
python -B evals/run.py --mode real --provider-config easymall-web/src/main/resources/application-dev.yml
```

已有 Maven 缓存时可加 `--offline --maven-repo ../runtime/phase0/maven-repository`。真实模型运行须显式指定配置。默认单并发，最多 135 次模型请求、50 万输入字符、12.5 万请求输出 Token 额度，单次输出上限 2048 Token，无重试。额度按请求上限累计，实测用量从供应商响应另行读取。运行器只在进程内读取真实模型凭据，只有本机代理访问供应商。

样本逐条输出到 `runs/<时间>-<模式>-<运行号>/`。运行中位于类路径的评测类由显式开关启用，普通测试跳过该评测。用例行为未达到预期时保留原始记录并继续。区分 Maven 执行成功与业务评测通过，查看 `report.md` 和 `results.json` 的逐条判定。

步骤 19 对照使用同一套隔离数据。各路的命中与 SKU 排名、融合排名、事实过滤和最终卡片保存在 `actual.jsonl`。两次评测需要依次运行，它们共用本机模型替身端口。

```powershell
python -B evals/run.py --mode mock --retrieval-mode vector
python -B evals/run.py --mode mock --retrieval-mode hybrid
```

## 材料

| 材料 | 需要记录的内容 |
|---|---|
| 数据集 | 版本、来源、授权与脱敏方式、样本数、适用任务及排除项 |
| 用例 | 稳定 caseId、输入、初始化状态、期望行为及判定依据 |
| 业务 fixture | 商品、SKU、FAQ、测试用户/订单等专用数据版本 |
| 运行配置 | 代码版本、Prompt 版本、模型和 embedding 名称、索引版本、并发及预算 |
| 原始结果 | 各 case 的实际输出、耗时、Token、检索候选、工具事件与确定性断言结果 |
| 报告 | 实际分母、成功/失败/未测数量、失败案例、适用范围及未完成部分 |

`datasets/shopping-v1.jsonl` 是用例和期望，`fixtures/catalog-v1.json` 是商品、SKU、FAQ、订单事实。多轮按顺序执行前置轮次。每轮为两个合成用户创建独立 ID，并使用 `easymall-eval17-<运行号>` 索引。目录补查限定为本轮样本，再执行真实的分类、标题和 SKU 查询。向量文档使用生产 `RagDocumentAssembler` 构造。MySQL 事实和索引记录留在隔离环境供复核。

## 运行边界

- 纯检索直接调用目前的向量召回和 MySQL 可见性过滤，记录原始候选与可见候选。商品阈值为 `0.45`、文档 `topK=30`，FAQ 阈值为 `0.5`、`topK=15`。
- 完整对话通过 `AiExecutionService.sendMessage` 进入业务链路，使用真实隔离库和 Redis，保存意图、候选、模型筛选、终态卡片和阶段事件。两个测试身份在服务端构造，登录界面和浏览器渲染属于前置步骤的验收。
- 测试账号只用于读取合成订单或验证指引及归属，付退款调度器使用测试替身。涉及预算和库存，用隔离 MySQL 实际 SKU 事实核对。同一个 SKU 同时符合约束才算通过。
- 纯检索只对有标注的目标计算召回指标。对无结果的商品题，可见候选仍允许出现相似商品，由完整对话验证最终是否正确返回空结果。
- Mock 的意图由样本标签驱动，其结果用于检查评测流程。真实模型的效果另行报告。未观测到的用量保存为 `null`，分母为零标记为不可计算。
- 目录直查和同款改规格等业务路径可以直接返回商品卡。未调用意图模型且完整回复为有效商品卡时，按实际业务意图计分，`intentSource` 记为 `businessRoute`。已调用意图模型但输出无效时继续按原规则计分。

指标定义和实验记录格式见 `docs/智能商城项目改造路线图.md` 附录 B。每次实验先固定数据与判定规则，再比较唯一主要变更，保留失败样本，禁止虚构提升比例或线上规模。
