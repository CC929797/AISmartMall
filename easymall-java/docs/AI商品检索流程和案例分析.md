我重新梳理了你现在项目中的代码，包括步骤18、19、20涉及的导购逻辑。这次我们直接站在**用户发送一条消息之后，后端是如何一步一步执行的**这个角度来理解。

我会按照实际代码的执行顺序，结合具体的对话案例，说明每一步调用了什么方法、为什么调用、封装对象里面有什么数据，以及最终为什么会进入不同的分支。

下面的商品编号、消息编号采用示例值，部分商品数据取自你项目现有的自动化测试。

**步骤20 多轮导购实测更新 · 2026-12-14**

本轮页面复测已通过。下表按会话列出相关章节。案例中的价格、库存和商品数量以测试时的商城数据为准。

| 会话 | 从哪一轮开始观察 | 对应章节 |
|---|---|---|
| `test20` | 预算降到 20 元后查空，取消长度如何恢复两条 SKU | [第十一章 · 目录中的数值规格](#test20) |
| `test21` | 看过上一批第二款后，如何找到最新一批第二款并跨批比较 | [第十三章 · 批次和序号](#test21) |
| `test22` | 取消颜色、尺码后，如何恢复女装分类 | [第五章 · 逐项取消条件](#test22) |

三组案例都从 `ShoppingContinuation.resolve()` 判断本轮动作。查看和比较会核验历史卡片，修改条件才需要重新检索。具体查询顺序见[第十八章的流程图](#rerun-shopping)。

---

# 一、先理解整个项目的导购架构

现在你的 AI 导购可以分为三个阶段。

| 改造步骤 | 主要解决的问题 | 核心类 |
|---|---|---|
| 步骤18 | 用户到底想买什么，有哪些限制条件 | `RequirementExtractor`、`ShoppingRequirement` |
| 步骤19 | 怎么找到符合需求的商品和 SKU | `ProductSearchService`、`ProductFactService` |
| 步骤20 | 用户是否在继续上一轮导购，如何修改之前的需求 | `ShoppingSessionState`、`ShoppingContinuation`、`RequirementPatch` |

此外，还保留了之前基于聊天历史实现的导购接续能力。

| 类 | 作用 |
|---|---|
| `AiHistoryContext` | 读取近期聊天记录 |
| `ShoppingFollowUp` | 根据上一轮聊天记录判断是否需要补充商品目标、沿用同款或者修改预算 |
| `ShoppingContext` | 将本轮需要使用的导购状态、接续动作、聊天历史封装起来 |

这些类最终都由 `ChatComponent` 进行组织和调用。

## 整体执行流程图

```mermaid
flowchart TD
    A["用户发送消息"] --> B["ChatComponent.answer()"]
    B --> C["loadShoppingContext()"]
    C --> D["读取 ShoppingSessionState"]
    D --> E["ShoppingContinuation.resolve()"]
    E --> F{"continuation 是否为空"}

    F -->|"不为空"| G["continueShopping()"]
    F -->|"为空"| H["historyContext.load()"]

    G --> G1["VIEW 查看指定商品"]
    G --> G2["COMPARE 比较商品"]
    G --> G3["EDIT 修改导购条件"]
    G --> G4["CLARIFY 追问用户"]

    G1 --> R1["按批次和序号定位 SKU，readReferences() 复核"]
    G2 --> R1
    R1 --> R2["查看时更新 selected，比较时保留原状态"]
    G3 --> G5["continueSearch() 读取 RequirementPatch"]
    G5 --> G6["apply() 合并结构化条件并同步目录片段"]
    G6 --> G7["rerunShopping()"]

    H --> I["answerNewOrLegacy()"]
    I --> J["ShoppingFollowUp.resolve()"]
    J --> K{"usesHistory 是否为 true"}

    K -->|"是"| L["answerByIntent()"]
    K -->|"否"| M["提取分类和 SKU 条件"]

    M --> N{"存在目录查询条件吗"}
    N -->|"有"| O["browseRequestedCatalog()"]
    N -->|"没有"| L

    O --> P{"目录能否给出确定答案"}
    P -->|"能"| Q["生成商品卡片"]
    P -->|"不能"| L

    L --> R["analyzeIntent()"]
    R --> S{"确定业务类型"}
    S --> T["商品搜索 searchProduct()"]
    S --> U["订单查询或操作指引"]
    S --> V["普通聊天 chat()"]
    S --> W["澄清用户意图"]

    T --> X["提取 ShoppingRequirement"]
    X --> Y["目录查询或 searchByMode()"]
    G7 --> Y1["按剩余条件选目录片段、指定商品、分类、SKU 或模式召回"]
    Y1 --> Z
    Y --> Z["MySQL 商品和 SKU 校验"]
    Z --> Q

    Q --> AA["publishShoppingResult()"]
    R2 --> AA
    G4 --> AA
    U --> AA
    V --> AA
    W --> AA

    AA --> AB["AiConversationService.finish()"]
    AB --> AC["保存消息及需要更新的导购状态"]
```

这个流程图先有一个大致印象，下面我们逐个拆开。

---

# 二、第一步：从 ChatComponent.answer() 开始

代码位置：[ChatComponent.java 第126行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L126)

```java
public Mono<Answer> answer(AgentMessage message,
                           Execution execution,
                           Consumer<String> sendChunk) {

    return stages.blocking(message, execution, Phase.QUERY,
                    () -> loadShoppingContext(message))
            .flatMap(context -> {

                if (context.continuation() != null) {

                    return continueShopping(
                            message,
                            execution,
                            context.state(),
                            context.continuation()
                    ).map(answer -> publishShoppingResult(
                            answer,
                            message.getMessageId(),
                            context.state(),
                            true
                    ));
                }

                return answerNewOrLegacy(
                        message,
                        execution,
                        sendChunk,
                        context.history(),
                        context.state()
                );
            });
}
```

## 1. 三个参数分别是什么

假设用户当前发送了一条消息。

> 帮我找5000元以内、有货、适合写Java的笔记本。

此时传入的 `message` 可以理解为下面这个对象。

```java
AgentMessage {
    messageId = 101,
    conversationId = 1,
    userId = "U001",
    userMessage = "帮我找5000元以内、有货、适合写Java的笔记本",
    assistantMessage = null,
    bizType = null,
    bizData = null
}
```

其他两个参数的作用如下。

| 参数 | 作用 |
|---|---|
| `message` | 当前用户发送的消息，包含用户ID、会话ID、消息内容等 |
| `execution` | 控制本次 AI 任务的执行、取消和超时 |
| `sendChunk` | 普通 AI 聊天时，将模型生成的正文分片发送给前端 |

`stages.blocking()` 负责执行数据库查询等阻塞操作，并管理相应阶段的超时和取消。

你现在理解业务逻辑时，可以先重点关注里面的这一行。

```java
loadShoppingContext(message)
```

---

# 三、第二步：loadShoppingContext() 获取本轮需要的上下文

代码位置：[ChatComponent.java 第153行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L153)

```java
private ShoppingContext loadShoppingContext(AgentMessage message) {

    var state = aiConversationService.loadShoppingState(message);

    var continuation = ShoppingContinuation.resolve(
            message.getUserMessage(),
            state
    );

    return new ShoppingContext(
            state,
            continuation,
            continuation == null
                    ? historyContext.load(message)
                    : null
    );
}
```

这个方法实际上做了三件事情。

1. 查询当前会话之前保存的导购状态。
2. 根据本轮用户消息判断是否需要接续导购。
3. 根据判断结果决定是否需要获取聊天历史。

最终封装成下面这个对象。

```java
private record ShoppingContext(
        ShoppingSessionState state,
        ShoppingContinuation continuation,
        AiHistoryContext.History history
) {}
```

这里的三个属性非常重要，后面所有的流程几乎都和它们有关。

## 1. state 是什么

```java
var state = aiConversationService.loadShoppingState(message);
```

代码位置：[AiConversationService.java 第323行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/service/AiConversationService.java#L323)

这个方法会查询数据库中当前用户、当前会话对应的 `shopping_state` 字段。

读取成功之后，将 JSON 反序列化为 `ShoppingSessionState` 对象，同时检查版本和必要字段。

假设之前用户已经查询过笔记本，展示了三张商品卡片。

| 卡片位置 | 商品ID | SKU | 价格 |
|---|---|---|---:|
| 第一款 | DEV | DEV16 | 4400元 |
| 第二款 | DEV | DEV32 | 4800元 |
| 第三款 | DEV | DEV64 | 4900元 |

那么读取出来的 `state` 大致如下。

```java
ShoppingSessionState {
    schemaVersion = 1,

    query = Query {
        requirement = ShoppingRequirement {
            category = "笔记本",
            minPrice = null,
            maxPrice = 5000,
            inStock = true,
            brand = null,
            model = null,
            referencedProductId = null,
            measurements = [],
            attributes = [],
            purpose = "java",
            preferences = [],
            preferLowerPrice = false,
            clarification = null,
            verifiedWeightBelow = null
        },

        phrase = null,

        recallText = "找5000元以内、有货、适合写Java的笔记本",

        cheaperThan = null,
        lighterThan = null
    },

    latest = CandidateList {
        messageId = 101,

        positions = [
            SkuReference("DEV", "DEV16"),
            SkuReference("DEV", "DEV32"),
            SkuReference("DEV", "DEV64")
        ]
    },

    previous = null,

    selected = null
}
```

这里面各个属性的含义如下。

| 属性 | 含义 |
|---|---|
| `schemaVersion` | 导购状态的数据结构版本 |
| `query` | 当前已经生效的完整购物需求 |
| `latest` | 最近一次生成的商品推荐列表 |
| `previous` | 前一批不同的推荐列表 |
| `selected` | 用户明确查看、选中的 SKU |

其中 `query` 又包含下面几个属性。

| 属性 | 含义 |
|---|---|
| `requirement` | 预算、品类、库存、规格、用途等购物条件 |
| `phrase` | 已经由目录验证过的长属性、尺寸等条件 |
| `recallText` | 用于再次召回商品的原始检索信息 |
| `cheaperThan` | 用户要求更便宜时使用的参照价格 |
| `lighterThan` | 用户要求更轻时使用的参照重量 |

**这里需要特别注意，`state` 保存的是最近一次有效的导购状态，它有可能来自上上轮，甚至更早的对话。**

例如用户连续发送以下消息。

```text
第一轮：帮我找5000元以内的笔记本。
第二轮：你是谁？
第三轮：我的订单有哪些？
第四轮：看看第二款。
```

第二轮和第三轮不会产生新的商品推荐状态，所以第四轮依然可以引用第一轮的第二款笔记本。

这也是步骤20和之前聊天历史处理方式的重要区别。

---

## 2. continuation 是什么

```java
var continuation = ShoppingContinuation.resolve(
        message.getUserMessage(),
        state
);
```

代码位置：[ShoppingContinuation.java 第50行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingContinuation.java#L50)

它负责判断用户当前这句话希望对已有的导购状态做什么操作。

对应的封装类如下。

```java
public record ShoppingContinuation(
        Kind kind,
        String text,
        List<SkuReference> references,
        boolean cheaper,
        boolean lighter,
        boolean sameProduct,
        String clarification
) {}
```

| 属性 | 作用 |
|---|---|
| `kind` | 本轮导购动作类型 |
| `text` | 后续用于提取条件的文本 |
| `references` | 用户明确指向的历史 SKU |
| `cheaper` | 是否要求更便宜 |
| `lighter` | 是否要求更轻 |
| `sameProduct` | 是否需要锁定同一个商品 |
| `clarification` | 需要向用户追问的内容 |

目前有四种动作类型。

```java
public enum Kind {
    VIEW,
    COMPARE,
    EDIT,
    CLARIFY
}
```

假设已经存在上面的笔记本导购状态。

| 用户本轮消息 | kind | 说明 |
|---|---|---|
| 看看第二款 | VIEW | 查看第二张卡片 |
| 比较第一款和第二款 | COMPARE | 比较指定商品规格 |
| 预算改到4500元 | EDIT | 修改预算 |
| 再便宜一点 | EDIT | 使用参照价格筛选 |
| 换成轻的 | EDIT | 使用参照重量筛选 |
| 还是刚才那款，给我32GB的 | EDIT | 同商品修改规格 |
| 取消品牌限制 | EDIT | 删除已有条件 |
| 看看第九款 | CLARIFY | 当前没有第九张卡片 |
| 帮我找女装 | null | 新的商品查询 |
| 我的订单有哪些 | null | 交给其他业务处理 |
| 你是谁 | null | 普通问题 |

这个判断主要由 Java 规则完成，不需要先调用大模型。

---

## 3. history 是什么

只有满足下面这个条件，才会执行聊天历史查询。

```java
continuation == null
        ? historyContext.load(message)
        : null
```

对应的封装类如下。

```java
public record History(
        List<Message> modelMessages,
        ShoppingTurn previousShopping,
        String pendingTargetQuestion
) {}
```

| 属性 | 作用 |
|---|---|
| `modelMessages` | 给大模型使用的近期历史问答 |
| `previousShopping` | 最近一轮有效聊天恰好是商品搜索时保存的导购信息 |
| `pendingTargetQuestion` | 上一轮助手追问商品名称时，用户原来提出的问题 |

后面我们会详细分析。

现在先记住下面这张表。

| 场景 | state | continuation | history |
|---|---|---|---|
| 新会话首次查询商品 | null | null | 空历史对象 |
| 已推荐商品，查看第二款 | 有值 | VIEW | null |
| 已推荐商品，修改预算 | 有值 | EDIT | null |
| 已推荐商品，重新找其他商品 | 有值 | null | 有值 |
| 已推荐商品，询问订单 | 有值 | null | 有值 |
| 没有推荐记录，直接说第二款 | null | CLARIFY | null |
| 上轮追问商品名，本轮补充名称 | 可能为空 | null | 包含待补答问题 |

注意，`state` 和 `history` 可以同时存在。

但按照现在的代码，`continuation` 和 `history` 不会同时有值。

---

# 四、场景一：新会话，第一次搜索分类商品

这是最简单的一种情况。

## 用户对话

> 用户：帮我找女装。

当前会话没有任何历史消息，也没有导购状态。

## 第一步，获取 ShoppingContext

执行了 `loadShoppingContext()` 之后。

```java
ShoppingContext {
    state = null,

    continuation = null,

    history = History {
        modelMessages = [],
        previousShopping = null,
        pendingTargetQuestion = null
    }
}
```

回到 `answer()`。

```java
if (context.continuation() != null)
```

条件不成立。

所以进入下面的方法。

```java
answerNewOrLegacy(
        message,
        execution,
        sendChunk,
        context.history(),
        context.state()
);
```

---

## 第二步，执行 answerNewOrLegacy()

代码位置：[ChatComponent.java 第176行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L176)

首先执行下面这行代码。

```java
var followUp = ShoppingFollowUp.resolve(
        message.getUserMessage(),
        history
);
```

进入 [ShoppingFollowUp.java 第27行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingFollowUp.java#L27)。

它会依次判断以下情况。

```text
是否正在补充上一轮询问的商品名称？
    ↓ 否
是否要求继续查询刚才的同一款商品？
    ↓ 否
是否正在调整上一轮商品的预算？
    ↓ 否
按照新的查询处理
```

因为当前没有历史，所以最后返回。

```java
ShoppingFollowUp {
    question = "帮我找女装",
    kind = NEW_SEARCH,
    productId = null,
    priorCandidates = []
}
```

此时调用下面的方法。

```java
followUp.usesHistory()
```

其内部实现为：

```java
return kind != Kind.NEW_SEARCH;
```

所以结果是 `false`。

---

## 第三步，提取当前问句中的分类和规格

```java
String question = followUp.question();

String category = followUp.usesHistory()
        ? null
        : RequirementExtractor.catalogBrowseName(question);

var skuRequest = followUp.usesHistory()
        ? null
        : RequirementExtractor.catalogSkuRequest(question);

var skuPhrase = followUp.usesHistory()
        ? null
        : RequirementExtractor.catalogSkuPhrase(question);
```

此时得到的结果如下。

```java
question = "帮我找女装";

category = "女装";

skuRequest = null;

skuPhrase = null;
```

这三个方法分工不同。

| 方法 | 主要提取内容 | 示例 |
|---|---|---|
| `catalogBrowseName()` | 可尝试作为完整分类名查询的文字 | 女装 |
| `catalogSkuRequest()` | 能直接识别的结构化规格 | 尺码=XL |
| `catalogSkuPhrase()` | 需要数据库验证的属性片段及商品词分界 | 红茶冻+口红 |

这里获得的 `category` 只是候选分类名称，还需要数据库确认。

接着判断。

```java
category == null
        && skuRequest == null
        && skuPhrase == null
```

由于 `category` 有值，所以进入目录查询。

```java
browseRequestedCatalog(
        "女装",
        null,
        null,
        "帮我找女装"
);
```

---

## 第四步，执行 browseRequestedCatalog()

代码位置：[ChatComponent.java 第424行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L424)

当前没有明确的长规格条件，因此执行分类查询。

```java
Optional<Answer> catalog =
        category == null
                ? Optional.empty()
                : browseCatalog(category);
```

进入下面的方法。

```java
browseCatalog("女装")
```

内部主要执行以下操作。

```java
productFacts.catalogCandidateIds("女装")
```

根据数据库中的真实分类查找候选商品。

假设查询到了三个商品。

```java
ids = ["P001", "P002", "P003"];
```

再检查这些商品的发布状态。

```java
List<String> published =
        ragDataTask.publishedProductReferences(ids);
```

假设全部通过。

```java
published = ["P001", "P002", "P003"];
```

然后构建购物需求。

```java
var requirement =
        ShoppingRequirement.forCategory("女装");
```

此时的对象为：

```java
ShoppingRequirement {
    category = "女装",
    minPrice = null,
    maxPrice = null,
    inStock = false,
    brand = null,
    model = null,
    referencedProductId = null,
    measurements = [],
    attributes = [],
    purpose = null,
    preferences = []
}
```

`inStock = false` 表示用户没有强制要求有货，并不表示只查询缺货商品。

最后调用：

```java
productFacts.match(published, requirement)
```

查询商品和 SKU 的真实信息，筛选符合条件的商品。

再封装为：

```java
productAnswer(
        cards,
        Query.of(requirement, null, "女装")
);
```

---

## 第五步，生成 Answer 和导购状态

假设最终展示了三张卡片。

```java
Answer {
    bizType = "product_search",

    text = "[三张商品卡片的JSON]",

    bizData = "[\"P001\",\"P002\",\"P003\"]",

    errorCode = null,

    shoppingState = ShoppingSessionState {
        schemaVersion = 1,

        query = Query {
            requirement = {
                category = "女装"
            },
            phrase = null,
            recallText = "女装",
            cheaperThan = null,
            lighterThan = null
        },

        latest = CandidateList {
            messageId = null,

            positions = [
                ("P001", "SKU01"),
                ("P002", "SKU02"),
                ("P003", "SKU03")
            ]
        },

        previous = null,
        selected = null
    }
}
```

此时 `latest.messageId` 暂时为空，因为这份推荐列表还没有完成版本关联。

随后执行：

```java
publishShoppingResult(
        answer,
        101,
        null,
        false
);
```

最终变成：

```java
latest.messageId = 101;
```

后续由执行服务将消息和导购状态保存到数据库。

### 本次完整调用链

```text
answer()
  └─ loadShoppingContext()
      ├─ loadShoppingState()       → null
      ├─ ShoppingContinuation.resolve() → null
      └─ historyContext.load()

  └─ answerNewOrLegacy()
      ├─ ShoppingFollowUp.resolve() → NEW_SEARCH
      ├─ catalogBrowseName()       → 女装
      ├─ catalogSkuRequest()       → null
      ├─ catalogSkuPhrase()        → null
      └─ browseRequestedCatalog()
          └─ browseCatalog()
              ├─ catalogCandidateIds()
              ├─ publishedProductReferences()
              ├─ ShoppingRequirement.forCategory()
              ├─ productFacts.match()
              └─ productAnswer()

  └─ publishShoppingResult()
  └─ AiConversationService.finish()
```

**这一轮不需要调用 AI 意图模型，也不需要执行商品向量相似度召回。**

---

# 五、场景二：第一次查询，带有分类和 SKU 属性

## 用户对话

> 用户：我要XL码的女装。

前面的执行过程和场景一相同。

```java
state = null;
continuation = null;

followUp = ShoppingFollowUp {
    question = "我要XL码的女装",
    kind = NEW_SEARCH,
    productId = null,
    priorCandidates = []
}
```

区别出现在规格提取阶段。

## 第一步，提取 SKU 请求

执行：

```java
RequirementExtractor.catalogSkuRequest(question)
```

这个方法内部会先调用：

```java
ShoppingRequirement base =
        extract(text, null, null);
```

即使现在还没有调用大模型，后端仍然可以通过规则识别服装尺码。

提取后得到：

```java
ShoppingRequirement {
    category = "女装",
    maxPrice = null,
    inStock = false,

    attributes = [
        Attribute {
            property = "尺码",
            value = "xl",
            fragment = false
        }
    ],

    measurements = [],
    preferences = []
}
```

最终封装成：

```java
CatalogSkuRequest {
    requirement = 上面的ShoppingRequirement,
    explicit = false
}
```

这里 `fragment = false` 表示尺码需要按规范化后的完整值匹配。

因此 XL 不会因为字符串包含关系而匹配到 XXL。

`explicit = false` 表示这条目录查询在未找到结果时，允许后续流程继续尝试识别。

---

## 第二步，按照规格查询商品

进入：

```java
browseRequestedCatalog(...)
```

假设完整分类候选名称没有命中，接下来执行：

```java
browseCatalogSkus(
        skuRequest.requirement(),
        question
);
```

内部调用：

```java
productFacts.catalogSkuCandidateIds(requirement);
```

这一步会使用分类和属性等条件寻找候选商品。

之后执行：

```java
ragDataTask.publishedProductReferences(ids);
```

检查发布状态。

再进行实际 SKU 校验。

假设数据库中有以下记录。

| 商品 | 分类 | 颜色 | 尺码 | 是否符合 |
|---|---|---|---|---|
| P001 | 女装 | 红色 | M | 否 |
| P001 | 女装 | 红色 | XL | 是 |
| P002 | 女装 | 绿色 | XL | 是 |
| P003 | 女装 | 白色 | XXL | 否 |
| P004 | 男装 | 黑色 | XL | 否 |

最终返回 P001 和 P002 对应的合格 SKU。

这时保存的导购状态会包含：

```java
state.query.requirement.category = "女装";

state.query.requirement.attributes = [
    Attribute("尺码", "xl", false)
];

state.latest.positions = [
    ("P001", "SKU-RED-XL"),
    ("P002", "SKU-GREEN-XL")
];
```

为下一轮继续修改尺码、颜色或者预算做准备。

<a id="test22"></a>

## 接着问，取消颜色和尺码后会查哪些女装

下面换用 `test22` 的实测商品。每轮都从上轮保存的完整需求开始修改。看第 5 轮和第 7 轮的区别，就能判断应该走哪条查询路径。

| 轮次 | 用户原话 | 合并后生效的条件 | 页面结果 |
|---|---|---|---|
| 1 | 我要XL码的女装 | 女装、XL | 39.90 元毛衣和 49.90 元针织衫，均为 XL |
| 2 | 再加上绿色 | 女装、绿色、XL | 绿色 XL |
| 3 | 尺码改成L | 女装、绿色、L | 绿色 L |
| 4 | 颜色改成粉色 | 女装、粉色、L | 粉色 L |
| 5 | 取消颜色限制 | 女装、L | 三件女装，各自展示匹配的 L 码 SKU |
| 6 | 尺码改成3XL | 女装、3XL | 只剩 49.90 元针织衫的 3XL |
| 7 | 取消尺码限制 | 女装 | 恢复 39.90、49.90、79.90 元三件女装 |
| 8 | 尺码改为L | 女装、L | 重新按 L 码筛选，仍限定女装 |

第 5 轮，`RequirementPatch.apply()` 只移除颜色，尺码 L 继续参与 `browseCatalogSkus()` 查询。第 6 轮用 3XL 替换 L。由于第 5 轮已清除颜色，第 7 轮再移除尺码时，需求里只剩女装。

```text
第 7 轮「取消尺码限制」
  ShoppingContinuation.resolve() → EDIT
  RequirementPatch.read()        → removed = {"尺码"}
  RequirementPatch.apply()       → category = "女装", attributes = []
  rerunShopping()                → phrase = null, referencedProductId = null
    └─ categoryOnly = true
         └─ browseCatalog("女装")
              ├─ catalogCandidateIds() 重新从分类获取商品 ID
              ├─ publishedProductReferences() 检查发布状态
              └─ productFacts.match() 每件商品选取一条合格 SKU 展示
```

之前这一步进入了普通召回，上轮只展示过一件 3XL 针织衫，召回后也只返回这一件。现在第 7 轮与直接发送「我想要女装」使用同一个分类入口。**卡片上仍会显示具体颜色和尺码**，那是当前展示的 SKU 信息。判断筛选是否取消，要看 `query.requirement.attributes` 是否已清空，以及其他女装是否重新出现。

两个口语表达也会影响这条路径。

- 「尺码改为L」和「尺码改成L」共用 `RequirementPatch.ASSIGN_VERB`。前者现在也会识别为 `EDIT`，保留女装分类。
- 也可以在第 6 轮后说「取消尺寸限制」。已有尺码，且没有独立的尺寸属性、结构化长度或整组长宽时，`read()` 会把尺码也加入待移除字段。床垫的整组长宽有自己的处理规则，见第十一章。

如果第 6 轮还保留了「100 元以内」或「有货」，取消尺码后仍要核验这些条件，不能直接按纯分类出卡。

对应[女装分类恢复回归测试](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java#L408)。

---

# 六、场景三：第一次查询，需要进入 AI 意图识别和向量检索

## 用户对话

> 用户：找5000元以内、有货、适合写Java的笔记本。

假设目录查询未能独立确认这个包含用途的复杂需求。

此时执行：

```java
answerByIntent(
        message,
        execution,
        sendChunk,
        history.modelMessages(),
        followUp
);
```

代码位置：[ChatComponent.java 第376行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L376)

## 第一步，调用 analyzeIntent()

```java
analyzeIntent(message, history, followUp)
```

这个方法会将历史消息、当前问题、意图识别提示词交给大模型。

假设模型返回：

```json
{
  "intent": "PRODUCT_SEARCH",
  "data": "Java开发笔记本",
  "shopping": {
    "category": "笔记本",
    "purpose": "Java"
  }
}
```

经过 `decodeIntent()` 和 `shoppingFields()` 解析之后，得到：

```java
IntentResult {
    intent = PRODUCT_SEARCH,

    data = "Java开发笔记本",

    orderId = null,
    orderItemId = null,
    payOrderId = null,

    shopping = ProposedFields {
        category = "笔记本",
        brand = null,
        model = null,
        purpose = "Java",
        preference = null,
        property = null,
        value = null,
        unsupportedSpec = null
    }
}
```

然后进入：

```java
case PRODUCT_SEARCH ->
        searchProduct(message, execution, result, followUp);
```

---

## 第二步，执行 searchProduct()

代码位置：[ChatComponent.java 第600行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L600)

```java
ShoppingRequirement requirement =
        RequirementExtractor.extract(
                question,
                intent.shopping(),
                followUp.productId()
        );
```

此时三个参数分别是：

```java
question = "找5000元以内、有货、适合写Java的笔记本";

intent.shopping() = ProposedFields {
    category = "笔记本",
    purpose = "Java"
};

followUp.productId() = null;
```

`extract()` 会综合用户原话和 AI 返回的数据，完成预算、库存、规格等条件的提取和校验。

最终得到：

```java
ShoppingRequirement {
    minPrice = null,
    maxPrice = 5000,
    inStock = true,

    category = "笔记本",

    brand = null,
    model = null,
    referencedProductId = null,

    measurements = [],
    attributes = [],

    purpose = "java",
    preferences = [],

    preferLowerPrice = false,
    clarification = null,
    verifiedWeightBelow = null
}
```

其中：

- 5000元由 `prices()` 提取。
- 有货由库存规则识别。
- 笔记本由品类识别规则提取。
- Java 由用途识别规则和模型字段辅助确定。

确认不需要追问之后，进入：

```java
searchByMode(...)
```

---

## 第三步，按照检索模式查找商品

现在你的代码仍然支持两种模式。

```java
if (shoppingSearchProperties.getRetrievalMode()
        == RetrievalMode.HYBRID) {
    return searchHybrid(...);
}
```

### 如果采用 vector 模式

```text
searchByMode()
    ↓
清理检索文字
    ↓
retrieve()
    ↓
向量数据库返回 List<Document>
    ↓
提取商品ID并去重
    ↓
matchProducts()
    ↓
matchProductCards()
    ↓
productFacts.matchSkus()
    ↓
recommend()
    ↓
productAnswer()
```

其中 `recommend()` 会根据是否有明确的规格限制、用途依据等，决定直接使用校验结果，还是继续调用模型判断相关性。

### 如果采用 hybrid 模式

```text
searchByMode()
    ↓
searchHybrid()
    ↓
productSearchService.recall()
    ├─ 关键词召回
    └─ 向量召回
    ↓
productSearchService.rank()
    ├─ 合并商品ID
    ├─ 补充历史候选
    ├─ MySQL校验SKU
    ├─ 生成各路SKU排名
    ├─ RRF融合排名
    └─ 补充已通过预算校验的SKU
    ↓
productAnswer()
```

两种模式最终都需要根据 MySQL 中的真实商品和 SKU 数据进行校验。

---

## 第四步，ProductFactService 校验商品

代码位置：[ProductFactService.java 第108行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/service/ProductFactService.java#L108)

```java
productFacts.matchSkus(candidateIds, requirement);
```

内部进入：

```java
readSkuFacts(candidateIds, requirement, Set.of());
```

主要执行以下操作。

1. 查询仍在售的商品。
2. 校验分类、型号、品牌和指定商品ID。
3. 查询商品对应的 SKU。
4. 查询商品对应的属性值。
5. 根据每条 SKU 实际绑定的属性值进行核对。
6. 检查预算、库存、规格等限制条件。
7. 生成 `ProductMatch` 和商品卡片。

假设数据库中有以下商品。

| 商品ID | SKU | 价格 | 库存 | Java用途依据 | 结果 |
|---|---|---:|---:|---|---|
| DEV | DEV16 | 4400 | 4 | 有 | 通过 |
| DEV | DEV32 | 4800 | 3 | 有 | 通过 |
| DEV | DEV64 | 4900 | 2 | 有 | 通过 |
| PRO | PRO32 | 7999 | 7 | 有 | 超出预算 |
| OUT | OUT16 | 3299 | 0 | 有 | 没有库存 |

最终假设依次展示前三张卡片。

此时生成的导购状态，就是前面第三部分举例的 `ShoppingSessionState`。

**接下来的场景，我们都以这三张笔记本卡片为基础。**

---

# 七、场景四：上一轮已展示商品，本轮查看第二款

## 用户对话

> 第一轮：找5000元以内、有货、适合写Java的笔记本。  
> 第二轮：看看第二款。

这时正式进入步骤20新增的继续导购逻辑。

## 第一步，重新进入 answer()

当前消息如下。

```java
AgentMessage {
    messageId = 102,
    conversationId = 1,
    userId = "U001",
    userMessage = "看看第二款"
}
```

再次执行：

```java
loadShoppingContext(message)
```

这次 `state` 已经有值。

```java
state.latest.positions = [
    ("DEV", "DEV16"),
    ("DEV", "DEV32"),
    ("DEV", "DEV64")
];

state.selected = null;
```

---

## 第二步，ShoppingContinuation.resolve() 判断本轮动作

```java
ShoppingContinuation.resolve("看看第二款", state)
```

内部首先进行规范化。

```java
String text = normalized(input);
```

然后提取序号。

```java
var positions = ORDINAL.matcher(text)
        .results()
        .map(match -> ordinal(match.group(1)))
        .toList();
```

此时：

```java
positions = [2];
```

随后判断：

```java
boolean cheaper = false;
boolean lighter = false;
boolean same = false;
```

识别到用户想查看某一个位置，于是进入：

```java
locate(...)
```

内部通过：

```java
slots(state.latest(), positions)
```

获取对应的 SKU 引用。

它的核心逻辑相当于：

```java
state.latest().positions().get(2 - 1);
```

得到：

```java
SkuReference {
    productId = "DEV",
    skuHash = "DEV32"
}
```

最后封装：

```java
ShoppingContinuation {
    kind = VIEW,
    text = "",
    references = [
        SkuReference("DEV", "DEV32")
    ],
    cheaper = false,
    lighter = false,
    sameProduct = false,
    clarification = null
}
```

由于已经确定了本轮动作，最终的 `ShoppingContext` 为：

```java
ShoppingContext {
    state = 上一轮保存的笔记本导购状态,

    continuation = {
        kind = VIEW,
        references = [("DEV", "DEV32")]
    },

    history = null
}
```

**这里甚至不会执行 `historyContext.load(message)`。**

---

## 第三步，进入 continueShopping()

代码位置：[ChatComponent.java 第216行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L216)

```java
return switch (continuation.kind()) {

    case CLARIFY -> ...;

    case EDIT -> ...;

    case VIEW, COMPARE -> ...;
};
```

当前进入 `VIEW` 分支。

```java
var references = continuation.references();

var fresh = productFacts.readReferences(
        references,
        ragDataTask::publishedProductReferences
);
```

此时：

```java
references = [
    ("DEV", "DEV32")
];
```

`readReferences()` 会重新查询数据库，检查：

- 商品是否仍然处于发布状态。
- 商品是否仍然在售。
- DEV32 这个 SKU 是否依然存在。
- 当前价格是多少。
- 当前库存是多少。
- 当前规格属性是什么。

假设第一轮展示时价格为4800元，用户发送第二轮消息时价格已经调整为4700元。

那么此次查询结果为：

```java
fresh = Map {
    ("DEV", "DEV32") -> RecommendationResult {
        productId = "DEV",
        propertyValueIdHash = "DEV32",
        price = 4700,
        stock = 3
    }
}
```

随后：

```java
var selected = references.getFirst();

return productAnswer(
        List.of(fresh.get(selected))
).withState(state.select(selected));
```

## 第四步，更新选中商品

`state.select(selected)` 会生成一份新的状态。

```java
ShoppingSessionState {
    query = 原来的购物条件,

    latest = {
        messageId = 101,
        positions = [
            ("DEV", "DEV16"),
            ("DEV", "DEV32"),
            ("DEV", "DEV64")
        ]
    },

    previous = null,

    selected = ("DEV", "DEV32")
}
```

注意这里的 `latest` 仍然有三张卡片。

虽然当前页面只返回第二款的详情卡片，但原来的推荐列表顺序没有改变。

这样下一轮用户说「看看第一款」，仍然可以正确找到 DEV16。

### 本次完整调用链

```text
answer()
  └─ loadShoppingContext()
      ├─ loadShoppingState()
      └─ ShoppingContinuation.resolve()
          ├─ ordinal()
          ├─ locate()
          └─ slots()

  └─ continueShopping()
      └─ VIEW
          ├─ productFacts.readReferences()
          ├─ productAnswer()
          └─ state.select()

  └─ publishShoppingResult()
  └─ AiConversationService.finish()
```

本轮不需要经过：

```text
historyContext.load()
ShoppingFollowUp.resolve()
answerNewOrLegacy()
analyzeIntent()
searchByMode()
```

---

# 八、场景五：用户说太贵了，修改预算

这种情况是你前面测试鱼竿时经常遇到的问题。

## 用户对话

> 第一轮：找5000元以内、有货、适合写Java的笔记本。  
> 第二轮：预算改到4500元。

## 第一步，判断继续导购的类型

```java
ShoppingContinuation.resolve(
        "预算改到4500元",
        state
);
```

得到：

```java
ShoppingContinuation {
    kind = EDIT,

    text = "预算改到4500元",

    references = [],

    cheaper = false,
    lighter = false,
    sameProduct = false,

    clarification = null
}
```

这里的 `cheaper` 为 `false`。

因为用户给出了明确预算4500元，不需要计算相对于某款商品便宜多少。

随后进入：

```java
continueShopping(...)
```

执行：

```java
case EDIT ->
        continueSearch(
                message,
                execution,
                state,
                continuation
        );
```

---

## 第二步，执行 continueSearch()

代码位置：[ChatComponent.java 第239行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L239)

首先执行：

```java
var patch = RequirementPatch.read(
        continuation.text(),
        state.query()
);
```

这是步骤20里面非常重要的一个类。

## RequirementPatch 是什么

它表示用户这一轮希望对之前购物需求进行哪些修改。

代码位置：[RequirementPatch.java](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/RequirementPatch.java)

```java
public record RequirementPatch(
        Mode mode,
        ShoppingRequirement values,
        Set<String> removed,
        List<String> dimensions,
        boolean replaceProduct
) {}
```

| 参数 | 作用 |
|---|---|
| `mode` | 新增条件还是替换条件 |
| `values` | 本轮新提取出的购物条件 |
| `removed` | 用户明确要求取消的条件 |
| `dimensions` | 本轮新指定的整组长宽尺寸 |
| `replaceProduct` | 是否允许更换之前锁定的商品或型号 |

当前执行：

```java
RequirementPatch.read(
        "预算改到4500元",
        原来的Query
);
```

方法内部会处理预算修改措辞，并补充原有品类帮助提取。

最终产生的关键数据如下。

```java
RequirementPatch {
    mode = REPLACE,

    values = ShoppingRequirement {
        category = "笔记本",
        maxPrice = 4500,
        minPrice = null,
        inStock = false,
        purpose = null,
        attributes = [],
        measurements = []
    },

    removed = [],

    dimensions = [],

    replaceProduct = false
}
```

你可能会注意到这里有两个问题。

```java
inStock = false;

purpose = null;
```

上一轮明明要求有货，并且用于 Java 开发。

为什么这里没有了？

因为 `patch.values()` 主要记录这一轮提取出来的新条件。

接下来还要与上一轮的条件进行合并。

---

## 第三步，判断是否需要相对价格或重量参照

```java
boolean relativePrice =
        continuation.cheaper()
        && !patch.values().hasPriceConstraint();

boolean relativeWeight =
        continuation.lighter();
```

当前结果：

```java
relativePrice = false;

relativeWeight = false;
```

接着获取参照对象。

```java
SkuReference reference =
        continuation.referenceForRelative(state);
```

假设当前有三张卡片，并且用户没有选中过商品。

```java
reference = null;
```

但是由于当前已经明确给出预算，所以不需要参照商品，可以继续执行。

接着判断是否锁定同一个商品。

```java
String productId =
        continuation.sameProduct()
        && !relativePrice
        && !relativeWeight
        && !patch.replaceProduct()
            ? ...
            : null;
```

当前：

```java
productId = null;
```

代表本轮可以在原有需求下重新寻找符合条件的商品。

---

## 第四步，合并上一轮购物条件

```java
Query updated = patch.apply(
        state.query(),
        productId
);
```

这是整个继续导购最关键的一步。

看看新旧条件的对比。

| 字段 | 上一轮条件 | 本轮提取条件 | 合并后 |
|---|---|---|---|
| category | 笔记本 | 笔记本 | 笔记本 |
| maxPrice | 5000 | 4500 | 4500 |
| inStock | true | false | true |
| purpose | java | null | java |
| brand | null | null | null |
| attributes | [] | [] | [] |

最终得到：

```java
Query {
    requirement = ShoppingRequirement {
        category = "笔记本",
        maxPrice = 4500,
        inStock = true,
        purpose = "java",
        attributes = [],
        measurements = []
    },

    phrase = null,

    recallText = 原来的检索文字,

    cheaperThan = null,

    lighterThan = null
}
```

用户只修改了预算，所以之前的库存、用途等条件都保留下来了。

---

## 第五步，重新检索商品

接下来调用：

```java
rerunShopping(
        message,
        execution,
        state,
        updated
);
```

代码位置：[ChatComponent.java 第300行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L300)

首先取得真正生效的购物要求。

```java
var requirement =
        updated.effectiveRequirement();
```

随后生成新的召回文字。

```java
String recallText =
        continuationRecallText(updated);
```

本轮得到：

```java
recallText = "笔记本 java";
```

预算和库存仍然保存在 `requirement` 中，后续交给数据库核验。

然后获取上一批展示过的商品ID。

```java
var prior = state.latest()
        .positions()
        .stream()
        .map(SkuReference::productId)
        .distinct()
        .toList();
```

因为三张卡片属于同一个商品，所以：

```java
prior = ["DEV"];
```

接着构建：

```java
var followUp = new ShoppingFollowUp(
        recallText,
        ShoppingFollowUp.Kind.PRICE_CHANGE,
        null,
        prior
);
```

此时：

```java
ShoppingFollowUp {
    question = "笔记本 java",
    kind = PRICE_CHANGE,
    productId = null,
    priorCandidates = ["DEV"]
}
```

这里又出现了 `ShoppingFollowUp`，但是要注意，代码直接通过 `new` 构建了这个对象。

**这里没有再次调用 `ShoppingFollowUp.resolve()` 判断历史对话。**

这样做是为了复用步骤19的商品召回方法，将上一批商品ID传递给检索流程。

同理，下面的意图对象也是直接构建的。

```java
var intent = new IntentResult(
        Intent.PRODUCT_SEARCH,
        null,
        null,
        null,
        null,
        null
);
```

因为前面已经确定本轮是继续导购，所以不需要重新调用大模型判断意图。

本例仍有预算、库存和 Java 用途，且没有目录片段、指定商品或文字属性，因此会调用

```java
searchByMode(...)
```

假设最终只有 DEV16 符合预算。

| SKU | 价格 | 结果 |
|---|---:|---|
| DEV16 | 4400 | 通过 |
| DEV32 | 4800 | 超过4500元 |
| DEV64 | 4900 | 超过4500元 |

---

## 第六步，保存新旧两批推荐列表

执行：

```java
publishShoppingResult(
        answer,
        102,
        priorState,
        true
);
```

最终状态变为：

```java
ShoppingSessionState {
    query = {
        requirement = {
            category = "笔记本",
            maxPrice = 4500,
            inStock = true,
            purpose = "java"
        }
    },

    latest = {
        messageId = 102,
        positions = [
            ("DEV", "DEV16")
        ]
    },

    previous = {
        messageId = 101,
        positions = [
            ("DEV", "DEV16"),
            ("DEV", "DEV32"),
            ("DEV", "DEV64")
        ]
    },

    selected = null
}
```

此时用户甚至可以继续说：

> 看看上一批第二款。

系统可以根据 `previous` 找到 DEV32。

### 本次完整调用链

```text
answer()
  └─ loadShoppingContext()
      ├─ loadShoppingState()
      └─ ShoppingContinuation.resolve() → EDIT

  └─ continueShopping()
      └─ continueSearch()
          ├─ RequirementPatch.read()
          ├─ referenceForRelative()
          ├─ RequirementPatch.apply()
          └─ rerunShopping()
              ├─ effectiveRequirement()
              ├─ continuationRecallText()
              ├─ 获取历史商品ID
              ├─ 构建ShoppingFollowUp
              ├─ 构建IntentResult
              └─ searchByMode()

  └─ publishShoppingResult()
      └─ state.publish()

  └─ AiConversationService.finish()
```

---

# 九、场景六：用户只说再便宜一点

这个场景和上面的明确修改预算存在区别。

## 用户对话

> 第一轮：帮我找5000元以内的笔记本。  
> 第二轮：看看第二款。  
> 第三轮：再便宜一点。

假设第二款当前价格为4800元。

此时已有状态：

```java
state.query.requirement.maxPrice = 5000;

state.selected = ("DEV", "DEV32");
```

## 第一步，解析接续动作

```java
ShoppingContinuation {
    kind = EDIT,
    text = "再便宜一点",
    references = [],
    cheaper = true,
    lighter = false,
    sameProduct = false,
    clarification = null
}
```

## 第二步，提取本轮修改条件

```java
var patch = RequirementPatch.read(...);
```

用户没有给出明确的价格数字。

```java
patch.values().maxPrice() = null;
```

所以：

```java
boolean relativePrice =
        true && !false;
```

得到：

```java
relativePrice = true;
```

## 第三步，获取参照商品

```java
SkuReference reference =
        continuation.referenceForRelative(state);
```

该方法按照下面的优先级取参照款。

```text
本轮明确指定的SKU
        ↓ 没有
之前选中的SKU
        ↓ 没有
最新列表中唯一的一张卡片
        ↓ 仍然没有
返回null，要求用户说明参照商品
```

由于上一轮已经查看了第二款，所以得到：

```java
reference = SkuReference("DEV", "DEV32");
```

接着重新查询数据库中的实际价格。

```java
productFacts.readReferences(...)
```

假设：

```java
card.price() = 4800;
```

随后构建：

```java
ReferenceFact {
    sku = ("DEV", "DEV32"),
    amount = 4800,
    readAt = 本次数据库查询时间
}
```

将它记录在：

```java
query.cheaperThan
```

此时的 Query 如下。

```java
Query {
    requirement = {
        category = "笔记本",
        maxPrice = 5000
    },

    cheaperThan = {
        sku = ("DEV", "DEV32"),
        amount = 4800
    },

    lighterThan = null
}
```

注意，原有的5000元预算依然存在。

---

## 第四步，计算实际生效的价格

执行：

```java
updated.effectiveRequirement();
```

内部有下面的逻辑。

```java
BigDecimal relativeMaximum =
        cheaperThan.amount()
                .subtract(new BigDecimal("0.01"));

maximum = maximum == null
        ? relativeMaximum
        : maximum.min(relativeMaximum);
```

转换为数字就是：

```java
relativeMaximum = 4800 - 0.01;

maximum = min(5000, 4799.99);
```

最终用于数据库校验的最高价格为：

```java
maxPrice = 4799.99;
```

因此：

| 商品价格 | 是否符合 |
|---:|---|
| 4400 | 是 |
| 4799.99 | 是 |
| 4800 | 否 |
| 4900 | 否 |

### 如果没有选中过商品怎么办

假设用户第一轮获得三张卡片，第二轮直接说：

> 再便宜一点。

此时无法确定用户想和哪款商品比较。

```java
reference = null;
relativePrice = true;
```

于是触发：

```java
if ((relativePrice || relativeWeight)
        && reference == null) {
    return Mono.just(Answer.chat(...));
}
```

系统直接追问：

> 你想和哪一款比较？请先告诉我是最新一批的第几款，或先选中一款。

不会擅自选择某张卡片作为参照。

如果用户要求「换成轻的」，也会经过类似流程，只是参照数据换成经过验证的 SKU 重量，并统一转换为克。

---

# 十、场景七：还是刚才那款，给我32GB的

## 用户对话

> 第一轮：我想买一台星桥 Dev14 笔记本。  
> 第二轮：还是刚才那款，给我32GB的。

假设上一轮展示了：

```java
state.latest.positions = [
    ("DEV", "DEV16")
];
```

原来的购物要求为：

```java
ShoppingRequirement {
    category = "笔记本",
    model = "dev14",
    measurements = [],
    referencedProductId = null
}
```

## 第一步，识别同款修改规格

```java
ShoppingContinuation {
    kind = EDIT,

    text = "还是刚才那款,给我32gb的。",

    references = [],

    cheaper = false,
    lighter = false,

    sameProduct = true,

    clarification = null
}
```

## 第二步，提取规格条件

```java
RequirementPatch.read(...)
```

提取出32GB的容量要求。

```java
measurements = [
    Measurement {
        dimension = CAPACITY,
        value = 32,
        comparison = EXACT
    }
];
```

因为用户只说了32GB，代码暂时按容量处理。如果用户明确说「32GB内存」，则可以按 `MEMORY` 进行识别。

## 第三步，锁定上一轮商品

```java
SkuReference reference =
        continuation.referenceForRelative(state);
```

由于上轮只有一张卡片，得到：

```java
reference = ("DEV", "DEV16");
```

随后：

```java
String productId =
        continuation.sameProduct()
        && !relativePrice
        && !relativeWeight
        && !patch.replaceProduct()
            ? reference != null
                ? reference.productId()
                : continuation.singleProduct(state)
            : null;
```

最终：

```java
productId = "DEV";
```

再通过：

```java
Query updated =
        patch.apply(state.query(), "DEV");
```

得到：

```java
ShoppingRequirement {
    category = "笔记本",
    model = "dev14",

    referencedProductId = "DEV",

    measurements = [
        Measurement(CAPACITY, 32, EXACT)
    ]
}
```

## 第四步，只查询这个商品的其他 SKU

进入：

```java
rerunShopping(...)
```

此时满足：

```java
requirement.referencedProductId() != null
```

于是直接执行指定商品的查询。

```java
List<String> ids =
        ragDataTask.publishedProductReferences(
                List.of("DEV")
        );

var cards = matchProductCards(ids, requirement);
```

假设数据库存在：

| 商品ID | SKU | 规格 | 结果 |
|---|---|---|---|
| DEV | DEV16 | 16GB / 512GB | 不符合容量 |
| DEV | DEV32 | 32GB / 1TB | 符合 |
| PRO | PRO32 | 32GB / 1TB | 商品ID不符合 |

最终只返回 DEV32。

这里需要理解一个细节。

**查看第二款时锁定的是具体 SKU，同款修改规格时锁定的是商品ID。**

| 操作 | 锁定范围 |
|---|---|
| 看看第二款 | `productId + skuHash` |
| 还是刚才那款，给我32GB的 | `productId` |
| 预算改到4500元 | 沿用原条件，未额外指定同款时不新增商品锁定 |
| 换一台5000元以内的 | 允许解除原有型号及商品限制 |

如果上一轮存在多个不同商品，又没有明确选中哪个商品，系统会调用：

```java
Answer.askProductTarget()
```

询问用户具体想要哪一款。

---

# 十一、场景八：长属性、尺寸等条件需要继续保留

这个场景对应你之前测试的床垫。

## 用户对话

> 第一轮：我要120×190cm尊享环保抑菌竹炭分区静音布袋弹簧+3E棕 22cm厚偏硬的床垫，900元以内，还要有货。  
> 第二轮：预算改到850元。  
> 第三轮：预算改到899元。

这里有一个关键点，第一轮保存的 `Query` 中会有 `phrase`。

```java
Query {
    requirement = {
        maxPrice = 900,
        inStock = true
    },

    phrase = CatalogSkuPhrase {
        terms = [
            {
                fragment = "尊享环保抑菌竹炭分区静音布袋弹簧+3e棕 22cm厚偏硬",
                subject = "床垫"
            }
        ],

        requiredAttributes = [],

        dimensionPatterns = [
            "120×190cm对应的规范化匹配规则"
        ],

        constraints = 原来的预算和库存条件
    },

    cheaperThan = null,
    lighterThan = null
}
```

这里的尺寸规则采用便于阅读的示意值。

当第二轮说「预算改到850元」时：

```java
RequirementPatch.read(...)
```

提取：

```java
maxPrice = 850;
```

然后：

```java
patch.apply(...)
```

内部还会调用：

```java
updatePhrase(old.phrase(), updated);
```

因为用户没有修改尺寸，也没有取消款式限制，所以原来的长属性和尺寸继续保留。

随后进入：

```java
rerunShopping(...)
```

满足：

```java
updated.phrase() != null
```

于是执行：

```java
productFacts.matchCatalogPhrase(
        updated.phrase().withConstraints(requirement),
        ragDataTask::publishedProductReferences
);
```

假设数据库存在：

| 床垫规格 | 价格 | 库存 | 是否符合850元预算及原条件 |
|---|---:|---:|---|
| 120×190cm 尊享款 | 899 | 2 | 否，超过预算 |
| 120×200cm 尊享款 | 800 | 5 | 否，尺寸不符 |

所以第二轮应该返回空商品列表。

但是这份空结果依然会保存更新后的购物需求。

```java
state.query.requirement.maxPrice = 850;

state.query.phrase = 原来的规格和尺寸;

state.latest.positions = [];
```

第三轮用户说：

> 预算改到899元。

系统继续按照之前的120×190cm和尊享款查询，最终重新找到899元的那条 SKU。

这个场景在你项目的[步骤20自动化测试](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java#L297)中也有专门覆盖。

<a id="test20"></a>

## 同样是目录片段，为什么鱼竿的「2.7米」可以单独取消

`test20` 的第一轮直接命中了商城目录。这里有个容易忽略的细节，`measurements` 为空，查询依然限制长度。下面只列出这轮 `Query` 中和检索有关的字段。

```text
query
├─ requirement
│  ├─ category = null
│  ├─ measurements = []
│  ├─ maxPrice = 35
│  └─ inStock = true
└─ phrase
   ├─ terms[0].subject = "鲫鱼竿"
   ├─ terms[0].fragment = "2.7米"
   ├─ requiredAttributes = []
   └─ dimensionPatterns = []
```

商品词和长度保存在同一个 `Term` 里。第 2 轮只调整预算，2.7 米仍然有效。之前第 3 轮只清理结构化长度，目录还在匹配「2.7米」，所以再加「3.6米」也查不到。现在 `RequirementPatch.apply()` 会同步检查这两处。

| 轮次 | 用户原话 | 本轮生效的长度和预算 | 页面结果 |
|---|---|---|---|
| 1 | 找2.7米、35元以内、有货的鲫鱼竿 | 目录片段 2.7 米，≤ 35 元 | 2.7 米，32.50 元 |
| 2 | 太贵了，换成20元以内、有货的鱼竿 | 仍是 2.7 米，≤ 20 元 | 空列表，2.7 米超出预算 |
| 3 | 取消长度限制 | 不限长度，≤ 20 元 | 3.6 米 18.16 元、3.9 米 19.50 元 |
| 4 | 3.6米的 | 结构化长度 3600 毫米，≤ 20 元 | 只显示 3.6 米 |
| 5 | 还是刚才那款，给我3.9米的 | 同商品，长度改为 3900 毫米，≤ 20 元 | 只显示 3.9 米 |
| 6 | 预算改到19元 | 同商品、3.9 米，≤ 19 元 | 空列表，不能改推 3.6 米 |
| 7 | 预算改到19.50元 | 同商品、3.9 米，≤ 19.50 元 | 恢复 3.9 米，19.50 元 |

全程都要求有货。第 2 轮和第 6 轮的空列表表示本轮没有匹配的 SKU。系统仍然保存更新后的 `query`，下一轮可以直接修改条件。

```mermaid
flowchart TD
    A["RequirementPatch.apply()"] --> B["检查原有 measurements"]
    A --> C["updatePhrase() 检查主片段和附加片段"]
    C --> D{"整段是独立数值规格吗"}
    D -->|"否"| E["保留文字，例如 22cm厚偏硬"]
    D -->|"是"| F{"keepMeasurement() 是否保留旧值"}
    B --> F
    F -->|"保留"| G["只改预算时继续限制原长度"]
    F -->|"移除"| H["去掉旧数值，主片段保留商品词"]
    E --> I["合并本轮规格、预算和库存"]
    G --> I
    H --> I
    I --> J["本例仍有 phrase，执行 matchCatalogPhrase()"]
    J --> K["在同一条 SKU 上核对所有有效条件"]
```

第 3 轮的关键变化是 `Term("2.7米", "", "鲫鱼竿")` 变为 `Term("", "", "鲫鱼竿")`。商品范围仍由 `subject` 提供，因此 `phrase` 仍然存在。如果数值在 `requiredAttributes` 里，则直接移除对应的附加片段。用户也可以从第 2 轮直接说「3.6米的」，替换长度时会去掉旧的 2.7 米条件。

对照床垫案例，`keepFragment()` 只把整段能识别为独立数值的片段交给 `keepMeasurement()` 判断。「22cm厚偏硬」属于款名文字，取消长度时仍保留。`120×190cm` 单独存放在 `dimensionPatterns`，说「取消尺寸限制」或「取消长宽限制」才会清除这组长宽。

可对照 [updatePhrase()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/RequirementPatch.java#L139)、[鱼竿多轮回归测试](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java#L328) 和[长款名与附加规格回归测试](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java#L367)。

---

# 十二、场景九：比较上一轮的两款商品

## 用户对话

> 第一轮：帮我找5000元以内的笔记本。  
> 第二轮：比较第一款和第二款。

经过：

```java
ShoppingContinuation.resolve(...)
```

得到：

```java
ShoppingContinuation {
    kind = COMPARE,

    text = "",

    references = [
        ("DEV", "DEV16"),
        ("DEV", "DEV32")
    ],

    cheaper = false,
    lighter = false,
    sameProduct = false,
    clarification = null
}
```

进入：

```java
continueShopping(...)
```

执行：

```java
var fresh = productFacts.readReferences(
        references,
        ragDataTask::publishedProductReferences
);
```

重新查询两个 SKU 的真实信息。

假设之前第二款价格是4800元，现在已经涨到5150元，并且库存为0。

得到：

```java
fresh = {
    ("DEV", "DEV16") -> {
        price = 4400,
        stock = 4,
        weightGrams = 950
    },

    ("DEV", "DEV32") -> {
        price = 5150,
        stock = 0,
        weightGrams = 1250
    }
}
```

随后构建：

```java
var items = references.stream()
        .map(reference ->
                ComparisonResult.Item.from(
                        fresh.get(reference)
                ))
        .toList();
```

返回：

```java
Answer.card(
        UserIntentEnum.PRODUCT_COMPARISON,
        List.of(new ComparisonResult(items)),
        List.of()
);
```

最终：

```java
Answer {
    bizType = "product_comparison",

    text = "[两款商品的比较数据]",

    bizData = null,

    shoppingState = null
}
```

比较展示的是当前真实价格和库存，即使某款已经超过原来的5000元预算，也能正常展示其变化。

这里 `shoppingState = null` 的意思是，本轮没有需要写回的新导购状态。

数据库原来的导购状态仍然保留。

---

# 十三、场景十：用户引用不明确，需要追问

假设之前有两批不同的推荐列表。

```java
state.latest.positions = [
    ("P001", "SKU01"),
    ("P002", "SKU02")
];

state.previous.positions = [
    ("P003", "SKU03"),
    ("P004", "SKU04")
];
```

此时用户说：

> 看看第二款。

进入：

```java
ShoppingContinuation.resolve(...)
```

随后进入：

```java
locate(...)
```

代码发现：

```java
最新一批第二款 = ("P002", "SKU02");

上一批第二款 = ("P004", "SKU04");
```

两个位置对应不同商品，存在歧义。

于是返回：

```java
ShoppingContinuation {
    kind = CLARIFY,

    text = "",

    references = [],

    cheaper = false,
    lighter = false,
    sameProduct = false,

    clarification =
        "这段对话里有不同的推荐列表。请说明是「最新一批第几款」还是「上一批第几款」。"
}
```

进入：

```java
continueShopping(...)
```

直接执行：

```java
case CLARIFY ->
        Mono.just(
                Answer.chat(continuation.clarification())
        );
```

此时不会继续进行商品召回。

下一轮用户说：

> 最新一批第二款。

就可以明确定位到：

```java
("P002", "SKU02")
```

<a id="test21"></a>

## 两批鱼竿属于同一个商品，如何区分两次的第二款

`test21` 中，四张卡片的 `productId` 相同，`skuHash` 不同。先用两个价格区间建立两批列表，再连续查看和比较。

| 轮次 | 用户原话 | 动作与页面结果 |
|---|---|---|
| 1 | 帮我找20元以内有货的鱼竿，价格从低到高 | 第一批按价格排列，3.6 米 18.16 元、3.9 米 19.50 元 |
| 2 | 预算改到22元到30元 | `EDIT` 产生第二批，4.5 米 22.75 元、4.8 米 29.25 元 |
| 3 | 第二款 | `CLARIFY`，两批第二位的 SKU 不同，询问要看哪一批 |
| 4 | 上一批第二款 | `VIEW`，查看 3.9 米 19.50 元 |
| 5 | 最新一批第二款 | `VIEW`，查看 4.8 米 29.25 元 |
| 6 | 比较上一批第一款和最新一批第二款 | `COMPARE`，左侧 3.6 米，右侧 4.8 米 |
| 7 | 比较最新一批第一款和第二款 | `COMPARE`，左侧 4.5 米，右侧 4.8 米 |

第 4 轮只展示了一张详情卡，为什么第 5 轮依然有第二款？因为 `state.select()` 只更新 `selected`。以下用长度代替 SKU 哈希，展示第 4 轮结束时的状态。

```text
query       预算 22 至 30 元，有货，按价格从低到高
previous    第 1 款 3.6 米    第 2 款 3.9 米
latest      第 1 款 4.5 米    第 2 款 4.8 米
selected    上一批第 2 款，3.9 米

「最新一批第二款」
  └─ resolve() 识别批次和序号，positions = [2]
      └─ locate() → slots(state.latest(), [2])
          └─ latest.positions().get(1) → 4.8 米的 SkuReference
              └─ readReferences() 回查这条 SKU 的当前状态
                  └─ state.select() 只把 selected 改为 4.8 米
```

之前 `POSITION_START` 只能识别「最新」，后面的「一批」导致序号识别失败，整句话被当成款名发起新搜索，空结果覆盖了最新列表。现在查看和比较共用 `OLD_LIST`、`NEW_LIST`，也能识别「看看最新一批的第2款」。

- **跨批比较**时，`mixedComparison()` 分别读取每个序号前的批次词，按提问顺序取 `previous[0]` 和 `latest[1]`。同一批内比较时，两个序号可以共用开头的批次词。
- **未指定批次**时，如果上一批和最新一批的同一位置指向不同 SKU，就先追问。两批同一位置是相同 SKU 时可以直接查看。
- **明确指定批次但序号越界**时，例如最新一批只有两款却问「最新一批第三款」，系统提示核对序号。查看和比较都会回查实时资料，失效规格不会由其他 SKU 顶替。

可对照 [locate()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingContinuation.java#L108)、[mixedComparison()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingContinuation.java#L138) 和[跨批次回归测试](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java#L382)。

---

# 十四、场景十一：上一轮追问商品名称，本轮进行补答

这个场景非常重要，因为它正好解释你之前提出的疑问。

**为什么已经有了 `continueShopping()`，还需要保留 `answerNewOrLegacy()` 和 `ShoppingFollowUp.resolve()`？**

## 第一轮对话

假设用户新建一个会话，直接发送：

> 还是刚才那款鱼竿，给我3.6米的。

由于当前没有任何商品推荐状态：

```java
state = null;
```

进入：

```java
ShoppingContinuation.resolve(...)
```

没有可供操作的导购状态，也没有明确的卡片序号。

所以：

```java
continuation = null;
```

接下来加载历史：

```java
History {
    modelMessages = [],
    previousShopping = null,
    pendingTargetQuestion = null
}
```

进入：

```java
answerNewOrLegacy(...)
```

执行：

```java
ShoppingFollowUp.resolve(...)
```

由于提问中存在「还是刚才那款」，所以：

```java
ShoppingFollowUp {
    question = "还是刚才那款鱼竿，给我3.6米的",

    kind = SAME_PRODUCT,

    productId = null,

    priorCandidates = []
}
```

这时：

```java
followUp.usesHistory() = true;

followUp.needsProductTarget() = true;
```

这里有个容易误解的地方。

`usesHistory()` 的实现只是判断 `kind != NEW_SEARCH`。即使当前没有找到真实的历史商品，明确指代同款也会让它返回 `true`。

于是：

```java
category = null;

skuRequest = null;

skuPhrase = null;
```

直接进入：

```java
answerByIntent(...)
```

经过意图分析和 `searchProduct()` 后，由于无法定位用户指代的商品，返回：

```java
Answer.askProductTarget()
```

实际构建的是：

```java
Answer {
    bizType = "chat",

    text = "你指的是哪款商品？可以告诉我商品名称或型号。",

    bizData = "shopping:pending-target",

    errorCode = null,

    shoppingState = null
}
```

这也是你之前问过的 `PENDING_PRODUCT_TARGET` 的来源。

---

## 第二轮对话

> 用户：就叫鱼竿。

重新执行：

```java
answer()
```

因为第一轮只返回了商品名称追问，没有创建推荐列表，所以：

```java
state = null;

continuation = null;
```

此时执行：

```java
historyContext.load(message)
```

代码位置：[AiHistoryContext.java 第72行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/AiHistoryContext.java#L72)

### historyContext.load() 内部具体做了什么

首先查询最近完成的聊天记录。

```java
query.setUserId(current.getUserId());

query.setConversationId(current.getConversationId());

query.setMaxMessageId(current.getMessageId() - 1);

query.setStatus(
        AgentMessageStatusEnum.COMPLETE.getStatus()
);
```

当前代码最多读取最近10轮，再根据 Token 预算决定保留多少轮。

随后：

```java
List<Round> rounds =
        messages.findListByParam(query)
                .stream()
                .map(Round::from)
                .toList();
```

上一轮记录会被封装为：

```java
Round {
    question = "还是刚才那款鱼竿，给我3.6米的",

    answer = "你指的是哪款商品？可以告诉我商品名称或型号。",

    type = CHAT,

    ids = [],

    waitingForProductTarget = true
}
```

为什么这里的 `waitingForProductTarget` 为 `true`？

因为数据库上一轮的：

```java
message.getBizData()
```

正好等于：

```java
"shopping:pending-target"
```

然后执行：

```java
if (history.isEmpty()) {

    if (round.type() == UserIntentEnum.PRODUCT_SEARCH) {

        previousShopping = ...;

    } else if (round.waitingForProductTarget()) {

        pendingTargetQuestion = round.question();
    }
}
```

最终构建：

```java
History {
    modelMessages = [
        UserMessage("还是刚才那款鱼竿，给我3.6米的"),

        AssistantMessage(
            "你指的是哪款商品？可以告诉我商品名称或型号。"
        )
    ],

    previousShopping = null,

    pendingTargetQuestion =
        "还是刚才那款鱼竿，给我3.6米的"
}
```

这个对象里面保留了用户原来要求的3.6米。

---

## 第三步，ShoppingFollowUp.resolve() 补全问题

此时执行：

```java
ShoppingFollowUp.resolve(
        "就叫鱼竿",
        history
);
```

首先判断：

```java
if (history.pendingTargetQuestion() != null)
```

成立。

随后：

```java
String target =
        RequirementExtractor.targetReply("就叫鱼竿");
```

得到：

```java
target = "鱼竿";
```

再执行：

```java
RequirementExtractor.answerTargetQuestion(
        "鱼竿",
        "还是刚才那款鱼竿，给我3.6米的"
);
```

去掉之前无法确定的商品指代文字，合并后得到：

```java
question = "鱼竿，给我3.6米的";
```

最终：

```java
ShoppingFollowUp {
    question = "鱼竿，给我3.6米的",

    kind = TARGET_REPLY,

    productId = null,

    priorCandidates = []
}
```

因为：

```java
followUp.usesHistory() = true;
```

会跳过独立的目录预查询，直接进入：

```java
answerByIntent(...)
```

这里有一行非常重要的代码。

```java
switch (
    followUp.usesHistory()
        ? Intent.PRODUCT_SEARCH
        : result.intent()
)
```

即使 AI 将「就叫鱼竿」识别成普通聊天 `CHAT`，业务流程依然会进入商品查询。

最终由：

```java
RequirementExtractor.extract(...)
```

提取出：

```java
ShoppingRequirement {
    category = "鱼竿",

    measurements = [
        Measurement {
            dimension = LENGTH,
            value = 3600,
            comparison = EXACT
        }
    ]
}
```

长度统一换算为毫米。

最终只查询符合3.6米要求的鱼竿。

这正是你项目中[鱼竿补答回归测试](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/test/java/com/easymall/component/ChatResponseBoundaryTest.java#L1443)所覆盖的场景。

---

# 十五、场景十二：存在旧版商品聊天记录，但没有 ShoppingSessionState

这是保留旧版导购接续逻辑的另一个原因。

例如步骤20上线之前的会话，已经有商品聊天记录，但是数据库中的 `shopping_state` 为空。

## 用户对话

> 上一轮：帮我找鱼竿。  
> 当前轮：太贵了，换成20元以内的。

首先：

```java
state = null;

continuation = null;
```

因此加载历史。

```java
History {
    modelMessages = [...],

    previousShopping = ShoppingTurn {
        question = "帮我找鱼竿",

        productIds = ["ROD"]
    },

    pendingTargetQuestion = null
}
```

接着进入：

```java
ShoppingFollowUp.resolve(...)
```

判断：

```java
if (previous != null
        && RequirementExtractor.changesBudget(question))
```

成立。

从上一轮原话提取：

```java
category = "鱼竿";
```

将品类补入当前问题。

```java
ShoppingFollowUp {
    question = "鱼竿，太贵了，换成20元以内的",

    kind = PRICE_CHANGE,

    productId = null,

    priorCandidates = ["ROD"]
}
```

接下来进入：

```text
answerByIntent()
    ↓
analyzeIntent()
    ↓
searchProduct()
    ↓
RequirementExtractor.extract()
    ↓
searchByMode()
    ↓
商品和SKU校验
```

最终查询出符合要求的鱼竿。

不过，这条旧流程和步骤20的处理存在明显差异。

假设原始问题是：

> 帮我找2.7米、有货的鱼竿。

随后用户说：

> 太贵了，换成20元以内。

两种处理方式可能得到以下结果。

| 条件 | 旧版 ShoppingFollowUp | 新版 ShoppingContinuation |
|---|---|---|
| 商品品类 | 补充鱼竿 | 保留鱼竿 |
| 预算 | 20元 | 20元 |
| 2.7米限制 | 不自动保留 | 保留 |
| 有货限制 | 不自动保留 | 保留 |
| 上一轮具体SKU | 只有商品ID供参考 | 保留完整SKU引用 |
| 是否需要重新判断意图 | 需要调用意图模型 | 不需要 |
| 能否查看第二款 | 不具备可靠的SKU位置 | 可以 |

所以现在这两个流程确实存在部分功能重叠，但各自使用的上下文信息和处理能力不同。

---

# 十六、场景十三：上一轮找笔记本，本轮重新查询女装

## 用户对话

> 第一轮：帮我找5000元以内的笔记本。  
> 第二轮：帮我找XL码的女装。

第二轮读取到：

```java
state.query.requirement.category = "笔记本";

state.query.requirement.maxPrice = 5000;
```

进入：

```java
ShoppingContinuation.resolve(...)
```

内部有下面的判断。

```java
String oldCategory =
        state.query().requirement().category();

String newCategory =
        RequirementExtractor.knownCategory(text);

if (!same
        && oldCategory != null
        && newCategory != null
        && !oldCategory.equals(newCategory)) {

    return null;
}
```

当前：

```java
oldCategory = "笔记本";

newCategory = "女装";

same = false;
```

由于两个品类不同：

```java
continuation = null;
```

于是加载聊天历史。

```java
History {
    previousShopping = {
        question = "帮我找5000元以内的笔记本",
        productIds = ["DEV"]
    },

    pendingTargetQuestion = null,

    modelMessages = [...]
}
```

虽然历史记录里面有之前的笔记本信息，但 `ShoppingFollowUp.resolve()` 判断这次没有补答、同款、修改预算等接续措辞。

所以得到：

```java
ShoppingFollowUp {
    question = "帮我找XL码的女装",

    kind = NEW_SEARCH,

    productId = null,

    priorCandidates = []
}
```

后续重新提取女装需求。

```java
ShoppingRequirement {
    category = "女装",

    maxPrice = null,

    inStock = false,

    attributes = [
        Attribute("尺码", "xl", false)
    ]
}
```

之前的5000元笔记本预算不会自动传递过来。

最终生成新的导购状态。

```java
ShoppingSessionState {
    query = 女装的购物需求,

    latest = 女装推荐列表,

    previous = 原来的笔记本推荐列表,

    selected = null
}
```

这里有个细节，当前实现仍然可能保留上一批不同的商品列表，以便用户明确引用「上一批」。但新查询使用的是本轮自己的购物条件。

---

# 十七、场景十四：上一轮找商品，本轮查询订单或者普通聊天

## 情况一，查询订单

> 第一轮：帮我找女装。  
> 第二轮：我的订单有哪些？

进入：

```java
ShoppingContinuation.resolve(...)
```

其中有一个判断。

```java
if (OTHER_BUSINESS.matcher(text).find()) {
    return null;
}
```

该正则包含：

```text
订单、物流、退款、发票、售后、快递
```

所以：

```java
continuation = null;
```

接着通过：

```java
historyContext.load(...)
```

加载历史，再执行：

```java
ShoppingFollowUp.resolve(...)
```

得到：

```java
ShoppingFollowUp {
    question = "我的订单有哪些",
    kind = NEW_SEARCH,
    productId = null,
    priorCandidates = []
}
```

这里的 `NEW_SEARCH` 只是说明没有匹配旧版导购接续规则，并不代表最终一定是商品搜索。

后续分类和 SKU 提取均为空，进入：

```java
answerByIntent(...)
```

假设模型识别得到：

```java
IntentResult {
    intent = QUERY_ORDER,

    data = null,

    orderId = null,

    orderItemId = null,

    payOrderId = null,

    shopping = null
}
```

随后执行：

```java
queryOrder(message, result.target());
```

根据当前用户查询订单，返回对应卡片或参数提示。

本轮没有新的购物状态，因此保留之前的女装导购状态。

## 情况二，普通聊天

> 用户：你是谁？

同样会先经过接续判断。

当目录也无法给出确定答案，且模型识别为 `CHAT` 时，调用：

```java
chat(message, execution, history, sendChunk);
```

接着：

```text
查询FAQ向量知识库
    ↓
拼接近期聊天历史
    ↓
拼接用户当前问题
    ↓
streamReply()
    ↓
大模型流式返回正文
    ↓
Answer.chat()
```

普通聊天不会覆盖之前保存的导购状态。

---

<a id="rerun-shopping"></a>

# 十八、重点理解 rerunShopping() 到底会如何重新检索

很多时候你可能以为进入 `continueShopping()` 之后，就一定要再次查询向量数据库。

实际代码中还有多个分支。

```mermaid
flowchart TD
    A["rerunShopping()"] --> B["effectiveRequirement()"]
    B --> C{"是否保留了目录查询 phrase"}

    C -->|"是"| D["matchCatalogPhrase()"]
    C -->|"否"| E{"是否锁定了 referencedProductId"}

    E -->|"是"| F["直接查询指定商品的SKU"]
    E -->|"否"| S{"categoryOnly 是否为 true"}
    S -->|"是"| T["browseCatalog() 按分类取商品"]
    T --> U{"目录中有这个分类吗"}
    U -->|"有，含暂无可售商品"| J["返回商品卡片，可为空列表"]
    U -->|"没有"| K["searchByMode()"]
    S -->|"否"| G{"是否有 attributes 属性条件"}

    G -->|"有"| H["browseCatalogSkus()"]
    H --> I{"是否获得确定结果"}
    I -->|"有"| J
    I -->|"没有"| K

    G -->|"没有"| K

    K --> L{"检索模式"}
    L --> M["vector"]
    L --> N["hybrid"]

    M --> O{"是否满足目录补查条件"}
    N --> O

    O -->|"需要补查"| P["continuationCandidateIds()"]
    O -->|"无需补查"| J

    P --> Q["重新校验SKU和偏好依据"]
    Q --> J

    D --> J
    F --> J
```

## 为什么清空属性后，有时查分类，有时还要召回

先检查 `phrase` 和 `referencedProductId`。这两个分支都能直接给出结果，包含空列表。只有两个字段都为空，才会执行下面的判断。

```java
boolean categoryOnly = requirement.category() != null
        && requirement.equals(ShoppingRequirement.forCategory(requirement.category()));
```

`requirement` 取自 `updated.effectiveRequirement()`，已经合并相对价格、重量等限制。`forCategory("女装")` 创建一份只指定女装的标准需求，`equals()` 会比较整个记录的字段。因此只看 `attributes.isEmpty()` 无法判断能否直接查分类。

| 合并后的需求 | 为什么选择这条路径 | 首先调用 |
|---|---|---|
| 鲫鱼竿，已取消长度，20 元以内且有货 | 目录仍保存商品词「鲫鱼竿」 | `matchCatalogPhrase()` |
| 女装，取消颜色后还要 L 码 | `attributes` 里还有尺码 | `browseCatalogSkus()` |
| 女装，已取消最后一个筛选条件 | `categoryOnly = true` | `browseCatalog()` |
| 女装，取消尺码后仍要求有货，且没有其他规格 | 仍有库存限制，`categoryOnly = false` | `searchByMode()` |

`browseCatalog()` 返回的两种结果也要区分。`Optional.empty()` 表示目录未识别出分类，可以继续召回。`Optional.of(空商品卡片回答)` 表示分类存在但当前没有可展示的商品，此时保留空结果。纯分类路径和首次按分类查询共用候选数量上限、发布状态与 SKU 校验规则。

## 其他常见追问

| 用户追问 | 主要查询方法 |
|---|---|
| 刚才那款床垫预算改到899元 | `matchCatalogPhrase()`，前提是已保存长规格条件 |
| 还是刚才那款笔记本，给我32GB的 | 指定商品ID查询 SKU |
| 尺码改成XL、尺码改为L | 未锁定商品且没有目录片段时，优先 `browseCatalogSkus()` |
| 预算改到4500元 | 根据已有条件选择查询方式，普通需求进入 `searchByMode()` |
| 再便宜一点 | 刷新参照价格后重新检索 |
| 换成轻的 | 刷新参照重量后重新检索 |
| 按原条件重新找 | 复用已生效的购物条件重新检索 |

对于普通重新检索，如果没有符合条件的商品，并且存在已知品类以及相应硬条件，还可能调用：

```java
productFacts.continuationCandidateIds(
        requirement.category()
);
```

从真实目录补充商品候选。

这是为了改善步骤17中出现的情况，例如向量检索只找到了原来那台昂贵的笔记本，导致降低预算之后无法找到其他合适型号。

---

# 十九、最后一步：为什么还要 publishShoppingResult()

无论经过哪一条回答路径，最终都需要处理本轮是否要更新导购状态。

代码位置：[ChatComponent.java 第206行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L206)

```java
private static Answer publishShoppingResult(
        Answer answer,
        Integer messageId,
        ShoppingSessionState prior,
        boolean continuingTopic) {

    var state = answer.shoppingState();

    return state == null
            || state.latest().messageId() != null
            ? answer
            : answer.withState(
                    state.publish(
                            messageId,
                            prior,
                            continuingTopic
                    )
            );
}
```

这里分三种情况。

## 第一种，没有产生导购状态

例如：

```text
普通聊天
查询订单
商品比较
要求用户澄清
```

此时：

```java
answer.shoppingState() == null
```

直接返回，不修改数据库原有的导购状态。

## 第二种，查看已经存在的推荐商品

例如：

> 看看第二款。

因为原推荐列表已经有消息ID。

```java
state.latest().messageId() != null
```

所以不重新生成列表版本。

仅保留 `state.select()` 更新后的选中商品信息。

## 第三种，生成了新的推荐列表

例如：

```text
首次查找商品
修改预算重新搜索
修改商品规格
重新查询其他分类
```

这时 `productAnswer()` 创建的初始状态中：

```java
state.latest().messageId() == null
```

于是执行：

```java
state.publish(
        messageId,
        prior,
        continuingTopic
);
```

它主要完成三件事。

1. 设置当前推荐列表对应的消息ID。
2. 保留前一批不同的有效推荐列表，避免相同列表重复占用历史位置。
3. 判断之前选中的 SKU 是否还应保留。

如果继续原来的导购，并且之前选中的 SKU 仍存在于新列表中，可以保留选中状态。

如果重新开始商品查询，或者选中的 SKU 已经被筛掉，则清空选择。

还可以用三组实测对话区分「空商品列表」和「没有新列表」。

| 场景 | 对会话状态的影响 |
|---|---|
| `test20` 降价后没有合格 SKU | 保存新预算，`latest.positions` 为空，仍能继续取消长度。后续查看「最新一批第一款」时，不能借用上一批的第一款 |
| `test21` 查看上一批第二款 | 只改变 `selected`，两批序号保持原样。比较或澄清时也不会生成新列表 |
| `test22` 取消最后一个尺码条件 | 用分类查询结果发布新的 `latest`，原来的 3XL 列表可作为 `previous` 回看 |

---

## 最终保存到数据库

`ChatComponent.answer()` 返回 `Answer` 之后，执行服务会调用：

```java
AiExecutionService.complete(message, answer);
```

然后由：

```java
AiConversationService.finish(...)
```

负责持久化。

代码位置：[AiConversationService.java 第302行](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/service/AiConversationService.java#L302)

```java
if (status == AgentMessageStatusEnum.COMPLETE
        && shoppingState != null) {

    conversations.saveShoppingState(
            message.getUserId(),
            message.getConversationId(),
            message.getMessageId(),
            encodeShoppingState(shoppingState)
    );
}
```

只有消息成功完成、仍属于当前活动消息，并且产生了需要保存的状态，才会写回数据库。

这样可以避免已经取消或者超时的消息覆盖正确的导购状态。

---

# 二十、最后用一张表总结所有常见对话的执行路径

假设当前已经存在一批有效的商品推荐。

| 上一轮情况 | 当前用户消息 | continuation | ShoppingFollowUp | 最终处理 |
|---|---|---|---|---|
| 新会话 | 帮我找女装 | null | NEW_SEARCH | 分类目录查询 |
| 新会话 | 我要XL码的女装 | null | NEW_SEARCH | SKU目录查询 |
| 新会话 | 适合写Java的笔记本 | null | NEW_SEARCH | 意图识别及商品召回 |
| 新会话 | 看看第二款 | CLARIFY | 不执行 | 提示先获取推荐 |
| 已推荐商品 | 看看第二款 | VIEW | 不执行 | 精确查询历史SKU |
| 已推荐商品 | 比较第一款和第二款 | COMPARE | 不执行 | 刷新两款SKU并比较 |
| 已推荐商品 | 预算改到4500元 | EDIT | 不执行旧版解析 | 合并条件重新检索 |
| 已推荐多款，未选中 | 再便宜一点 | EDIT | 不执行 | 追问参照款 |
| 已选中第二款 | 再便宜一点 | EDIT | 不执行旧版解析 | 查询参照价格并筛选 |
| 已选中第二款 | 换成轻的 | EDIT | 不执行旧版解析 | 查询参照重量并筛选 |
| 已推荐商品 | 取消品牌限制 | EDIT | 不执行旧版解析 | 清除品牌条件 |
| 2.7 米鲫鱼竿降到 20 元后查空 | 取消长度限制 | EDIT | 不执行旧版解析 | 同步清除旧长度，保留商品词、预算和库存 |
| 女装已取消颜色，仅剩 3XL | 取消尺码限制 | EDIT | 不执行旧版解析 | 恢复纯分类查询 `browseCatalog()` |
| 已推荐女装 | 尺码改为L | EDIT | 不执行旧版解析 | 保留女装分类并按尺码查询 |
| 已推荐唯一商品 | 还是刚才那款，给我32GB的 | EDIT | 不执行旧版解析 | 锁定商品ID查询规格 |
| 已推荐床垫 | 预算改到850元 | EDIT | 不执行旧版解析 | 保留长属性和尺寸 |
| 已推荐笔记本 | 帮我找女装 | null | NEW_SEARCH | 重新建立购物需求 |
| 两批结果序号有歧义 | 看看第二款 | CLARIFY | 不执行 | 询问哪一批 |
| 两批结果 | 看看上一批第二款 | VIEW | 不执行 | 查询 previous 指定SKU |
| 刚看过上一批第二款 | 最新一批第二款 | VIEW | 不执行 | 读取 `latest` 第二位，更新选中项 |
| 两批结果 | 比较上一批第一款和最新一批第二款 | COMPARE | 不执行 | 分别定位两批 SKU，按提问顺序比较 |
| 上一轮追问商品名称 | 就叫鱼竿 | null | TARGET_REPLY | 合并原问题和商品名称 |
| 旧会话没有结构化状态 | 还是刚才那款 | null | SAME_PRODUCT | 通过历史商品ID定位 |
| 旧会话没有结构化状态 | 太贵了，换成20元以内 | null | PRICE_CHANGE | 补充历史品类和候选ID |
| 上一轮查询商品 | 我的订单 | null | NEW_SEARCH | 意图识别后查询订单 |
| 上一轮查询商品 | 你是谁 | null | NEW_SEARCH | 意图识别后普通聊天 |

这里的“不执行旧版解析”表示不会调用 `ShoppingFollowUp.resolve()`。部分重新检索流程仍会手动构建 `ShoppingFollowUp` 对象，用来传递检索参数。

---

# 二十一、你最应该理解的几个核心区别

## 1. ShoppingSessionState 和 History 的区别

| 对比项 | ShoppingSessionState | History |
|---|---|---|
| 数据来源 | `ai_conversation.shopping_state` | 历史聊天消息 |
| 保存内容 | 结构化购物需求、推荐列表、选中SKU | 历史问答、业务ID、待补答问题 |
| 是否保存完整购物条件 | 是 | 没有单独结构化保存 |
| 是否保存SKU顺序 | 是 | 否 |
| 是否受模型Token预算影响 | 否 | 是 |
| 是否允许跨普通聊天继续导购 | 可以 | 旧版接续只关注最近有效一轮 |
| 主要用途 | 连续导购 | 普通对话和旧版接续 |

## 2. ShoppingContinuation 和 ShoppingFollowUp 的区别

| 对比项 | ShoppingContinuation | ShoppingFollowUp |
|---|---|---|
| 信息来源 | 本轮原话和结构化导购状态 | 本轮原话和聊天历史 |
| 执行顺序 | 优先执行 | 前者返回null后执行 |
| 查看第二款 | 支持 | 无可靠SKU顺序 |
| 比较商品 | 支持 | 不负责 |
| 修改预算 | 支持完整条件合并 | 通过历史品类补充问题 |
| 修改商品规格 | 支持 | 支持部分同款接续 |
| 补答商品名称 | 不专门处理 | TARGET_REPLY |
| 是否需要调用意图模型 | 直接处理时不需要 | 历史接续仍会调用 |

## 3. ShoppingRequirement 和 RequirementPatch 的区别

举一个最简单的例子。

上一轮：

> 帮我找5000元以内、有货、适合写Java的笔记本。

```java
ShoppingRequirement {
    category = "笔记本",
    maxPrice = 5000,
    inStock = true,
    purpose = "java"
}
```

本轮：

> 预算改到4500元。

```java
RequirementPatch {
    mode = REPLACE,
    values = {
        maxPrice = 4500
    }
}
```

执行：

```java
patch.apply(oldQuery, null);
```

得到新的完整需求。

```java
ShoppingRequirement {
    category = "笔记本",
    maxPrice = 4500,
    inStock = true,
    purpose = "java"
}
```

可以直接记住：

- `ShoppingRequirement` 表示用户完整的购物要求。
- `RequirementPatch` 表示用户本轮希望修改的条件。
- `ShoppingSessionState` 表示整个会话当前保存的导购信息。
- `ShoppingContinuation` 表示用户本轮希望进行的导购动作。
- `ShoppingContext` 将本轮执行需要的上下文统一封装起来。

---

# 二十二、建议你按照这个顺序阅读源码

如果你现在准备自己在 IDEA 里面打断点调试，我建议按照下面的顺序阅读。

| 顺序 | 类和方法 | 重点观察 |
|---|---|---|
| 1 | [ChatComponent.answer()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L126) | 整个业务入口 |
| 2 | [loadShoppingContext()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L153) | state、continuation、history |
| 3 | [ShoppingSessionState](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingSessionState.java) | 保存了哪些历史导购信息 |
| 4 | [ShoppingContinuation.resolve()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingContinuation.java#L50) | 判断本轮接续动作 |
| 5 | [continueShopping()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L216) | 四种继续导购分支 |
| 6 | [continueSearch()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L239) | 修改条件和确定参照款 |
| 7 | [RequirementPatch.read()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/RequirementPatch.java#L36)、[apply()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/RequirementPatch.java#L103) | 合并结构化条件，同步目录片段 |
| 8 | [rerunShopping()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L300) | 如何重新检索 |
| 9 | [AiHistoryContext.load()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/AiHistoryContext.java#L72) | 历史聊天记录的处理 |
| 10 | [answerNewOrLegacy()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L176) | 新查询和旧版接续入口 |
| 11 | [ShoppingFollowUp.resolve()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/shopping/ShoppingFollowUp.java#L27) | 历史补答、同款和预算 |
| 12 | [browseRequestedCatalog()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L424) | 分类、SKU和长属性查询 |
| 13 | [answerByIntent()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L376) | AI意图判断 |
| 14 | [searchProduct()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L600) | 完整购物需求提取 |
| 15 | [searchByMode()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L631) | vector和hybrid检索 |
| 16 | [ProductFactService.readSkuFacts()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/service/ProductFactService.java#L113) | 商品和SKU最终校验 |
| 17 | [publishShoppingResult()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/component/ChatComponent.java#L206) | 更新导购状态 |
| 18 | [AiConversationService.finish()](D:/java/java24/wokspach-teach/easymall-java/easymall-web/src/main/java/com/easymall/service/AiConversationService.java#L302) | 数据库持久化 |

最后，你可以把整个 `answer()` 方法的业务逻辑概括成下面这几个判断。

```text
用户发送消息
    ↓
之前有没有保存过导购状态？
    ↓
本轮能否确定是在操作已有推荐结果？
    ├─ 能 → 查看或比较 → 按批次和序号回查 SKU
    │       修改条件   → 同步更新结构化需求和目录片段
    │                    └─ 按剩余条件选择查询路径，纯分类优先查分类目录
    │       需要澄清   → 保留当前导购状态并追问
    │
    └─ 不能 → 加载聊天历史
                  ↓
              是否需要补答商品名称或沿用旧导购？
                  ├─ 是 → 整理历史信息后进入商品搜索
                  │
                  └─ 否 → 尝试独立的分类和SKU目录查询
                              ↓
                          目录是否能确定答案？
                              ├─ 能 → 直接返回
                              └─ 不能 → AI意图识别
                                            ↓
                                   商品、订单、聊天等处理
    ↓
生成最终Answer
    ↓
根据本轮结果决定是否更新导购状态
    ↓
保存到数据库，等待下一轮消息
```

**步骤20最核心的改进，就是让系统能够保存并继续操作一份结构化、可重新执行的购物需求。** 用户不需要每次重新描述所有的预算、用途、规格和库存条件，只需要表达这一轮希望查看什么、比较什么或者修改什么。

当然，目前接续动作主要依赖代码规则，仍然可能遇到某些自然语言表达没有命中规则、进入旧版流程的情况，并不能保证所有口语表达都能正确接续。以上是按照当前源码和已有测试案例进行的流程梳理，本次没有修改代码或数据库。
