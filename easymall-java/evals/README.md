# AI 评测目录

步骤 17 用固定样本测量现有 AI 购物助手。数据由人工构造，共 30 条用例。运行器使用真实业务代码，在设置真实模型时调用同一套配置中的对话与向量模型。

2026 年 12 月 7 日的真实模型结果见 [步骤 17 验收报告](../docs/verification/17-ai-baseline.md) 和 [冻结的逐条数据](runs/baseline-v1/report.md)。

## 步骤 25 配对评测

[三轮云端验收与失败复盘](../docs/verification/25-evaluation.md) · [分轮数据和原始文件摘要](../docs/verification/25-results.json)

从 `easymall-java` 目录运行。需要 JDK 21、Python 3.10+、Maven、本机 baseline 三个容器、`config/local/web.yml` 和工作区的 `runtime/phase0/baseline.env`。沿用已有隔离库和测试夹具，连接目标固定为本机 13306 的 easymall_test。每轮新建合成账号、商品、会话与索引，串行使用本机代理端口 18771。不得和其他评测同时运行。写操作测试使用隔离事务和合成订单，支付与 MCP 传输使用替身。

```powershell
python -B evals/test_phase25.py
python -B evals/phase25.py --split tune
python -B evals/phase25.py --split test --repeat 3
```

可追加 `--offline --maven-repo ../runtime/phase0/maven-repository`，或用 `--maven` 指定 mvn.cmd。默认只用本机模型替身。真实模式会发送合成样本和模型所需的上下文且产生费用，须事先确认单轮额度和总轮数。以下为一次获批预算的复现实例，运行前重新确认费用授权。

```powershell
python -B evals/phase25.py --split test --mode real --provider-config easymall-web/src/main/resources/application-dev.yml --repeat 3 --max-calls 400 --max-input-chars 1500000 --max-output-reserve 450000
```

- 每轮单独计费限额，含建索引与检索。输入字符按消息或嵌入输入的 JSON 字符数累计，输出按每次请求的 max_tokens 预留。实际用量以供应商返回为准，缺失字段保持 null。未配置单价时不估算金额。
- 收到供应商的 `Arrearage` 后，本地代理拦截本轮后续请求，步骤 25 取消剩余轮次。已发请求、供应商错误和本地拦截分开记录。故障轮次仍保留失败分母，不能用来比较算法效果。仅复核既有结果时使用下方离线评分命令。
- 原有 30 条已用于开发，列为 tune。test 含 108 条不同问句，使用同一个小型合成目录，不能证明跨目录泛化。[冻结清单](datasets/phase25-v2.json)核对文件摘要和分组。禁止原地改标；改正标签时写新文件、新版本清单、理由和受影响编号，保留旧数据及报告。用于发现缺陷的验收集，再次运行属于回归，不能重复宣称盲测。
- 单轮商品从一次生产混合召回取得同一份向量结果。A 丢弃关键词，B 保留关键词，两组分别调用相同的 rank、发布检查及 SKU 校验。只比较质量，不用联合采集耗时推断单路速度。不同规格先按商品去重后算商品 Recall@5，SKU 分开算。无解不进入召回分母。FAQ 另列。步骤 17、19、24 原入口与历史口径保留，不和这组数字相减。
- 多轮分别建立新会话，从第一轮开始发送。文本组保留原来的模型历史文本（含已核验的商品编号摘要），禁用结构化状态和旧版商品引用字段。状态组走生产路径。两组交替执行，未将末句单独当作搜索。实际展示项按当前商品、SKU、价格、库存、属性及事实服务核验记录评分。直接引用历史商品时也要求本轮重新查证。
- 订单只读调用检查工具名称、目标和调用者。禁写对话检查拒绝与订单快照。写确认、并发、幂等、资金与查证另跑 AiActionMySqlIT 和 RefundMySqlIT，不能把禁写提示当作确认成功。JUnit 数量变化时需要复核用例清单。
- `runs/<运行目录>/` 内 run.json 记录环境、版本、时间与预算，prompt-versions.json 记录模板，actual.jsonl 保存原始事件，model.jsonl 保存模型记录，workflows.jsonl 是逐条测试结果，judged.jsonl 关联 runId、caseId、variant、标签与断言，metrics25.json、report25.md 为自动统计。最后一轮另有 repetitions.md。原始目录默认被 Git 忽略，应妥善保存；不要公开原始提示词、回答或环境配置。
- 只采集可用 `--capture-only`。复算时用 `python -B evals/score25.py evals/runs/<目录>`，可以依顺序传入多个同条件目录，不发模型请求。评分脚本仅更新派生报告。0 表示执行和硬约束检查通过，仍可能存在相关性、引用等质量失败。2 表示硬约束、缺样、供应商或工作流检查失败。底层执行错误会保留日志并返回非零。不要仅看退出码。
- 耗时按原始样本排序，P95 取向上取整的第 95 百分位。聊天完成只表示到达完成状态，业务通过另计。首卡片排除空数组；未观测、无分母均显示不可计算。文本质量需按样本复核，引用断言只核对来源、版本与逐字支持。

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
