package com.easymall.component;

import com.easymall.component.faq.FaqAnswerService;
import com.easymall.service.*;
import com.easymall.component.shopping.ComparisonResult;
import com.easymall.component.shopping.RequirementExtractor;
import com.easymall.component.shopping.RequirementExtractor.ProposedFields;
import com.easymall.component.shopping.RequirementPatch;
import com.easymall.component.shopping.ShoppingContinuation;
import com.easymall.component.shopping.ShoppingFollowUp;
import com.easymall.component.shopping.ShoppingRequirement;
import com.easymall.component.shopping.ShoppingSessionState;
import com.easymall.component.shopping.ShoppingSessionState.Query;
import com.easymall.component.shopping.ShoppingSessionState.ReferenceFact;
import com.easymall.component.shopping.ShoppingSessionState.SkuReference;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.configuration.AiStreamCancellation;
import com.easymall.configuration.ShoppingSearchProperties;
import com.easymall.configuration.ShoppingSearchProperties.RetrievalMode;
import com.easymall.entity.constants.Constants;
import com.easymall.entity.dto.OrderToolTarget;
import com.easymall.entity.dto.ToolResult;
import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mcp.McpReadClient;
import com.easymall.mcp.ReadModels.OrderSummary;
import org.springframework.beans.factory.annotation.Autowired;
import com.easymall.service.AiStageRunner.Phase;
import com.easymall.service.AiTaskRegistry.Execution;
import com.easymall.service.ProductFactService.ProductMatch;
import com.easymall.service.ProductFactService.RecommendationResult;
import com.easymall.task.RagDataTask;
import com.easymall.utils.DateUtil;
import com.easymall.utils.JsonUtils;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import com.easymall.observation.AiTrace;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.converter.MarkdownCodeBlockCleaner;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 组织一次 AI 回答的业务流程，根据意图选择商品搜索、订单查询、操作指引或普通对话。
 * 每个耗时步骤交给阶段执行器管理取消与超时，最终将响应内容交给 AiExecutionService 落库。
 */
@Component
@Slf4j
public class ChatComponent {
    private static final ObjectMapper MODEL_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final MarkdownCodeBlockCleaner MODEL_JSON_CLEANER = new MarkdownCodeBlockCleaner();
    private static final TypeReference<JsonNode> INTENT_JSON = new TypeReference<>() {};
    private static final TypeReference<List<ProductCandidate>> PRODUCT_CANDIDATES = new TypeReference<>() {};
    private static final int RECOMMENDATION_LIMIT = 5;

    // 退货、退款既可以是政策主题，也可以是订单动作。只用明确的语义线索纠正模型误判，
    // 不依赖商品名、天数、引用编号或某一句测试原话。支持“退货期限”和“几天内能退货”两种语序。
    private static final Pattern RETURN_POLICY = Pattern.compile(
            "(?:退货|退款|退换货?|换货|售后)(?:申请)?(?:的)?(?:期限|时限|有效期|政策|规则|规定|条件|要求|标准|范围|时间限制)"
            + "|(?:几天|多少天|多久|能不能|能否|可以|是否支持|支持不支持).{0,10}(?:退货|退款|退换|换货)"
            + "|(?:退货|退款|退换|换货).{0,6}(?:几天内|多少天内|多久以内|(?:什么|哪些)条件)");
    // “快过退货期限了，帮我申请退款”同时包含政策名和办理请求，应保留真实的订单操作指引。
    private static final Pattern RETURN_ACTION = Pattern.compile(
            "(?:帮我|替我|给我|我要|我想要?|现在就|直接)(?:提交|发起|申请|办理|操作)?(?:退款|退货|退换货)"
            + "(?!的?(?:期限|政策|条件|规则)|.{0,6}(?:什么|哪些)条件)"
            + "|(?:怎么|如何|哪里|在哪)(?:提交|发起|申请|办理)(?:退货|退款)"
            + "|(?:申请|办理)(?:退款|退货)[，,。]?(?:应该)?(?:去哪里|在哪|怎么操作)");
    // 已经提交后的个人进度只能从本人订单核对，不能用知识库的通用时效替代。
    private static final Pattern REFUND_PROGRESS = Pattern.compile(
            "退款(?:的)?(?:进度|状态|到哪|到账了吗|到账了没|成功了吗|怎么还没到|还没到)"
            + "|(?:我的|这笔|这单|查一下|查查).{0,8}退款.{0,10}(?:到账|到帐|退回|处理完)");
    // 个人订单进度需要实时数据。精确问法入口和意图兜底共用此判断，避免把本人查询交给静态知识库。
    private static final Pattern PERSONAL_ORDER = Pattern.compile(
            "我的订单|这笔订单|我的快递|我的物流|订单号|快递到哪|发货了吗|发货了没");
    // 覆盖编号标签、单笔指代、紧随“订单”的短编号，以及单独粘贴的长数字或字母数字混合编号。
    // 普通的“最近15天的订单”没有这些特征，仍按当前登录用户查询列表。
    private static final Pattern SINGLE_ORDER_HINT = Pattern.compile(
            "(?:订单(?:明细)?|支付单|交易单|明细单)(?:编号|号)|订单详情"
                    + "|[这那上下一]一?(?:笔|个|张)订单|[这那]一?单"
                    + "|订单\\s*[:#]?\\s*[a-zA-Z0-9]|[a-zA-Z][0-9]|[0-9][a-zA-Z]|[0-9]{6,}");

    @Resource
    private AiHistoryContext historyContext;
    @Resource
    private AiConversationService aiConversationService;
    @Resource
    private AiStageRunner stages;
    @Resource
    private AiExecutionProperties limits;
    @Resource
    private ChatClient chatClient;
    @Lazy
    @Resource
    private VectorStore vectorStore;
    @Resource
    private RagDataTask ragDataTask;
    @Resource
    private ProductFactService productFacts;
    @Resource
    private ProductSearchService productSearchService;
    @Resource
    private ShoppingSearchProperties shoppingSearchProperties;
    @Resource
    private OrderInfoService orderInfoService;
    @Resource
    private McpReadService mcpReadService;
    // 仅在显式启用远程客户端时存在。是否启用由服务配置决定，模型无权选择调用路径。
    @Autowired(required = false)
    private McpReadClient mcpReadClient;
    // 仅在本地取消开关打开时注入。聊天分支只能创建卡片，无权执行已确认动作。
    @Autowired(required = false)
    private com.easymall.service.OrderCancellationService orderCancellationService;
    /** 只有启用明细退款时才注入。模型和聊天文本都不能调用资金执行接口。 */
    @Autowired(required = false)
    private com.easymall.service.OrderRefundService orderRefundService;
    /** 只在收货开关开启时接入提案，模型返回 CONFIRM_RECEIPT 仍只能提供普通操作指引。 */
    @Autowired(required = false)
    private OrderReceiptService orderReceiptService;

    /** 独立开关。模型识别的 PRODUCT_REVIEW 仍然只能给操作指引，不能代表用户发表。 */
    @Autowired(required = false)
    private OrderReviewService orderReviewService;
    @Resource
    private PromptVersionService promptVersionService;
    @Resource
    private FaqAnswerService faqAnswerService;
    @Value("${security.logging.model-summary:false}")
    private boolean modelLogSummary;

    /**
     * 明确的分类浏览和能从目录确认的短规格问法直接读取商城目录，其他请求根据结构化意图选择回答分支。
     * 每个耗时阶段由执行器检查持久化状态和剩余时间。
     *
     * @param message 已保存的用户消息
     * @param execution 本次执行的取消句柄
     * @param sendChunk 普通问答的正文分片回调
     * @return 完整回答，消息已取消时为空
     */
    public Mono<Answer> answer(AgentMessage message, Execution execution, Consumer<String> sendChunk) {
        // 按本轮完整原话分流。否定、指定金额、拆件或编号错误时直接说明原因，避免模型再次判为
        // REFUND 并引导用户点击退款。此处只生成普通聊天回复，即使关闭退款功能也不会误导用户。
        var refund = OrderRefundService.resolve(message.getUserMessage());
        if (refund.clarification() != null) {
            return Mono.just(Answer.chat(refund.clarification()));
        }
        // 只有明确的办理请求且功能已启用才查询本人订单。此处最多创建待确认卡，
        // 实际退款仍须用户点击确认。政策、教程和进度问题继续走下面的问答分流。
        if (orderRefundService != null && refund.target() != null) {
            return stages.blocking(message, execution, Phase.QUERY, () -> {
                execution.requireCaller(message.getUserId(), message.getMessageId());
                try {
                    var card = orderRefundService.prepare(message, refund.target());
                    return Answer.card(UserIntentEnum.REFUND_PROPOSAL, List.of(card), List.of());
                } catch (com.easymall.exception.BusinessException rejected) {
                    return guidance("ACTION_UNAVAILABLE", rejected.getMessage());
                }
            });
        }
        // 收货只识别本轮整句命令。即便用户直接输入“确认收货”，也只能查看候选或创建待确认卡，
        // 不能提交历史卡片。读取订单之前必须核验本轮任务身份，避免从提示词获取用户信息。
        if (OrderReceiptService.declined(message.getUserMessage())) {
            return Mono.just(Answer.chat("好的，本次不会为你确认收货。"));
        }
        // 解析收货请求
        var receipt = OrderReceiptService.parse(message.getUserMessage());
        // 只有明确的办理请求且功能已启用才查询本人订单。此处最多创建待确认卡，
        // 实际收货仍须用户点击确认。政策、教程和进度问题继续走下面的问答分流。
        if (orderReceiptService != null && receipt != null) {
            // 开始执行，核验任务身份
            // 并设置时间限制为10秒，若超出10秒则为超时
            return stages.blocking(message, execution, Phase.QUERY, () -> {
                // 核验任务身份
                execution.requireCaller(message.getUserId(), message.getMessageId());
                try {
                    // 开始执行获取待收货订单
                    var card = orderReceiptService.prepare(message, receipt);
                    // 返回待确认卡
                    return Answer.card(UserIntentEnum.RECEIPT_PROPOSAL, List.of(card), List.of());
                } catch (com.easymall.exception.BusinessException rejected) {
                    return guidance("ACTION_UNAVAILABLE", rejected.getMessage());
                }
            });
        }
        // 只有明确的写评价请求才进入本人购买明细查询。此阶段只展示候选，连待确认动作也不会创建。
        var review = OrderReviewService.parse(message.getUserMessage());
        if (orderReviewService != null && review != null) {
            return stages.blocking(message, execution, Phase.QUERY, () -> {
                // 核验任务身份
                execution.requireCaller(message.getUserId(), message.getMessageId());
                try {
                    // 准备写评价的卡片
                    var card = orderReviewService.prepare(message, review);
                    // 返回确认卡片
                    return Answer.card(UserIntentEnum.REVIEW_PROPOSAL, List.of(card), List.of());
                } catch (com.easymall.exception.BusinessException rejected) {
                    return guidance("ACTION_UNAVAILABLE", rejected.getMessage());
                }
            });
        }
        // 入口先判断本轮是否在操作已经展示的商品。像「第二款」只有结合会话状态才能确定要操作的 SKU。
        // 状态读取、追问解析和按需加载历史共用 QUERY 阶段，受查询超时配置与本轮取消信号约束。
        return stages.blocking(message, execution, Phase.QUERY, () -> loadShoppingContext(message))
                .flatMap(context -> {
                    //如果本轮识别出接续动作，代表此对话为接着上一轮
                    if (context.continuation() != null) {
                        // 已识别为查看、比较、调整或需要澄清的导购追问，直接使用对应的业务分支。
                        // 继续导购
                        return continueShopping(message, execution, context.state(), context.continuation())
                                .map(answer -> publishShoppingResult(answer, message.getMessageId(), context.state(), true));
                    }
                    // 其他问法仍使用原有目录优先、意图识别和历史目标补答的处理顺序。
                    return answerNewOrLegacy(message, execution, sendChunk, context.history(), context.state());
                });
    }

    /**
     * 读取处理本轮消息需要的上下文。先从当前会话读取结构化导购状态，
     * 再用用户本轮原话判断能否接续这份状态。
     *
     * <p>以「看看第二款」为例，解析器根据会话中保存的展示顺序得到商品 ID 和 SKU 哈希，
     * 后续由查看分支回查当前的价格和库存。如果序号有歧义，解析器会给出澄清动作。</p>
     *
     * @param message 已受理的当前消息，包含用户 ID、会话 ID、消息 ID 以及本轮原话
     * @return 导购状态、追问解析结果，以及普通回答或旧流程需要的历史
     */
    private ShoppingContext loadShoppingContext(AgentMessage message) {
        // 按当前用户、会话和活动消息读取已提交的导购状态。第一次导购时这个值可以为空。
        var state = aiConversationService.loadShoppingState(message);
        // 将本轮原话与该会话展示过的商品关联起来。序号、预算调整等问法需要用到这份状态。
        // 识别用户是否正在操作当前会话的推荐结果
        var continuation = ShoppingContinuation.resolve(message.getUserMessage(), state);
        // 未命中接续规则时才加载聊天历史，供普通意图识别与旧版的商品目标补答使用。
        return new ShoppingContext(state, continuation, continuation == null ? historyContext.load(message) : null);
    }

    /**
     * 回答入口内部使用的本轮上下文。把读取结果和解析结果一起交给后续分支。
     * 这个 record 的生命周期限于本次回答。跨轮保存的数据由 {@link ShoppingSessionState} 承载。
     *
     * @param state 当前会话保存的结构化导购状态，包括已生效的条件、卡片顺序和选中的 SKU。首次导购时可以为空
     * @param continuation 本轮识别出的接续动作，例如查看第二款、修改预算或澄清引用。独立问句或未命中规则时为空
     * @param history 普通回答和旧版导购接续所需的历史上下文。已经识别出接续动作时跳过历史加载，此字段为空
     */
    private record ShoppingContext(ShoppingSessionState state, ShoppingContinuation continuation, AiHistoryContext.History history) {}

    /**
     * 首次找商品或补答旧版追问。普通文本及订单回答不会触碰会话的导购需求。
     */
    private Mono<Answer> answerNewOrLegacy(AgentMessage message, Execution execution, Consumer<String> sendChunk,
                                           AiHistoryContext.History history, ShoppingSessionState prior) {
        //根据用户本轮原话和近期会话，查询上一次会话的内容
        var followUp = ShoppingFollowUp.resolve(message.getUserMessage(), history);
        // 解析用户本轮原话，获取分类、规格条件、可提交给目录的候选分界和条件的词
        String question = followUp.question();
        // 获取分类、规格条件、可提交给目录的候选分界和条件的词，如果使用了历史则为空
        String category = followUp.usesHistory() ? null : RequirementExtractor.catalogBrowseName(question);
        // 获取可提交给目录的候选分界和条件的词，如果使用了历史则为空
        var skuRequest = followUp.usesHistory() ? null : RequirementExtractor.catalogSkuRequest(question);
        // 获取可提交给目录的候选分界和条件的词，如果使用了历史则为空
        var skuPhrase = followUp.usesHistory() ? null : RequirementExtractor.catalogSkuPhrase(question);
        Mono<Answer> reply = category == null && skuRequest == null && skuPhrase == null
                // 如果从此对话没有查到分类、规格条件、可提交给目录的候选分界和条件的词,就根据
                ? answerByIntent(message, execution, sendChunk, history.modelMessages(), followUp)
                // 否则直接根据所截取的所有条件开始查询具体的商品，并设置如果查询超过10秒就算作超时
                : stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED",
                                () -> browseRequestedCatalog(category, skuRequest, skuPhrase, question)))
                        // 如果根据所有的条件查询后的result不为null,则直接返回结果
                        .flatMap(result -> result.map(Mono::just).orElseGet(() ->
                                // 如果查询结果为null，则直接开始分析意图然后查询
                                answerByIntent(message, execution, sendChunk, history.modelMessages(), followUp)));

        // 返回结果并发布购物结果
        return reply.map(answer -> publishShoppingResult(answer, message.getMessageId(), prior, followUp.usesHistory()));
    }

    /**
     * 只有新推荐列表才创建新版本。选择历史 SKU 和比较两款不会改变原卡片的序号。
     */
    private static Answer publishShoppingResult(Answer answer, Integer messageId, ShoppingSessionState prior, boolean continuingTopic) {
        var state = answer.shoppingState();
        return state == null || state.latest().messageId() != null ? answer : answer.withState(state.publish(messageId, prior, continuingTopic));
    }

    /**
     * 继续导购
     * 根据会话状态继续浏览。接续动作可能包含商品序号，需要解析成引用后再查询。
     * 序号已解析成 SKU 引用后再查当前商品状态。任何引用失效时先回应失效，避免误用另一个规格。
     */
    private Mono<Answer> continueShopping(AgentMessage message, Execution execution, ShoppingSessionState state, ShoppingContinuation continuation) {
        return switch (continuation.kind()) {
            case CLARIFY -> Mono.just(Answer.chat(continuation.clarification()));
            case EDIT -> continueSearch(message, execution, state, continuation);
            case VIEW, COMPARE -> stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED", () -> {
                var references = continuation.references();
                var fresh = productFacts.readReferences(references, ragDataTask::publishedProductReferences);
                if (references.stream().anyMatch(reference -> !fresh.containsKey(reference))) {
                    return staleShoppingReference(continuation.kind() == ShoppingContinuation.Kind.COMPARE);
                }
                if (continuation.kind() == ShoppingContinuation.Kind.VIEW) {
                    var selected = references.getFirst();
                    return productAnswer(List.of(fresh.get(selected))).withState(state.select(selected));
                }
                var items = references.stream().map(reference -> ComparisonResult.Item.from(fresh.get(reference))).toList();
                return Answer.card(UserIntentEnum.PRODUCT_COMPARISON, List.of(new ComparisonResult(items)), List.of());
            }));
        };
    }

    /**
     * 合并显式条件后重跑检索。参照价与重量在独立的查询阶段刷新，原有预算和用途仍在状态中。
     */
    private Mono<Answer> continueSearch(AgentMessage message, Execution execution, ShoppingSessionState state,
                                        ShoppingContinuation continuation) {
        var patch = RequirementPatch.read(continuation.text(), state.query());
        // 「太贵了，改成 25 元以内」属于绝对预算更新。「再便宜一点」才需要查参照价。
        boolean relativePrice = continuation.cheaper() && !patch.values().hasPriceConstraint();
        boolean relativeWeight = continuation.lighter();
        SkuReference reference = continuation.referenceForRelative(state);
        // 如果有相对价格或相对重量，则需要一个参照款
        if ((relativePrice || relativeWeight) && reference == null) {
            return Mono.just(Answer.chat("你想和哪一款比较？请先告诉我是最新一批的第几款，或先选中一款。"));
        }
        // 明确的同款改尺码/容量才锁定商品。「更轻」或「更便宜」允许在原条件下寻找其他商品。
        String productId = continuation.sameProduct() && !relativePrice && !relativeWeight && !patch.replaceProduct()
                ? reference != null ? reference.productId() : continuation.singleProduct(state) : null;
        // 如果是明确的同款改尺码/容量但未指定商品，则询问商品目标
        if (continuation.sameProduct() && !relativePrice && !relativeWeight && !patch.replaceProduct() && productId == null) {
            return Mono.just(Answer.askProductTarget());
        }
        // 如果没有相对价格或相对重量，则需要一个参照款
        if (!relativePrice && !relativeWeight && !patch.changesConditions() && !continuation.repeats()) {
            return Mono.just(Answer.chat("你想调整哪项条件？例如「预算改到 500 元」或「尺码改成 XL」。"));
        }
        // 应用条件更新
        Query updated = patch.apply(state.query(), productId);
        if (updated.requirement().clarification() != null) {
            return Mono.just(Answer.chat(updated.requirement().clarification()));
        }
        if (reference == null || (!relativePrice && !relativeWeight && !continuation.sameProduct())) {
            return rerunShopping(message, execution, state, updated);
        }
        return stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED",
                        () -> productFacts.readReferences(List.of(reference), ragDataTask::publishedProductReferences)))
                .flatMap(fresh -> {
                    var card = fresh.get(reference);
                    if (card == null) {
                        return Mono.just(staleShoppingReference(false));
                    }
                    // 规格仍在售但尚未登记价格时可以查看。建立相对预算之前必须找到有价格的参照款。
                    if (relativePrice && card.price() == null) {
                        return Mono.just(Answer.chat("参照款的价格未提供。你可以给出预算上限，或选一款已登记价格的商品。"));
                    }
                    var weight = relativeWeight ? ProductFactService.verifiedWeightGrams(card.specifications()) : null;
                    if (relativeWeight && weight == null) {
                        return Mono.just(Answer.chat("参照款的重量未提供。你可以指定重量上限，或改用另一款有重量资料的商品作为参照。"));
                    }
                    var query = new Query(updated.requirement(), updated.phrase(), updated.recallText(),
                            relativePrice ? new ReferenceFact(reference, card.price(), card.factsReadAt()) : updated.cheaperThan(),
                            relativeWeight ? new ReferenceFact(reference, weight, card.factsReadAt()) : updated.lighterThan());
                    return rerunShopping(message, execution, state, query);
                });
    }

    private static Answer staleShoppingReference(boolean comparing) {
        return Answer.chat((comparing ? "要比较的规格中有一款已不可用。" : "你引用的那款规格已不可用。")
                + "可以说「按原条件重新找」，我会用当前商品资料再查一次。");
    }

    /**
     * 复用步骤 18/19 的目录核验和召回。目录片段、整组尺寸与相对条件在同一条 SKU 上全部验证。
     * 改同款规格时直接查询该产品，两种向量模式都无需再次通过语义猜测商品归属。
     */
    private Mono<Answer> rerunShopping(AgentMessage message, Execution execution, ShoppingSessionState state, Query updated) {
        var requirement = updated.effectiveRequirement();
        String recallText = continuationRecallText(updated);
        if (updated.phrase() != null || requirement.referencedProductId() != null) {
            return stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED", () -> {
                if (updated.phrase() != null) {
                    var verified = productFacts.matchCatalogPhrase(updated.phrase().withConstraints(requirement),
                            ragDataTask::publishedProductReferences);
                    var stored = new Query(updated.requirement(), verified.phrase().withConstraints(updated.requirement()), recallText,
                            updated.cheaperThan(), updated.lighterThan());
                    return productAnswer(orderedCards(verified.matches().stream().map(ProductMatch::card).toList(), requirement), stored);
                }
                List<String> ids = ragDataTask.publishedProductReferences(List.of(requirement.referencedProductId()));
                var cards = matchProductCards(ids, requirement).stream().map(ProductMatch::card).toList();
                return productAnswer(orderedCards(cards, requirement), updated);
            }));
        }
        var prior = state.latest().positions().stream().map(SkuReference::productId).distinct().toList();
        var followUp = new ShoppingFollowUp(recallText, ShoppingFollowUp.Kind.PRICE_CHANGE, null, prior);
        var intent = new IntentResult(Intent.PRODUCT_SEARCH, null, null, null, null, null);
        // 取消最后一个筛选条件后，「女装」应与新会话直接找女装走同一分类入口。
        // 上轮 3XL 可能只剩一件商品，不能用它代替整个分类。用完整需求比较，防止跳过仍有效的预算、库存或用途。
        boolean categoryOnly = requirement.categoryOnly();
        // 分类存在但无可售商品时保留空卡片。目录不认识这个商品词时，才按配置交给 vector 或 hybrid 召回。
        Mono<Answer> result;
        if (categoryOnly || !requirement.attributes().isEmpty()) {
            result = stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED",
                            () -> categoryOnly ? browseCatalog(requirement) : browseCatalogSkus(requirement, recallText)))
                    .flatMap(answer -> answer.map(Mono::just).orElseGet(() ->
                            searchByMode(message, execution, intent, followUp, requirement)));
        } else {
            result = searchByMode(message, execution, intent, followUp, requirement);
        }
        return result.flatMap(answer -> {
            if (!answer.shoppingState().latest().positions().isEmpty() || requirement.category() == null
                    || (!requirement.hasSkuConstraints() && !requirement.hasExactTarget())) {
                return Mono.just(answer.withQuery(updated));
            }
            // 调整预算后，旧款可能正好是向量召回里唯一命中的结果。此时按已确认的品类找其他候选，
            // 例如 Render16 超过 5000 元时，仍可回查同品类的 Dev14 和 Air13 的真实价格及库存。
            return stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED", () -> {
                var ids = ragDataTask.publishedProductReferences(productFacts.continuationCandidateIds(requirement.category()));
                var checked = matchProductCards(ids, requirement);
                int bestEvidence = checked.stream().mapToInt(ProductMatch::supportedPreferences).max().orElse(0);
                if (bestEvidence == 0 && (requirement.purpose() != null || !requirement.preferences().isEmpty())) {
                    // 目录补入的商品没有用途或偏好依据时，维持空结果，避免引回步骤 17 的无依据推荐。
                    return answer.withQuery(updated);
                }
                var cards = checked.stream().filter(match -> match.supportedPreferences() == bestEvidence)
                        .map(ProductMatch::card).toList();
                return productAnswer(orderedCards(cards, requirement), updated);
            }));
        });
    }

    /**
     * 重新召回使用仍有效的品类、型号和用途。被取消或替换的旧条件不再拼回召回问句。
     */
    private static String continuationRecallText(Query query) {
        var requirement = query.requirement();
        var terms = Stream.of(requirement.category(), requirement.brand(), requirement.model(), requirement.purpose(),
                        String.join(" ", requirement.preferences()))
                .filter(term -> term != null && !term.isBlank()).toList();
        return terms.isEmpty() ? query.recallText() : String.join(" ", terms);
    }

    /**
     * 根据意图回答问题
     * @param message 已保存的用户消息
     * @param execution 本次执行的取消句柄
     * @param sendChunk 普通问答的正文分片回调
     * @param history 上轮对话历史
     * @param followUp 意图识别结果
     * @return 完整回答，消息已取消时为空
     */
    private Mono<Answer> answerByIntent(AgentMessage message, Execution execution, Consumer<String> sendChunk,
                                        List<Message> history, ShoppingFollowUp followUp) {
        // 入口已经先处理明确的退款、收货命令。导购追问继续使用原有上下文，不拿补全后的文字匹配 FAQ。
        // 只对完整问句做只读定位，避免模型看到“物流”就把“显示送达却没拿到货怎么办”直接送到查物流页面。
        // 该查询放在受超时和取消保护的阻塞阶段，命中时仍走完整的证据校验，不执行任何订单写操作。
        String text = message.getUserMessage().replaceAll("(?U)\\s+", "");
        // 判断是否为个人订单、退款进度或退货指令
        boolean personal = PERSONAL_ORDER.matcher(text).find() || REFUND_PROGRESS.matcher(text).find()
                || RETURN_ACTION.matcher(text).find();
        // 如果不是个人订单、退款进度或退货指令，并且上轮对话历史未被使用，并且有 FAQ 答案服务
        if (!personal && !followUp.usesHistory() && faqAnswerService != null) {
            return stages.blocking(message, execution, Phase.QUERY,
                            // 判断问题是否已发布
                            () -> faqAnswerService.hasPublishedQuestion(message.getUserMessage()))
                    // 如果问题已发布，则返回 FAQ 答案
                    .flatMap(hit -> hit ? answerFaq(message, execution)
                            : classifyAndAnswer(message, execution, sendChunk, history, followUp));
        }
        // 否则，直接进入分类和回答
        return classifyAndAnswer(message, execution, sendChunk, history, followUp);
    }

    /**
     * 未命中运营维护的问法时，由模型区分个人订单、知识咨询和商品检索，保留原有的操作权限边界。
     */
    private Mono<Answer> classifyAndAnswer(AgentMessage message, Execution execution, Consumer<String> sendChunk,
                                          List<Message> history, ShoppingFollowUp followUp) {
        // 短规格、换预算和回复商品名称均由已校验的上一轮上下文确定归属。
        // 只重试尚未得到结果的只读识别请求。后面的业务分流在重试范围外，订单指引等不会执行两遍。
        return stages.modelRead(message, execution, Phase.INTENT, () -> analyzeIntent(message, history, followUp))
                // 意图识别结果，根据结果进行相应的处理，返回 Mono<Answer>
                .flatMap(result -> switch (followUp.usesHistory() ? Intent.PRODUCT_SEARCH : result.intent()) {
                    // 商品查询
                    case PRODUCT_SEARCH -> searchProduct(message, execution, result, followUp);
                    // 查询订单
                    case QUERY_ORDER -> queryOrder(message, execution, result.target());
                    // 取消待付款的订单
                    case CANCEL_ORDER -> prepareCancellation(message, execution, result.target());
                    // 订单相关操作
                    case CONFIRM_RECEIPT, PRODUCT_REVIEW, QUERY_LOGISTICS ->
                            Mono.just(orderGuidance(result.intent(), result.target()));
                    // 澄清意图
                    case CLARIFY -> Mono.just(Answer.chat("你想找商品、查询订单，还是了解商城规则？可以再说具体一点。"));
                    // 模型可能把“退货期限”归入 REFUND。先核对本轮原话，再决定是政策、个人进度还是操作。
                    case REFUND, FAQ, CHAT -> answerConversation(message, execution, history, sendChunk, result);
                });
    }

    /**
     * 只有完整分类名命中目录才直接返回商品。分类存在但暂无可售结果时返回空卡片。
     * 目录候选仍经过发布状态和 SKU 校验，已通过校验的分类结果直接用于展示。
     */
    private Optional<Answer> browseCatalog(ShoppingRequirement requirement) {
        String category = requirement.category();
        return productFacts.catalogCandidateIds(category).map(ids -> {
            List<String> published = ragDataTask.publishedProductReferences(ids);
            // 继续使用本轮需求，避免取消最后一个价格条件后丢失“展开规格”的展示选择。
            List<RecommendationResult> cards = matchProductCards(published, requirement)
                    .stream().map(ProductMatch::card).toList();

            return productAnswer(cards, Query.of(requirement, null, category));
        });
    }

    /**
     * 引号明确标注了规格时直接查该片段，其余问法可依次由分类、已提取的规格和目录分界给出结果。
     * 完整尺寸和明确的口语并列条件也会优先查目录，例如「深灰色、带静音弹簧的床垫」。
     * 这里区分「目录没有给出答案」和「已确认指定规格没有匹配项」，后者仍会返回一条空商品卡片回答。
     *
     * @param category 从「找女装」一类请求中识别出的完整分类名，可为空
     * @param skuRequest 规则能够直接提取的规格请求，可为空
     * @param skuPhrase 需要目录验证的规格片段及分界，可为空
     * @param question 商品原问句，目录未提供品类时保留用于下一轮召回
     * @return 已确定的目录答案，包括空卡片。为空 Optional 时由意图识别继续处理
     */
    private Optional<Answer> browseRequestedCatalog(String category, RequirementExtractor.CatalogSkuRequest skuRequest,
                                                       RequirementExtractor.CatalogSkuPhrase skuPhrase, String question) {
        // 如果有明确的 SKU 请求，则优先使用目录查询
        if (skuPhrase != null && skuPhrase.hasFixedSkuConditions()) {
            // 完整长宽、引号和明确的并列规格都能直接查询。无合格 SKU 时应回空卡片，避免后续只应用部分条件。
            // 包在 Optional 中的空卡片已是本轮答案。直接返回它可以保留用户原本的所有限制。
            return Optional.of(browseCatalogPhrase(skuPhrase, question)
                    .orElseGet(() -> productAnswer(List.of(), Query.of(skuPhrase.constraints(), skuPhrase, question))));
        }
        // 尝试分类查询
        Optional<Answer> catalog = category == null ? Optional.empty() : browseCatalog(ShoppingRequirement.forCategory(category));
        if (catalog.isPresent()) {
            // 目录里存在这个分类就已经给出了答案，分类无可售商品时也会返回装有空卡片的 Answer。
            return catalog;
        }
        // 尝试规格查询
        Optional<Answer> variants = skuRequest == null ? Optional.empty() : browseCatalogSkus(skuRequest.requirement(), question);
        if (variants.isPresent()) {
            return variants;
        }
        // 属性名已明确给出时，不能通过另一个属性下的同名值产生结果。
        boolean namedProperty = skuRequest != null && skuRequest.explicit()
                && skuRequest.requirement().attributes().stream().anyMatch(attribute -> !attribute.property().isEmpty());
        if (!namedProperty && skuPhrase != null) {
            // 未指定属性名时可让目录确认这些候选分界。若都没有依据，仍可走常规导购识别。
            variants = browseCatalogPhrase(skuPhrase, question);
        }
        return skuRequest != null && skuRequest.explicit() ? variants.or(() ->
                Optional.of(productAnswer(List.of(), Query.of(skuRequest.requirement(), null, question)))) : variants;
    }

    /**
     * 用真实命中的 SKU 生成卡片。同一床垫的两个尺寸都匹配时，可以各自出卡并带上对应的规格哈希。
     * 商品详情页据卡片哈希预选规格，价格和库存也来自这同一条 SKU。
     */
    private Optional<Answer> browseCatalogPhrase(RequirementExtractor.CatalogSkuPhrase phrase, String question) {
        var verified = productFacts.matchCatalogPhrase(phrase, ragDataTask::publishedProductReferences);
        var cards = verified.matches().stream().map(ProductMatch::card).toList();
        // 保存实际通过核验的分界。用户之后改预算时继续用这一组长宽和款名查询。
        return cards.isEmpty() ? Optional.empty() : Optional.of(productAnswer(orderedCards(cards, phrase.constraints()),
                Query.of(phrase.constraints(), verified.phrase(), question)));
    }

    /**
     * 按目录规格查候选，重新核对发布状态和实时 SKU 数据。只有最终通过校验的商品才生成卡片。
     */
    private Optional<Answer> browseCatalogSkus(ShoppingRequirement requirement, String question) {
        List<String> ids = productFacts.catalogSkuCandidateIds(requirement);
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        List<String> published = ragDataTask.publishedProductReferences(ids);
        // 按款名或色号片段查询时，同一商品可能有多个符合的尺寸，保留每条实际匹配的 SKU。
        var matches = requirement.attributes().stream().anyMatch(ShoppingRequirement.Attribute::fragment)
                ? productFacts.matchSkus(published, requirement) : matchProductCards(published, requirement);
        var cards = matches.stream().map(ProductMatch::card).toList();
        return cards.isEmpty() ? Optional.empty() : Optional.of(productAnswer(orderedCards(cards, requirement),
                Query.of(requirement, null, question)));
    }

    /**
     * 分析用户意图
     * 先取模型原始响应，再校验 JSON 和意图枚举，分别识别调用故障和格式错误。
     */
    private IntentResult analyzeIntent(AgentMessage message, List<Message> history, ShoppingFollowUp followUp) {
        // 构建提示词，包含用户问题，并设定了在商品查询时的特殊要求
        String prompt = PromptTemplateRenderer.render(PromptTypeEnum.USER_INTENT,
                getPromptTemplate(PromptTypeEnum.USER_INTENT), Map.of("question",followUp.question()))
                + "\n商城政策、退换期限、保修、发票等静态知识选择 FAQ，普通闲聊选择 CHAT。本人订单查询和操作仍按原业务分类。"
                + "\n咨询办理条件、操作后果、未收到货或物流异常的处理办法选 FAQ。只有查看本人包裹轨迹、进度才选 QUERY_LOGISTICS。"
                // 只从本轮提取主订单号。模型既不能继承历史目标代替选择，也没有确认权。
                + "\n明确要求取消待付款订单时选 CANCEL_ORDER，orderId 只能原样复制本轮完整主订单号，没有则省略。"
                + "不要猜测上轮订单号。询问取消规则选 FAQ，取消预算或尺码限制属于商品导购。"
                + "\n询问退货期限、退款条件或要求改写政策、指定引用编号仍是 FAQ。只有实际请求退货退款或询问办理入口才选 REFUND。"
                + "\n如果无法判断用户想做什么，请返回 JSON 对象，intent 为 CLARIFY。"
                + "请仅输出 JSON 对象，字段为 intent、data、orderId、orderItemId、payOrderId、shopping。"
                + "data 只填商品检索关键词字符串。shopping 是单个对象，property 和 value 各是一个字符串。"
                + "\n仅在 PRODUCT_SEARCH 时可增加 shopping 对象。category（商品品类）、brand（指定品牌）、model（指定型号）、"
                + "purpose（主要用途）、preference（明确偏好）仅填本轮明确出现的原话片段，无则省略。"
                + "category 使用品类本身，例如‘静音无线鼠标’的品类是‘鼠标’。"
                + "用户明确指定商品属性时，property 填属性名，value 填本轮原话中的属性值，保留原写法。"
                + "商城可以有自定义属性，例如功能配置、刀头数量。‘要三刀头的剃须刀’可提取 property 为‘刀头数量’，value 为‘三刀头’。"
                + "已经用 property 和 value 表达的条件不要再填进 unsupportedSpec。"
                + "预算、是否有货、容量、长度、重量及服装的字母尺码交给后端解析。"
                + "明确要求其他无法表达的规格时，unsupportedSpec 填具体规格片段，例如‘144Hz’。"
                + "预算、库存、容量、长度、重量和上轮商品指代均不能填入 unsupportedSpec。"
                + "询问商品规格的连续追问仍是 PRODUCT_SEARCH。禁止猜测未提供的属性。";
        // 调用AI大模型获取意图
        String content = call("INTENT_MODEL_FAILED", () -> request(PromptTypeEnum.USER_INTENT).messages(withPrompt(history, prompt)).call().content());
        try {
            var decoded = decodeIntent(content);
            AiTrace.current().decision("intent", decoded.intent().name());
            return decoded;
        } catch (AnswerException exception) {
            if (followUp.usesHistory() || RequirementExtractor.isExplicitProductSearch(followUp.question())) {
                // 如果使用了历史记录或明确是商品搜索，则使用本轮条件
                // 链路追踪
                AiTrace.current().decision("intent", "invalid_fallback");
                log.warn("商品意图响应格式异常，已使用本轮条件 messageId={} code={}", message.getMessageId(), exception.code());
                return new IntentResult(Intent.PRODUCT_SEARCH, null, null, null, null, null);
            }
            throw exception;
        }
    }

    /**
     * 解析意图
     * @param content 模型响应内容
     * @return 意图结果
     */
    private IntentResult decodeIntent(String content) {
        JsonNode root = singleValue(parse(content, INTENT_JSON, "INVALID_INTENT_RESPONSE"));
        JsonNode intentName = singleValue(root.path("intent"));
        // 检查意图名称是否为文本
        if (!root.isObject() || !intentName.isTextual()) {
            throw new AnswerException("INVALID_INTENT_RESPONSE", null);
        }
        // 意图名称转换为枚举
        Intent intent = call("INVALID_INTENT_RESPONSE", () -> Intent.fromModel(intentName.textValue()));
        if (intent == Intent.PRODUCT_SEARCH) {
            // 处理商品搜索意图
            JsonNode data = singleValue(root.path("data"));
            JsonNode shopping = singleValue(root.path("shopping"));
            // 模型有时把商品条件放进 data 对象。只读取已知字段，硬条件仍由后端核验。
            String keyword = modelText(data.isObject() ? data.path("keyword") : data);
            return new IntentResult(intent, keyword, null, null, null,
                    shoppingFields(shopping.isObject() ? shopping : data));
        }
        // 处理其他意图
        try {
            return MODEL_JSON.treeToValue(root, IntentResult.class);
        } catch (JsonProcessingException exception) {
            throw new AnswerException("INVALID_INTENT_RESPONSE", exception);
        }
    }

    /**
     * 解析商品搜索条件
     * @param node JSON 节点
     * @return 商品搜索条件
     */
    private static ProposedFields shoppingFields(JsonNode node) {
        if (!node.isObject()) {
            return null;
        }
        JsonNode property = singleValue(node.path("property"));
        String propertyName = modelText(property);
        String value = modelText(node.path("value"));
        // 兼容模型把属性和值一起放在 property 对象中的写法。
        if (property.isObject()) {
            propertyName = modelText(property.path("name"));
            if (value == null) {
                value = modelText(property.path("value"));
            }
            if (propertyName == null && property.size() == 1 && !property.has("value")) {
                var field = property.fields().next();
                propertyName = field.getKey();
                value = modelText(field.getValue());
            }
        }
        // 构建商品搜索条件
        return new ProposedFields(modelText(node.path("category")), modelText(node.path("brand")),
                modelText(node.path("model")), modelText(node.path("purpose")), modelText(node.path("preference")),
                propertyName, value, modelText(node.path("unsupportedSpec")));
    }

    /**
     * 提取 JSON 节点的单个值
     * @param node JSON 节点
     * @return 单个值的 JSON 节点，如果节点是数组且只有一个元素则返回该元素，否则返回原节点
     */
    private static JsonNode singleValue(JsonNode node) {
        return node.isArray() && node.size() == 1 ? node.get(0) : node;
    }

    /**
     * 从 JSON 节点获取文本值
     * @param node JSON 节点
     * @return 文本值，如果节点是文本节点或数字节点则返回其文本表示，否则返回 null
     */
    private static String modelText(JsonNode node) {
        return node.isTextual() || node.isNumber() ? node.asText() : null;
    }

    /**
     * 处理商品搜索。先从问句提取条件，再召回候选商品，最后按 MySQL 的 SKU 数据校验。
     * 如果还需要判断用途或偏好是否相关，再让模型从通过校验的候选中选择。
     */
    private Mono<Answer> searchProduct(AgentMessage message, Execution execution, IntentResult intent, ShoppingFollowUp followUp) {
        String question = followUp.question();
        // 用完整问句提取条件。「帮我找有货的牛肉」会保留库存要求，「绿色的 XL 码的衣服」会同时保留颜色和尺码。
        ShoppingRequirement requirement = RequirementExtractor.extract(question, intent.shopping(), followUp.productId());
        // 如果有澄清问题，则返回澄清问题的答案
        if (requirement.clarification() != null) {
            // 如果澄清问题与商品目标有关，则询问商品目标
            return Mono.just(RequirementExtractor.PRODUCT_TARGET_QUESTION.equals(requirement.clarification())
                    ? Answer.askProductTarget() : Answer.chat(requirement.clarification()));
        }
        // 如果需要商品目标，则询问商品目标
        if (followUp.needsProductTarget()) {
            return Mono.just(Answer.askProductTarget());
        }

        // 模型提取的纯规格请求也可查目录。先筛选 SKU 再限制候选，避免分类内第二件匹配商品被向量排名漏掉。
        // 带用途或偏好的请求保留原有相关性排序；有历史引用的请求继续按本轮引用范围处理。
        if (!followUp.usesHistory() && !requirement.attributes().isEmpty()
                && requirement.purpose() == null && requirement.preferences().isEmpty()) {
            // 尝试分类查询，并设置分类查询的超时时间为 10 秒
            return stages.blocking(message, execution, Phase.QUERY, () -> call("PRODUCT_LOOKUP_FAILED", () -> browseCatalogSkus(requirement, question)))
                    // 如果没有分类查询结果，则使用混合模式查询
                    .flatMap(result -> result.map(Mono::just).orElseGet(() -> searchByMode(message, execution, intent, followUp, requirement)));
        }

        return searchByMode(message, execution, intent, followUp, requirement);
    }

    /**
     * 无法仅按目录回答的导购请求，按运行配置执行关键词加向量召回或单独向量召回。
     */
    private Mono<Answer> searchByMode(AgentMessage message, Execution execution, IntentResult intent,
                                     ShoppingFollowUp followUp, ShoppingRequirement requirement) {
        // 如果设定的检索模式为混合模式，则先向量召回，再关键词过滤(后续确定的检索模式都会混合检索)
        // 混合模式先向量召回，再关键词过滤
        if (shoppingSearchProperties.getRetrievalMode() == RetrievalMode.HYBRID) {
            return searchHybrid(message, execution, intent.data(), requirement, followUp)
                    .map(answer -> answer.withQuery(Query.of(requirement, null, followUp.question())));
        }

        // 预算问法与混合模式共用清理规则。「20元以下的鱼竿」和「20块钱以下的鱼竿」都用商品词召回。
        // 金额、库存和规格继续保留在 requirement 中，由事实服务使用同一条 SKU 的数据校验。
        String question = followUp.question();
        String cleaned = requirement.hasPriceConstraint() ? RequirementExtractor.retrievalText(question, requirement)
                : RequirementExtractor.productSearchQuery(question, requirement);
        String searchQuery = cleaned.isBlank() ? question : cleaned;
        // 向量召回使用 RETRIEVAL 阶段的超时配置，默认 15 秒。
        // 补试时重新获取向量候选及可见版本，不能复用中断前的部分结果。
        return stages.modelRead(message, execution, Phase.RETRIEVAL, () -> retrieve(searchQuery, RagDataTypeEnum.PRODUCT, 0.45, 30))
                .flatMap(documents -> {
                    // 提取商品 ID
                    List<String> ids = documents.stream().map(ChatComponent::productId).filter(Objects::nonNull).distinct().toList();
                    List<String> priorIds = followUp.productId() == null ? followUp.priorCandidates() : List.of(followUp.productId());
                    // 「衣服」等宽泛问法即使没有向量候选，也进入查询阶段，让商城分类有机会补充候选。
                    if (ids.isEmpty() && priorIds.isEmpty() && !ProductFactService.isClothingAlias(requirement.category())) {
                        return Mono.just(productAnswer(List.of()));
                    }
                    // 按候选 ID 查 MySQL，只有找到一条符合本轮条件的 SKU，才能生成这件商品的推荐结果。
                    // MySQL 回查使用 QUERY 阶段的超时配置，默认 10 秒。
                    return stages.blocking(message, execution, Phase.QUERY,
                                    () -> call("PRODUCT_LOOKUP_FAILED", () -> matchProducts(ids, priorIds, requirement)))
                            .flatMap(matches -> recommend(message, execution, documents, matches, requirement, followUp, searchQuery, intent.data()));
                }).map(answer -> answer.withQuery(Query.of(requirement, null, question)));
    }

    /**
     * 先召回，再读 MySQL 与融合。两个阶段都遵守本轮取消信号和执行时限。
     * 排名及卡片均由代码生成，推荐理由来自已校验的数据。
     * @param message 会话消息
     * @param execution 执行
     * @param modelKeyword 模型生成的商品关键词
     * @param requirement 购物需求
     * @param followUp 会话上下文
     * @return 答案
     */
    private Mono<Answer> searchHybrid(AgentMessage message, Execution execution, String modelKeyword,
                                      ShoppingRequirement requirement, ShoppingFollowUp followUp) {
        // 混合召回和单路召回共用阶段时限。已有降级结果即为成功，不因某一路未命中而重复查询。
        return stages.modelRead(message, execution, Phase.RETRIEVAL,
                        () -> call("RETRIEVAL_FAILED", () -> productSearchService.recall(requirement, followUp, modelKeyword)))
                // 对recall里的keywordProducts和vectorHits里的productId进行结合，并对深度检索出的商品进行sku的检索，并最终封装为SearchResult
                // 如果此过程时间大于10秒，则超时
                .flatMap(recall -> stages.blocking(message, execution, Phase.QUERY,
                                () -> call("PRODUCT_LOOKUP_FAILED", () -> productSearchService.rank(recall, requirement, followUp)))
                        .map(result -> {
                            // 任一路失败且没有可以确认的结果时，提示检索异常。有合格结果时可以使用可用通路。
                            if (result.cards().isEmpty() && recall.failure() != null) {
                                throw new AnswerException("RETRIEVAL_FAILED", recall.failure());
                            }
                            // 一路检索失败时，另一路仍可能返回可售商品。单独记录降级，便于发现被成功回答掩盖的故障。
                            AiTrace.current().decision("hybrid", recall.failure() != null ? "degraded"
                                    : result.cards().isEmpty() ? "empty" : "hit");
                            log.debug("混合导购 messageId={} keyword={} vector={} fused={} filtered={}", message.getMessageId(),
                                    result.keywordRanks(), result.vectorRanks(), result.fusedRanks(), result.filteredProducts());
                            // 返回商品回答
                            return productAnswer(result.cards());
                        }));
    }

    /**
     * 先校验本轮召回的候选和可继续引用的历史商品。如果没有合格结果且用户用了「衣服」或「服装」，
     * 再按商城服装分类查一批候选。两次都使用同一份购物需求，颜色、尺码、预算和库存等条件会逐项核对。
     *
     * @param retrieved 本轮向量召回得到的商品 ID，按召回顺序排列
     * @param prior 从会话上下文取出的商品 ID，合并前需要重新检查发布状态
     * @param requirement 本轮的完整购物条件
     * @return 含有通过校验的 SKU 的商品列表
     */
    private List<ProductMatch> matchProducts(List<String> retrieved, List<String> prior, ShoppingRequirement requirement) {
        // 把之前检索过的候选商品 ID 与本轮检索的候选商品 ID 合并
        List<String> candidateIds = withPriorCandidates(retrieved, prior);
        // 对合并后的候选商品 ID 进行校验
        List<ProductMatch> matches = matchProductCards(candidateIds, requirement);
        if (!matches.isEmpty() || !ProductFactService.isClothingAlias(requirement.category())) {
            return matches;
        }
        // 标题只写「毛衣」的商品可以由女装等目录分类补入。同一件商品若已经核对过，跳过重复检查。
        List<String> additional = productFacts.catalogCandidateIds(requirement.category()).orElseGet(List::of).stream()
                .filter(id -> !candidateIds.contains(id)).toList();
        // 目录补入的商品同样通过发布状态校验，然后用 MySQL 的当前数据逐条核对 SKU。
        return matchProductCards(ragDataTask.publishedProductReferences(additional), requirement);
    }

    /**
     * 向量、目录及同款重查共用同一条规则。取消预算后重读所有符合剩余条件的规格，
     * 不限于上轮展示过的 SKU。普通分类浏览继续优先展示不同商品。
     */
    private List<ProductMatch> matchProductCards(List<String> candidateIds, ShoppingRequirement requirement) {
        return requirement.showSkuVariants() ? productFacts.matchSkus(candidateIds, requirement)
                : productFacts.match(candidateIds, requirement);
    }

    /**
     * 检索结果中包含的候选商品 ID 可能有部分之前已经检索过，这里将这些候选商品 ID 与之前检索过的候选商品 ID 进行合并
     * @param retrieved 检索结果中的候选商品 ID
     * @param prior 之前检索过的候选商品 ID
     * @return 合并后的候选商品 ID 列表
     */
    private List<String> withPriorCandidates(List<String> retrieved, List<String> prior) {
        List<String> missing = prior.stream().filter(id -> !retrieved.contains(id)).toList();
        if (missing.isEmpty()) {
            return retrieved;
        }
        List<String> result = new ArrayList<>(retrieved);
        // 将之前检索过的候选商品 ID 添加到结果列表中
        result.addAll(ragDataTask.publishedProductReferences(missing));
        return result;
    }

    /**
     * 根据商品信息推荐商品
     * @param message 用户消息
     * @param execution 执行器
     * @param documents 检索结果
     * @param matches 匹配结果
     * @param requirement 购物要求
     * @param followUp 当前导购请求的会话上下文
     * @param searchQuery 召回使用的问句，已按需要清理库存限定词和服装尺码
     * @param keyword 意图模型提供的辅助关键词，可能仍包含库存词或为空
     * @return 商品回答
     */
    private Mono<Answer> recommend(AgentMessage message, Execution execution, List<Document> documents,
                                   List<ProductMatch> matches, ShoppingRequirement requirement, ShoppingFollowUp followUp,
                                   String searchQuery, String keyword) {
        if (matches.isEmpty()) {
            return Mono.just(productAnswer(List.of()));
        }
        // 过滤出符合条件的推荐商品
        List<RecommendationResult> eligible = matches.stream().map(ProductMatch::card).toList();
        // 找出最有力的证据数量
        int bestEvidence = matches.stream().mapToInt(ProductMatch::supportedPreferences).max().orElse(0);
        // 如果有SKU约束且有最有力的证据
        if (requirement.hasSkuConstraints() && bestEvidence > 0) {
            // 过滤出最有力的证据
            List<RecommendationResult> supported = matches.stream().filter(match -> match.supportedPreferences() == bestEvidence)
                    .map(ProductMatch::card).toList();
            return Mono.just(productAnswer(orderedCards(supported, requirement)));
        }
        // 已确定目标或本轮只改预算时，可以直接使用校验结果。
        // 仅指定「衣服」时，目录分类已能判断归属。缺少用途或偏好时可直接使用合格卡片。
        if (requirement.hasExactTarget() || followUp.kind() == ShoppingFollowUp.Kind.PRICE_CHANGE
                || ((requirement.hasSkuConstraints() || ProductFactService.isClothingAlias(requirement.category())) && requirement.category() != null
                && requirement.purpose() == null && requirement.preferences().isEmpty())) {
            return Mono.just(productAnswer(orderedCards(eligible, requirement)));
        }
        // 只有进入模型相关性筛选时才使用辅助关键词。模型可能也返回「有货的牛肉」，清理后传入「牛肉」。
        // 库存已由事实服务核对，这一步只让模型在合格候选中判断品类、用途和偏好。
        String searchKeyword = requirement.inStock() && keyword != null ? RequirementExtractor.withoutStockQualifier(keyword) : keyword;
        String query = searchKeyword == null || searchKeyword.isBlank() ? searchQuery : searchQuery + "\n检索关键词：" + searchKeyword;
        // 筛选只读取本轮已校验的候选。模型返回空列表或非法格式不属于网络故障，不会重试。
        return stages.modelRead(message, execution, Phase.GENERATION,
                () -> productAnswer(orderedCards(selectProducts(documents, eligible, query), requirement)));
    }

    /**
     * 按购物要求排序商品
     * @param cards 商品列表
     * @param requirement 购物要求
     * @return 排序后的商品列表
     */
    private static List<RecommendationResult> orderedCards(List<RecommendationResult> cards, ShoppingRequirement requirement) {
        return requirement.preferLowerPrice()
                ? cards.stream().sorted(Comparator.comparing(RecommendationResult::price)).toList() : cards;
    }

    private static String productId(Document document) {
        return document.getMetadata().get("productId") instanceof String id && !id.isBlank() ? id : null;
    }

    /**
     * 从检索结果中选择商品
     * 模型只做相关性选择。价格、库存和规格仍取自已校验的卡片。
     */
    private List<RecommendationResult> selectProducts(List<Document> documents, List<RecommendationResult> eligible,
                                                       String question) {
        // 模型仍按商品 ID 判断相关性。每个 ID 对应所有已通过校验的卡片，便于选择后恢复不同的 SKU。
        Map<String, List<RecommendationResult>> allowed = eligible.stream()
                .collect(Collectors.groupingBy(RecommendationResult::productId, LinkedHashMap::new, Collectors.toList()));
        // 过滤相似搜索出的document
        var evidence = documents.stream().filter(document -> {
            String id = productId(document);
            return id != null && allowed.containsKey(id);
        }).collect(Collectors.toMap(ChatComponent::productId, Document::getText, (first, next) -> first));
        // 构建候选商品列表
        var candidates = allowed.values().stream().map(List::getFirst)
                .map(card -> Map.of("productId", card.productId(), "productName", card.productName(),
                "price", card.price(), "inStock", card.stock() != null && card.stock() > 0, "specifications", card.specifications(),
                "description", evidence.getOrDefault(card.productId(), ""))).toList();
        //获取提示词
        String prompt = PromptTemplateRenderer.render(PromptTypeEnum.PRODUCT_SEARCH,
                getPromptTemplate(PromptTypeEnum.PRODUCT_SEARCH),
                Map.of("candidates",JsonUtils.convertObj2Json(candidates),"question",question))
                + "\n这些候选的价格和可售规格均已校验。仅选择用途和品类符合的商品。"
                + "\n请仅输出 JSON 数组。每项只包含 productId 字符串，无匹配商品时输出空数组。";
        // 调用大模型进行商品选择
        String content = call("PRODUCT_MODEL_FAILED", () -> request(PromptTypeEnum.PRODUCT_SEARCH).user(prompt).call().content());
        // 解析模型返回的 JSON 字符串，封装为 ProductCandidate 意图结果对象
        List<ProductCandidate> selected = parse(content, PRODUCT_CANDIDATES, "INVALID_PRODUCT_RESPONSE");
        // 校验选择结果
        if (selected.stream().anyMatch(candidate -> candidate == null
                || candidate.productId() == null || candidate.productId().isBlank())) {
            throw new AnswerException("INVALID_PRODUCT_RESPONSE", null);
        }
        // 只接收候选集合中的商品 ID，按模型选择顺序展开该商品的已校验 SKU。
        return selected.stream().map(ProductCandidate::productId).distinct()
                .flatMap(id -> allowed.getOrDefault(id, List.of()).stream()).toList();
    }

    /**
     * 根据商品结果创建商品回答
     * @param results 商品结果
     * @return 商品回答
     */
    private static Answer productAnswer(List<RecommendationResult> results) {
        return productAnswer(results, null);
    }

    /** 用同一批已截取的卡片生成 JSON 和位置引用，确保保存的序号与浏览器所见一致。 */
    private static Answer productAnswer(List<RecommendationResult> results, Query query) {
        List<RecommendationResult> cards = results.stream().limit(RECOMMENDATION_LIMIT).toList();
        // 卡片可按 SKU 分开，历史里的商品引用仍按商品去重，避免同一款的多个规格触发「你指哪款」。
        return Answer.card(UserIntentEnum.PRODUCT_SEARCH, cards, cards.stream().map(RecommendationResult::productId).distinct().toList())
                .withState(ShoppingSessionState.pending(query, cards));
    }



    /**
     * 取消待付款的订单
     * 只处理当轮明确提出的取消请求。教程、否定、取消退款及模型猜测的订单号不能选定支付组。
     * 严格保留编号边界，避免把完整订单号的一部分当作另一笔主单；无编号才允许展示本人候选。
     * @param message 消息
     * @param execution 执行
     * @param target 取消的订单
     */
    private Mono<Answer> prepareCancellation(AgentMessage message, Execution execution, OrderToolTarget target) {
        // 获取用户消息
        String text = message.getUserMessage();
        // 判断是否为取消订单请求
        if (orderCancellationService == null || text == null || !text.matches("(?s).*(取消|关闭|撤销).*")
                || text.matches("(?s).*(怎么|如何|能否|可以吗|规则|流程|退款|退货|取消限制|取消.*条件|(?:不|别|勿|不要|不用|无需|禁止)(?:帮我)?(?:取消|关闭|撤销)).*")) {
            return Mono.just(orderGuidance(Intent.CANCEL_ORDER, target));
        }
        // 获取要取消的订单号
        String id = target.orderId();
        // 判断订单号是否有效
        if (target.invalidOrderLookup() || (id == null && mentionsSingleOrder(text))
                || (id != null && !Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(id)
                + "(?![A-Za-z0-9_])").matcher(text).find())) {
            return Mono.just(guidance("INVALID_ARGUMENT", "请提供要取消的完整主订单号，或发送“帮我取消订单”查看待付款订单。"));
        }
        // 身份由受理时的执行上下文确认。无论模型生成什么指令，这里都不会调用 confirm。
        // 设置时间为10秒，超过十秒则超时
        return stages.blocking(message, execution, Phase.QUERY, () -> {
            // 校验当前执行句柄是否属于指定用户和消息 ID
            execution.requireCaller(message.getUserId(), message.getMessageId());
            try {
                // 准备取消订单的卡片
                var card = orderCancellationService.prepare(message, id);
                // 返回卡片
                return Answer.card(UserIntentEnum.CANCEL_PROPOSAL, List.of(card), List.of());
            } catch (com.easymall.exception.BusinessException rejected) {
                return guidance("ACTION_UNAVAILABLE", rejected.getMessage());
            }
        });
    }

    private static boolean mentionsSingleOrder(String question) {
        // 仅在判定提示语时统一全角字符，保留用户原文和工具参数。find 允许换行或重复粘贴。
        return question != null && SINGLE_ORDER_HINT.matcher(
                java.text.Normalizer.normalize(question, java.text.Normalizer.Form.NFKC)).find();
    }

    /**
     * 查询订单
     * 有主订单号时使用单笔查询，省略全部编号时才进入近期列表。明细号和支付单号不能当成主订单号。
     * 两条路径都受步骤 12 的阶段时限、取消及消息状态检查约束。远程失败不会再次走本地查询。
     */
    private Mono<Answer> queryOrder(AgentMessage message, Execution execution, OrderToolTarget target) {
        // QUERY_ORDER 同时承载“我的订单”和“订单 A1 怎么样了”。模型漏填 orderId 时，
        // 先用用户原话判断是否需要澄清，避免把单笔查询扩大为最近订单列表。
        // 只判断是否疑似指定了订单，不从原文猜测主订单号，更不能把支付单号当主订单号。
        if (target.invalidOrderLookup() || (target.orderId() == null && mentionsSingleOrder(message.getUserMessage()))) {
            return Mono.just(guidance("INVALID_ARGUMENT", "请输入主订单号，或前往 [我的订单](/my/orders) 查询。"));
        }
        // 尝试使用远程只读服务查询订单
        if (target.orderId() != null && mcpReadClient != null) {
            // 仅传递受理时确认的用户与主订单号，不把模型原文、工具响应或凭据交回模型。
            // 并设置查询时间为10秒，超时则返回错误。
            return stages.run(message, execution, Phase.QUERY, () -> Mono.defer(() ->
                            mcpReadClient.order(execution.requireCaller(message.getUserId(), message.getMessageId()),
                                    target.orderId()))
                    // 把最终的结果转换为卡片
                    .doOnNext(result -> execution.trace().decision("order_tool", result.isPresent() ? "ok" : "not_found"))
                    .doOnError(error -> execution.trace().decision("order_tool",
                            error instanceof McpReadClient.ToolRejected ? "rejected" : "error"))
                    .map(result -> orderCards(result.stream().toList()))
                    .onErrorMap(failure -> new AnswerException("ORDER_LOOKUP_FAILED", failure)));
        }
        return stages.blocking(message, execution, Phase.QUERY, () -> call("ORDER_LOOKUP_FAILED", () -> {
            if (target.orderId() != null) {
                var order = mcpReadService.findOwnedOrder(message.getUserId(), target.orderId());
                AiTrace.current().decision("order_local", order.isPresent() ? "ok" : "not_found");
                return orderCards(order.stream().toList());
            }
            return recentOrders(message.getUserId());
        }));
    }

    /**
     * 通用 Mapper 的 userId 条件是可选的，调用前拒绝空身份，返回后再核对每条归属。
     * */
    private Answer recentOrders(String owner) {
        // 拒绝空身份,检查消息归属
        if (owner == null || owner.isBlank()) {
            throw new SecurityException("缺少订单归属");
        }
        OrderInfoQuery query = new OrderInfoQuery();
        query.setOrderTimeStart(DateUtil.getBeforeDay(Constants.LATEST_ORDER_DAYS, DateTimePatternEnum.YYYY_MM_DD.getPattern()));
        query.setOrderTimeEnd(DateUtil.format(new Date(), DateTimePatternEnum.YYYY_MM_DD.getPattern()));
        query.setUserId(owner);
        query.setOrderBy("o.order_time desc");
        query.setQueryItems(true);
        query.setExecuteOrderStatusList(new Integer[]{OrderStatusEnum.DELETE.getStatus()});
        return orderCards(orderInfoService.findListByParam(query).stream()
                .filter(order -> owner.equals(order.getUserId())).map(OrderSummary::from).toList());
    }

    /**
     * 统一输出精简卡片，历史只记录实际返回的订单号，查无记录时不保存用户猜测的编号。
     */
    private Answer orderCards(List<OrderSummary> orders) {
        return Answer.card(UserIntentEnum.QUERY_ORDER, orders, orders.stream().map(OrderSummary::orderId).toList());
    }

    /**
     * 意图状态为订单操作
     * 为订单操作返回可执行的页面指引。
     */
    private Answer orderGuidance(Intent intent, OrderToolTarget target) {
        // 本轮明确的错误编号已在入口解释。此处只处理剩余问句中模型补出的不可靠目标。
        if (intent == Intent.REFUND && target.invalidRefundTarget()) {
            return guidance("INVALID_ARGUMENT",
                    "退款需要选择具体商品明细。请前往 [我的订单](/my/orders)，找到对应商品后点击「退款」。");
        }
        // 根据意图返回对应的操作
        String action = switch (intent) {
            case REFUND -> "退款";
            case CANCEL_ORDER -> "取消订单";
            case CONFIRM_RECEIPT -> "确认收货";
            case PRODUCT_REVIEW -> "评价";
            case QUERY_LOGISTICS -> "查看物流";
            default -> throw new IllegalArgumentException("未定义的订单操作");
        };
        //TODO：现在只做指引订单操作，后续将补充AI订单操作
        return guidance("ACTION_UNAVAILABLE", "请前往 [我的订单](/my/orders)，找到对应订单后点击「" + action + "」。");
    }

    private Answer guidance(String code, String text) {
        return new Answer(UserIntentEnum.CHAT.getKey(), text, JsonUtils.convertObj2Json(ToolResult.rejected(code, text)), code);
    }

    /**
     * 兼容旧版 CHAT 输出，并阻止个人订单状态问题被静态政策替代。
     * 这里不根据知识库内容触发任何业务操作。涉及实际单号但意图不明确时，只给出本人订单入口。
     */
    private Mono<Answer> answerConversation(AgentMessage message, Execution execution, List<Message> history,
                                             Consumer<String> sendChunk, IntentResult result) {
        // 用紧凑文本判断分流，保留用户原话供 FAQ 召回与引用核验，不能把用户指定的期限直接写入答案。
        String question = message.getUserMessage();
        String text = question.replaceAll("[\\s　]+", "");
        Intent intent = result.intent();
        // 如果问题包含退款进度关键词，则指引到订单页面
        if (REFUND_PROGRESS.matcher(text).find()) {
            return Mono.just(Answer.chat("请到「我的订单」查看这笔订单的最新状态和退款进度。"));
        }
        // 明确办理时沿用原先的目标编号校验。模型给出 REFUND 但原话只在讨论期限时，
        // 必须继续走 FAQ 的范围筛选、冲突检测和防伪造引用校验，不能直接提示用户点击退款。
        boolean policy = RETURN_POLICY.matcher(text).find();
        // 如果问题包含退货关键词，则指引到订单页面
        if (RETURN_ACTION.matcher(text).find() || (intent == Intent.REFUND && !policy)) {
            return Mono.just(orderGuidance(Intent.REFUND, result.target()));
        }
        // 如果问题包含订单相关关键词，则指引到订单页面
        if (PERSONAL_ORDER.matcher(text).find()) {
            return Mono.just(Answer.chat("请到「我的订单」查看这笔订单的最新状态或物流详情。"));
        }
        // 如果问题包含 FAQ 相关关键词，则指引到 FAQ 页面
        if (policy || intent == Intent.FAQ || question.matches("(?s).*(?:退货|换货|退换|退款|发票|开票|保修|质保|运费|配送|发货|出库|售后|政策|规则|换新|包邮|安装).*")) {
            // 检索并生成 FAQ 答案
            return answerFaq(message,execution);
        }
        // 闲聊保持原来的流式体验，无须检索 FAQ，也不会把政策原文注入一般聊天
        // 建流和消费分开。首次连接中断可以重建，推送给前端的正文只能消费一次。
        return stages.modelStream(message, execution, () -> {
            // 构建Chat提示词
            String prompt = PromptTemplateRenderer.render(PromptTypeEnum.CHAT,getPromptTemplate(PromptTypeEnum.CHAT),
                    Map.of("question",question));
            // 过滤空事件，避免握手产生的空分片被当成第一段正文。保留空格和换行，防止破坏正文排版。
            return AiStreamCancellation.closeConnectionOnCancel(call("CHAT_MODEL_FAILED",
                            () -> request(PromptTypeEnum.CHAT).messages(withPrompt(history,prompt)).stream().content()))
                    .filter(chunk -> !chunk.isEmpty())
                    .switchIfEmpty(Flux.error(new AnswerException("EMPTY_CHAT_RESPONSE", null)));
        }, chunks -> streamReply(chunks, sendChunk));
    }

    /**
     * 回答FAQ问题
     * 先检索并分配本轮编号，再完整生成、核对和发送。FAQ 的用户消息只带本轮问题与资料，
     * 不把历史政策快照当证据，也不向模型注册任何工具。模板版本和正文在同一次读取中确定。
     */
    private Mono<Answer> answerFaq(AgentMessage message, Execution execution) {
        // 获取用户问题
        String question = message.getUserMessage();
        // 检索连接超时时可在原预算内补试。检索成功却没有有效依据时正常澄清，不为得到肯定答案反复提问。
        return stages.modelRead(message,execution,Phase.RETRIEVAL,() -> call("RETRIEVAL_FAILED",() -> {
                    // 分别保留原始数量和版本过滤后的文档，区分“未召回”和“召回了但已过期”。
                    // 同一商品可能存在多份矛盾政策，必须把可见集合交给范围筛选，不能只取第一条。
                    var hits = vectorHits(question, RagDataTypeEnum.FAQ, 0.5, 15);
                    // 过滤掉无效文档
                    var visible = ragDataTask.visibleDocuments(hits, RagDataTypeEnum.FAQ);
                    // 根据召回数量和可见数量判断是否需要澄清问题，并且获取来源，最终封装为 Evidence 证据对象
                    return faqAnswerService.prepare(message.getMessageId(), question, hits.size(), visible);
                }))
                .flatMap(evidence -> {
                    // 如果有澄清问题，则返回澄清问题的答案
                    if (evidence.clarification() != null) {
                        return Mono.just(Answer.chat(evidence.clarification()));
                    }
                    // 每次尝试都从当前模板生成，且必须再次回源。超时补试期间若知识被修改或停用，旧证据仍会失效。
                    return stages.modelRead(message,execution,Phase.GENERATION,() -> {
                        // 获取当前的 FAQ 模板
                        var template = promptVersionService.current(PromptTypeEnum.FAQ);
                        AiTrace.current().prompt("FAQ", template.version());
                        // 将问题和知识填入提示词，构建FAQ提示词
                        // 兼容历史模板中的三字段示例，避免把逐字复制整篇政策的工作交给模型。
                        String prompt = PromptTemplateRenderer.render(PromptTypeEnum.FAQ,
                                FaqAnswerService.selectionTemplate(template.content()),
                                Map.of("sources",JsonUtils.convertObj2Json(evidence.sources()),"question",question));
                        // 已发布的旧版模板可能仍要求模型抄写正文。所有模板共用同一套证据选择规则，
                        // 不改动数据库里的版本、正文或摘要。即使模型仍返回 answer，也必须经过逐字校验。
                        String response = call("CHAT_MODEL_FAILED",() -> chatClient.prompt()
                                .system(FaqAnswerService.SELECTION_RULES)
                                .advisors(new LoggerAdvisor(modelLogSummary, "FAQ"))
                                .user(prompt).call().content());
                        // 校验 AI 回答及引用来源
                        var verified = faqAnswerService.verify(evidence,response,template);
                        // 如果校验结果为 null，则返回未知答案
                        if (verified == null) {
                            AiTrace.current().decision("faq", "unverified");
                            return Answer.chat(FaqAnswerService.UNKNOWN);
                        }
                        // 封装为卡片格式
                        var card = Answer.card(UserIntentEnum.FAQ,List.of(verified),List.of());
                        // 对结构化 JSON 不能按字符截断，否则实时卡和历史消息都会无法解析。
                        if (card.text().length() > limits.getMaxOutputChars()) {
                            log.info("FAQ messageId={} reason=FAQ_OUTPUT_TOO_LONG length={}", message.getMessageId(), card.text().length());
                            return Answer.chat(FaqAnswerService.UNKNOWN);
                        }
                        return card;
                    });
                });
    }

    /**
     * 流式分片边推送边拼成完整正文，最终使用同一份正文构造落库结果。
     * 达到本地长度上限时，保留允许展示的内容并停止消费上游，以免继续占用模型流。
     * @param chunks 已完成建流与首包控制的正文流，不在这里重新请求模型
     * @param sendChunk 推送分片
     */
    private Mono<Answer> streamReply(Flux<String> chunks, Consumer<String> sendChunk) {
        StringBuilder answer = new StringBuilder();
        //获取最大的输出字符数12000
        int maxChars = limits.getMaxOutputChars();

        return chunks
                // 供应商的生成上限之外，本地再限制累计正文。达到上限就结束并释放上游订阅。
                // 每次输出的话需要判断是否超过最大字符数限制
                .<String>handle((chunk, sink) -> {
                    int end = Math.min(chunk.length(), maxChars - answer.length());
                    // 汉字通常占一个 Java 字符，部分表情占两个。截断时避免留下半个代理对。
                    if (end < chunk.length() && end > 0 && Character.isHighSurrogate(chunk.charAt(end - 1))) {
                        end--;
                    }
                    if (end > 0) {
                        String text = chunk.substring(0, end);
                        answer.append(text);
                        sink.next(text);
                    }
                    if (end < chunk.length() || answer.length() >= maxChars) {
                        sink.complete();
                    }
                })
                // 边输出边推送分片
                .doOnNext(sendChunk)
                // 建流失败和空响应已有业务错误码，不重复包装。上游传输异常仍保留原因链，供阶段识别超时。
                .onErrorMap(error -> !(error instanceof AnswerException), error -> new AnswerException("CHAT_MODEL_FAILED", error))
                // 直到分片流正常结束，才把累积正文封装成完整回答。
                // 会话校验发现消息已取消时，上游不会建流，必须保持空完成，不能为已取消消息制造错误。
                .then(Mono.fromSupplier(() -> {
                    if (answer.isEmpty()) {
                        return null;
                    }
                    String text = answer.toString();
                    if (text.isBlank()) {
                        throw new AnswerException("EMPTY_CHAT_RESPONSE", null);
                    }
                    return Answer.chat(text);
                }));
    }

    /**
     * 按文档类型检索候选，再校验业务对象的可用状态和索引版本。
     * 检索增强，过滤掉无关文档
     * @param query 查询
     * @param type 文档类型
     * @param threshold 相似度阈值
     * @param topK 返回结果数量
     */
    private List<Document> retrieve(String query, RagDataTypeEnum type, double threshold, int topK) {
        return call("RETRIEVAL_FAILED", () -> ragDataTask.visibleDocuments(vectorHits(query, type, threshold, topK), type));
    }

    /** 只执行一次向量检索。文档未经发布版本和业务可见性校验，调用者不能直接拿来回答用户。 */
    private List<Document> vectorHits(String query, RagDataTypeEnum type, double threshold, int topK) {
        SearchRequest request = SearchRequest.builder().query(query)
                .filterExpression("dataType=='" + type.getType() + "'")
                .similarityThreshold(threshold).topK(topK).build();
        // 根据查询请求获取相似文档
        var hits = vectorStore.similaritySearch(request);
        return hits == null ? List.of() : hits;
    }

    /**
     * 调用模型或数据服务，统一处理异常并返回结果。
     * @param code 错误码
     * @param request 请求
     * @return 结果
     * @param <T>
     */
    private <T> T call(String code, Supplier<T> request) {
        try {
            return request.get();
        } catch (RuntimeException exception) {
            throw new AnswerException(code, exception);
        }
    }

    /**
     * 解析模型返回的 JSON 字符串，统一处理 JSON 解析错误和业务对象为空。
     * @param content JSON 字符串
     * @param type 业务对象类型
     * @param code 错误码
     * @return 业务对象
     * @param <T>
     */
    private <T> T parse(String content, TypeReference<T> type, String code) {
        if (content == null || content.isBlank()) {
            throw new AnswerException(code, null);
        }
        try {
            T result = MODEL_JSON.readValue(MODEL_JSON_CLEANER.clean(content), type);
            if (result != null) {
                return result;
            }
        } catch (JsonProcessingException exception) {
            throw new AnswerException(code, exception);
        }
        throw new AnswerException(code, null);
    }

    /**
     * 根据意图获取提示词模板
     * @param type
     * @return
     */
    private String getPromptTemplate(PromptTypeEnum type) {
        // 由生效指针确定版本。清理 Redis 不会撤销已发布的模板。
        var snapshot = promptVersionService.current(type);
        // 记录本次实际使用的快照版本，避免管理员切换模板后，排查时误用最新版本。
        AiTrace.current().prompt(type.name(), snapshot.version());
        return snapshot.content();
    }

    /**
     * 获取模型请求参数，并配置系统提示词
     * @return 模型请求参数
     */
    private ChatClient.ChatClientRequestSpec request(PromptTypeEnum operation) {
        String systemPrompt = getPromptTemplate(PromptTypeEnum.GLOBAL)
                // 将订单操作与售后规则分开，避免全局提示词把所有包含“退款”的政策问题引向订单页。
                + "\n聊天只提供查询与操作指引。办理退款、取消订单、确认收货、评价和查看本人物流时引导至我的订单。"
                + "退换期限、退款条件等政策咨询应查询商城规则。历史记录用于理解对话。"
                + "当前价格、库存和订单状态以本次业务查询结果为准。";
        return chatClient.prompt().system(systemPrompt).advisors(new LoggerAdvisor(modelLogSummary, operation.name()));
    }

    /**
     * 复制共享的历史列表，再把本步骤的提示词作为最后一条用户消息加入。
     */
    private List<Message> withPrompt(List<Message> history, String prompt) {
        List<Message> context = new ArrayList<>(history);
        context.add(new UserMessage(prompt));
        return context;
    }

    /**
     * 可落库的完整答复，正文可以是普通文本或用于渲染卡片的 JSON。
     * @param bizType 业务类型
     * @param text AI回复内容
     * @param bizData 业务数据
     * @param errorCode 错误码
     * @param shoppingState 本轮产生的导购状态，普通文本和比较卡为空，由终态事务决定是否提交
     */
    public record Answer(String bizType, String text, String bizData, String errorCode, ShoppingSessionState shoppingState) {
        public Answer(String bizType, String text, String bizData, String errorCode) {
            this(bizType, text, bizData, errorCode, null);
        }

        /** 更新附带的导购状态，同时保留已有的卡片协议和历史业务字段。 */
        private Answer withState(ShoppingSessionState state) {
            return new Answer(bizType, text, bizData, errorCode, state);
        }

        /** 召回时使用的是生效条件，状态中保存原预算和独立的相对参照，方便下一轮继续更新。 */
        private Answer withQuery(Query query) {
            return shoppingState == null ? this : withState(new ShoppingSessionState(shoppingState.schemaVersion(),
                    query, shoppingState.latest(), shoppingState.previous(), shoppingState.selected()));
        }
        /**
         * 可落库的普通文本答复
         * @param text AI回复内容
         * @return 答复
         */
        private static Answer chat(String text) {
            return new Answer(UserIntentEnum.CHAT.getKey(), text, null, null);
        }

        /**
         * 当前意图是询问商品目标时，设定答复内容为商品目标问题，并设定业务数据为待确认的商品目标。
         * @return 答复
         */
        private static Answer askProductTarget() {
            return new Answer(UserIntentEnum.CHAT.getKey(), RequirementExtractor.PRODUCT_TARGET_QUESTION,
                    AiHistoryContext.PENDING_PRODUCT_TARGET, null);
        }

        /**
         * 可落库的卡片答复
         * @param type 意图
         * @param cards 卡片列表
         * @param ids 卡片对应的业务 ID 列表
         * @return 答复
         */
        private static Answer card(UserIntentEnum type, List<?> cards, List<String> ids) {
            // 将卡片列表和业务 ID 列表转换为 JSON 字符串
            return new Answer(type.getKey(), JsonUtils.convertObj2Json(cards), ids.isEmpty() ? null : JsonUtils.convertObj2Json(ids), null);
        }
    }

    /**
     * 携带稳定的错误码，供执行服务记录故障和生成用户提示。
     */
    public static final class AnswerException extends RuntimeException {
        private final String code;

        private AnswerException(String code, Throwable cause) {
            super(code, cause);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * 模型可返回的意图类型，解析时兼容首尾空白与大小写。
     */
    enum Intent {
        PRODUCT_SEARCH, QUERY_ORDER, REFUND, CANCEL_ORDER, CONFIRM_RECEIPT, PRODUCT_REVIEW, QUERY_LOGISTICS, FAQ, CHAT, CLARIFY;

        @JsonCreator
        public static Intent fromModel(String value) {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        }
    }

    /**
     * 模型提取的意图、商品关键词和订单编号。
     * @param intent 意图
     * @param data 商品关键词
     * @param orderId 订单编号
     * @param orderItemId 订单明细编号
     * @param payOrderId 支付订单编号
     * @param shopping 意图识别模型从用户原话中提取的候选字段
     */
    record IntentResult(Intent intent, String data, String orderId, String orderItemId, String payOrderId, ProposedFields shopping) {
        OrderToolTarget target() {
            return new OrderToolTarget(orderId, orderItemId, payOrderId);
        }
    }

    /**
     * 模型筛出的商品候选，仅包含业务 ID。
     */
    record ProductCandidate(String productId) {}
}
