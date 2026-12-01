package com.easymall.component;

import com.easymall.commonent.RedisComponent;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.configuration.AiStreamCancellation;
import com.easymall.entity.constants.Constants;
import com.easymall.entity.dto.OrderToolTarget;
import com.easymall.entity.dto.ToolResult;
import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.service.AiStageRunner;
import com.easymall.service.AiStageRunner.Phase;
import com.easymall.service.AiTaskRegistry.Execution;
import com.easymall.service.OrderInfoService;
import com.easymall.service.ProductInfoService;
import com.easymall.task.RagDataTask;
import com.easymall.utils.DateUtil;
import com.easymall.utils.JsonUtils;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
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
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 组织一次 AI 回答的业务流程，根据意图选择商品搜索、订单查询、操作指引或普通对话。
 * 每个耗时步骤交给阶段执行器管理取消与超时，最终将响应内容交给 AiExecutionService 落库。
 */
@Component
public class ChatComponent {
    private static final ObjectMapper MODEL_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final MarkdownCodeBlockCleaner MODEL_JSON_CLEANER = new MarkdownCodeBlockCleaner();
    private static final TypeReference<IntentResult> INTENT_RESULT = new TypeReference<>() {};
    private static final TypeReference<List<ProductCandidate>> PRODUCT_CANDIDATES = new TypeReference<>() {};

    @Resource
    private AiHistoryContext historyContext;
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
    private ProductInfoService productInfoService;
    @Resource
    private OrderInfoService orderInfoService;
    @Resource
    private RedisComponent redisComponent;
    @Value("${security.logging.model-summary:false}")
    private boolean modelLogSummary;

    /**
     * 根据结构化意图选择回答分支。每个耗时阶段由执行器检查持久化状态和剩余时间。
     *
     * @param message 已保存的用户消息
     * @param execution 本次执行的取消句柄
     * @param sendChunk 普通问答的正文分片回调
     * @return 完整回答，消息已取消时为空
     */
    public Mono<Answer> answer(AgentMessage message, Execution execution, Consumer<String> sendChunk) {
        // 历史读取属于查询阶段。只加载一次，意图识别和普通问答复用同一份上下文。
        // 限制AI等待历史查询结果时间，如果超出默认的10秒，则查询超时
        return stages.blocking(message, execution, Phase.QUERY, () -> historyContext.load(message))
                // 意图识别属于意图阶段。每个阶段开始前会重新核对活动状态。
                // 如果意图识别超过15分钟，就算超时
                .flatMap(history -> stages.blocking(message, execution, Phase.INTENT, () -> analyzeIntent(message, history))
                        .flatMap(result -> switch (result.intent()) {
                            // 商品搜索
                            case PRODUCT_SEARCH -> searchProduct(message, execution, result.data());
                            // 订单查询
                            case QUERY_ORDER -> stages.blocking(message, execution, Phase.QUERY,
                                    () -> queryOrder(message, result.target()));
                            // 订单操作指导
                            case REFUND, CANCEL_ORDER, CONFIRM_RECEIPT, PRODUCT_REVIEW, QUERY_LOGISTICS ->
                                    Mono.just(orderGuidance(result.intent(), result.target()));
                            // 其他对话
                            case CLARIFY -> Mono.just(Answer.chat("你想找商品、查询订单，还是了解商城规则？可以再说具体一点。"));
                            // 普通对话
                            case CHAT -> chat(message, execution, history, sendChunk);
                        }));
    }

    /**
     * 分析用户意图
     * 先取模型原始响应，再校验 JSON 和意图枚举，分别识别调用故障和格式错误。
     */
    private IntentResult analyzeIntent(AgentMessage message, List<Message> history) {
        String prompt = String.format(getPromptTemplate(PromptTypeEnum.USER_INTENT), message.getUserMessage())
                + "\n如果无法判断用户想做什么，请返回 JSON 对象，intent 为 CLARIFY。"
                + "请仅输出 JSON 对象，字段为 intent、data、orderId、orderItemId、payOrderId，后四项按需提供。";
        // 调用AI大模型获取意图
        String content = call("INTENT_MODEL_FAILED", () -> request().messages(withPrompt(history, prompt)).call().content());
        // 解析模型返回的 JSON 字符串，封装为 IntentResult 意图结果对象
        IntentResult result = parse(content, INTENT_RESULT, "INVALID_INTENT_RESPONSE");
        if (result.intent() == null) {
            throw new AnswerException("INVALID_INTENT_RESPONSE", null);
        }
        return result;
    }

    /**
     * 商品召回、模型筛选和查商品详情作为独立阶段运行。
     * 每个阶段开始前会重新核对活动状态。比如检索期间收到取消，结束检索后不会再发起商品筛选调用。
     */
    private Mono<Answer> searchProduct(AgentMessage message, Execution execution, String keyword) {
        // 用用户原文检索向量库，提取出的关键词用于模型在已召回的商品中筛选。
        String selectionQuery = keyword == null || keyword.isBlank() ? message.getUserMessage() : keyword;
        // 检索商品向量数据库，返回相似度最高的30个商品
        // 如果超出相似检索向量数据库的默认时间，则为超时
        return stages.blocking(message, execution, Phase.RETRIEVAL, () -> retrieve(message.getUserMessage(), RagDataTypeEnum.PRODUCT, 0.45, 30))
                .flatMap(documents -> documents.isEmpty()
                        // 如果检索结果为空，返回空卡片
                        ? Mono.just(Answer.card(UserIntentEnum.PRODUCT_SEARCH, List.of(), List.of()))
                        // 如果检索结果不为空，根据所检索到的Documents和利用关键词调用模型进行商品筛选，并判断在此期间如果筛选商品时间超过40秒则为超时
                        : stages.blocking(message, execution, Phase.GENERATION, () -> selectProducts(documents, selectionQuery))
                                .flatMap(ids -> ids.isEmpty()
                                        ? Mono.just(Answer.card(UserIntentEnum.PRODUCT_SEARCH, List.of(), List.of()))
                                        // 如果筛选结果不为空，把AI筛选出的商品 ID 交给数据库查询，并判断在此期间如果封装成卡片时间超过10秒则为超时
                                        : stages.blocking(message, execution, Phase.QUERY, () -> productCards(ids))));
    }

    /**
     * 把本次召回的文档交给模型筛选，只保留命中候选集的商品 ID。
     */
    private List<String> selectProducts(List<Document> documents, String selectionQuery) {
        // 记录本次召回实际出现的商品 ID，供解析模型响应时校验。
        Set<String> allowedIds = documents.stream().map(document -> document.getMetadata().get("productId"))
                .filter(String.class::isInstance).map(String.class::cast).collect(Collectors.toSet());
        // 拼接提示词信息
        String prompt = String.format(getPromptTemplate(PromptTypeEnum.PRODUCT_SEARCH),
                JsonUtils.convertObj2Json(documents), selectionQuery)
                + "\n请仅输出 JSON 数组。每项只包含 productId 字符串，无匹配商品时输出空数组。";
        // 调用AI大模型进行商品筛选（一次性返回所有结果）
        String content = call("PRODUCT_MODEL_FAILED", () -> request().user(prompt).call().content());
        // 解析模型返回的 JSON 字符串，封装为 ProductCandidate 商品候选对象
        List<ProductCandidate> candidates = parse(content, PRODUCT_CANDIDATES, "INVALID_PRODUCT_RESPONSE");
        // 校验商品候选对象是否为空或 ID 是否为空
        if (candidates.stream().anyMatch(candidate -> candidate == null
                || candidate.productId() == null || candidate.productId().isBlank())) {
            throw new AnswerException("INVALID_PRODUCT_RESPONSE", null);
        }
        // 只采纳本次召回中存在的 ID，并回查数据库确认商品仍在售。
        return candidates.stream().map(ProductCandidate::productId)
                .filter(allowedIds::contains).distinct().toList();
    }

    /**
     * 根据筛选后的 ID 回查当前在售商品，组装一次性返回的商品卡片。
     */
    private Answer productCards(List<String> productIds) {
        ProductInfoQuery query = new ProductInfoQuery();
        query.setProductIdList(productIds);
        query.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        query.setOrderBy("create_time desc");
        //根据筛选出来的商品 ID 查询商品详情
        List<ProductInfo> products = call("PRODUCT_LOOKUP_FAILED", () -> productInfoService.findListByParam(query));

        return Answer.card(UserIntentEnum.PRODUCT_SEARCH, products, products.stream().map(ProductInfo::getProductId).toList());
    }

    /**
     * 按登录用户查询近期订单，可用合法的主订单号缩小范围。
     * */
    private Answer queryOrder(AgentMessage message, OrderToolTarget target) {
        // 校验订单查询参数(三个参数：主订单号、子订单ID、支付订单ID至少要有一个)
        if (target.invalidOrderLookup()) {
            return guidance("INVALID_ARGUMENT", "请输入主订单号，或前往 [我的订单](/my/orders) 查询。");
        }
        OrderInfoQuery query = new OrderInfoQuery();
        query.setOrderTimeStart(DateUtil.getBeforeDay(Constants.LATEST_ORDER_DAYS, DateTimePatternEnum.YYYY_MM_DD.getPattern()));
        query.setOrderTimeEnd(DateUtil.format(new Date(), DateTimePatternEnum.YYYY_MM_DD.getPattern()));
        query.setOrderId(target.orderId());
        query.setUserId(message.getUserId());
        query.setOrderBy("o.order_time desc");
        query.setQueryItems(true);
        query.setExecuteOrderStatusList(new Integer[]{OrderStatusEnum.DELETE.getStatus()});
        List<OrderInfo> orders = call("ORDER_LOOKUP_FAILED", () -> orderInfoService.findListByParam(query));

        return Answer.card(UserIntentEnum.QUERY_ORDER, orders, orders.stream().map(OrderInfo::getOrderId).toList());
    }

    /**
     * 意图状态为订单操作
     * 为订单操作返回可执行的页面指引。
     */
    private Answer orderGuidance(Intent intent, OrderToolTarget target) {
        //TODO: 现在只做指引退款，后续将补充AI退款操作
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
     * 先检索有效的 FAQ，再进入独立的生成阶段。
     * 生成阶段将 FAQ、已整理的会话历史与当前问题一起交给模型。
     */
    private Mono<Answer> chat(AgentMessage message, Execution execution, List<Message> history, Consumer<String> sendChunk) {
        // 检索有效的 FAQ
        // 如果超出相似检索向量数据库的默认时间15秒，则为超时
        return stages.blocking(message, execution, Phase.RETRIEVAL,
                        () -> retrieve(message.getUserMessage(), RagDataTypeEnum.FAQ, 0.5, 15)
                                .stream().map(Document::getText).distinct().collect(Collectors.joining("\n\n")))
                .flatMap(references -> stages.run(message, execution, Phase.GENERATION, () -> {
                    // 拼接提示词：把CHAT的提示词和用户问题添加到历史记录后面
                    List<Message> context = withPrompt(history, String.format(getPromptTemplate(PromptTypeEnum.CHAT),
                            references.isBlank() ? "知识库当中暂无相关内容" : references, message.getUserMessage()));
                    return streamReply(context, sendChunk);
                }));
    }

    /**
     * 流式分片边推送边拼成完整正文，最终使用同一份正文构造落库结果。
     * 达到本地长度上限时，保留允许展示的内容并停止消费上游，以免继续占用模型流。
     * @param context 提示词，包含历史记录、当前问题和CHAT提示词
     * @param sendChunk 推送分片
     */
    private Mono<Answer> streamReply(List<Message> context, Consumer<String> sendChunk) {
        StringBuilder answer = new StringBuilder();
        //获取最大的输出字符数12000
        int maxChars = limits.getMaxOutputChars();

        return AiStreamCancellation.closeConnectionOnCancel(
                // 调用AI大模型进行生成.边生成边输出
                        call("CHAT_MODEL_FAILED", () -> request().messages(context).stream().content()))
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
                .onErrorMap(error -> new AnswerException("CHAT_MODEL_FAILED", error))
                // 直到分片流正常结束，才把累积正文封装成完整回答。
                .then(Mono.fromSupplier(() -> {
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
     */
    private List<Document> retrieve(String query, RagDataTypeEnum type, double threshold, int topK) {
        SearchRequest request = SearchRequest.builder().query(query)
                .filterExpression("dataType=='" + type.getType() + "'")
                .similarityThreshold(threshold).topK(topK).build();
        // 调用向量检索服务，获取候选文档，并校验业务对象的可用状态和索引版本
        // vectorStore.similaritySearch(request), type) 相似检索
        return call("RETRIEVAL_FAILED", () -> ragDataTask.visibleDocuments(vectorStore.similaritySearch(request), type));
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
        String value = redisComponent.getPrompt(type.getKey());
        return value == null || value.isBlank() ? type.getPrompt() : value;
    }

    /**
     * 获取模型请求参数，并配置系统提示词
     * @return 模型请求参数
     */
    private ChatClient.ChatClientRequestSpec request() {
        String systemPrompt = getPromptTemplate(PromptTypeEnum.GLOBAL)
                + "\n聊天只提供查询与操作指引。涉及退款、取消订单、确认收货、评价和物流时，"
                + "请引导用户到我的订单页面。历史记录用于理解对话。"
                + "当前价格、库存和订单状态以本次业务查询结果为准。";
        return chatClient.prompt().system(systemPrompt).advisors(new LoggerAdvisor(modelLogSummary));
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
     */
    public record Answer(String bizType, String text, String bizData, String errorCode) {
        /**
         * 可落库的普通文本答复
         * @param text AI回复内容
         * @return 答复
         */
        private static Answer chat(String text) {
            return new Answer(UserIntentEnum.CHAT.getKey(), text, null, null);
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

    /** 模型可返回的意图类型，解析时兼容首尾空白与大小写。 */
    enum Intent {
        PRODUCT_SEARCH, QUERY_ORDER, REFUND, CANCEL_ORDER, CONFIRM_RECEIPT, PRODUCT_REVIEW, QUERY_LOGISTICS, CHAT, CLARIFY;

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
     */
    record IntentResult(Intent intent, String data, String orderId, String orderItemId, String payOrderId) {
        OrderToolTarget target() {
            return new OrderToolTarget(orderId, orderItemId, payOrderId);
        }
    }

    /**
     * 模型筛出的商品候选，仅包含业务 ID。
     */
    record ProductCandidate(String productId) {}
}
