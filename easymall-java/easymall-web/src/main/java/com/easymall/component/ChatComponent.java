package com.easymall.component;

import com.easymall.commonent.RedisComponent;
import com.easymall.entity.constants.Constants;
import com.easymall.entity.dto.OrderToolTarget;
import com.easymall.entity.dto.ToolResult;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.SimplePage;
import com.easymall.service.AgentMessageService;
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
import org.springframework.ai.chat.messages.AssistantMessage;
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
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 识别用户意图并执行对应的查询或回答，供 AI 执行服务统一处理最终结果。
 */
@Component
public class ChatComponent {
    private static final ObjectMapper MODEL_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final MarkdownCodeBlockCleaner MODEL_JSON_CLEANER = new MarkdownCodeBlockCleaner();
    private static final TypeReference<IntentResult> INTENT_RESULT = new TypeReference<>() {};
    private static final TypeReference<List<ProductCandidate>> PRODUCT_CANDIDATES = new TypeReference<>() {};

    @Resource
    private AgentMessageService agentMessageService;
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
     * 根据结构化意图选择回答分支。意图识别结束后，先检查消息是否已经取消。
     *
     * @param message 已保存的用户消息
     * @param sendChunk 普通问答的正文分片回调
     * @return 完整回答，消息已取消时为空
     */
    public Mono<Answer> answer(AgentMessage message, Consumer<String> sendChunk) {
        // AI回答的步骤：
        // 1.分析用户意图
        // 2.根据意图执行对应的操作
        // 3.返回AI的回答
        return Mono.fromCallable(() -> analyzeIntent(message)).flatMap(result -> {
            // 在Redis中查询是否取消了消息
            if (redisComponent.hasCancelMessage(message.getUserId(), message.getMessageId())) {
                return Mono.empty();
            }
            // 根据识别的意图执行对应的操作
            return switch (result.intent()) {
                // 搜索商品
                case PRODUCT_SEARCH -> Mono.fromCallable(() -> searchProduct(message, result.data()));
                // 查询订单
                case QUERY_ORDER -> Mono.fromCallable(() -> queryOrder(message, result.target()));
                // 订单操作(退款、取消订单、确认收货、商品评价、查询物流)
                case REFUND, CANCEL_ORDER, CONFIRM_RECEIPT, PRODUCT_REVIEW, QUERY_LOGISTICS ->
                        Mono.just(orderGuidance(result.intent(), result.target()));
                // 其他情况
                case CLARIFY -> Mono.just(Answer.chat("你想找商品、查询订单，还是了解商城规则？可以再说具体一点。"));
                // 普通对话
                case CHAT -> chat(message, sendChunk);
            };
        });
    }

    /**
     * 分析用户意图
     * 先取模型原始响应，再校验 JSON 和意图枚举，分别识别调用故障和格式错误。
     */
    private IntentResult analyzeIntent(AgentMessage message) {
        String prompt = String.format(getPromptTemplate(PromptTypeEnum.USER_INTENT), message.getUserMessage())
                + "\n如果无法判断用户想做什么，请返回 JSON 对象，intent 为 CLARIFY。"
                + "请仅输出 JSON 对象，字段为 intent、data、orderId、orderItemId、payOrderId，后四项按需提供。";
        // 获取历史消息
        List<Message> history = getHistoryMessages(message, prompt);
        // 调用AI大模型获取意图
        String content = call("INTENT_MODEL_FAILED", () -> request().messages(history).call().content());
        // 解析模型返回的 JSON 字符串，封装为 IntentResult 意图结果对象
        IntentResult result = parse(content, INTENT_RESULT, "INVALID_INTENT_RESPONSE");
        if (result.intent() == null) {
            throw new AnswerException("INVALID_INTENT_RESPONSE", null);
        }
        return result;
    }

    /**
     * 搜索商品
     * @param message 用户消息
     * @param keyword 搜索关键词
     * @return 搜索结果
     */
    private Answer searchProduct(AgentMessage message, String keyword) {
        // 用用户原文检索向量库，提取出的关键词用于模型在已召回的商品中筛选。
        String selectionQuery = keyword == null || keyword.isBlank() ? message.getUserMessage() : keyword;
        // 对用户原文进行向量检索，获取候选商品，检索增强，过滤掉无关商品
        List<Document> documents = retrieve(message.getUserMessage(), RagDataTypeEnum.PRODUCT, 0.45, 30);
        if (documents.isEmpty()) {
            return Answer.card(UserIntentEnum.PRODUCT_SEARCH, List.of(), List.of());
        }
        // 过滤出候选商品中，用户原文中提到的商品 ID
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
        List<String> productIds = candidates.stream().map(ProductCandidate::productId)
                .filter(allowedIds::contains).distinct().toList();
        if (productIds.isEmpty()) {
            return Answer.card(UserIntentEnum.PRODUCT_SEARCH, List.of(), List.of());
        }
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
     * 拼接有效的 FAQ 与历史消息，边推送正文分片边累积完整回答。
     */
    private Mono<Answer> chat(AgentMessage message, Consumer<String> sendChunk) {
        // 根据用户消息检索有效的 FAQ
        String references = retrieve(message.getUserMessage(), RagDataTypeEnum.FAQ, 0.5, 15)
                .stream().map(Document::getText).distinct().collect(Collectors.joining("\n\n"));
        if (references.isBlank()) {
            references = "知识库当中暂无相关内容";
        }
        // 获取历史消息
        List<Message> history = getHistoryMessages(message,
                String.format(getPromptTemplate(PromptTypeEnum.CHAT), references, message.getUserMessage()));

        // 调用AI大模型进行对话，最后返回完整回答
        return call("CHAT_MODEL_FAILED", () -> request().messages(history).stream().content())
                .filter(text -> !text.isEmpty())
                .doOnNext(sendChunk)
                .collect(StringBuilder::new, StringBuilder::append)
                .onErrorMap(error -> new AnswerException("CHAT_MODEL_FAILED", error))
                .map(answer -> {
                    if (answer.toString().isBlank()) {
                        throw new AnswerException("EMPTY_CHAT_RESPONSE", null);
                    }
                    return Answer.chat(answer.toString());
                });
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
                + "请引导用户到我的订单页面。只能陈述已获得的查询结果。";
        return chatClient.prompt().system(systemPrompt).advisors(new LoggerAdvisor(modelLogSummary));
    }

    /**
     * 获取历史消息
     * 取本人在当前消息之前的最近十条已完成记录，再按对话发生顺序交给模型。
     */
    private List<Message> getHistoryMessages(AgentMessage current, String prompt) {
        AgentMessageQuery query = new AgentMessageQuery();
        query.setUserId(current.getUserId());
        query.setMaxMessageId(current.getMessageId() - 1);
        query.setStatus(AgentMessageStatusEnum.COMPLETE.getStatus());
        query.setOrderBy("message_id desc");
        query.setSimplePage(new SimplePage(1, Constants.LENGTH_10));
        List<AgentMessage> history = agentMessageService.findListByParam(query);
        List<Message> context = new ArrayList<>();
        history.stream().sorted(Comparator.comparingInt(AgentMessage::getMessageId)).forEach(message -> {
            String reply = message.getAssistantMessage();
            String type = message.getBizType();
            if (message.getBizData() != null && (Objects.equals(type, UserIntentEnum.PRODUCT_SEARCH.getKey())
                    || Objects.equals(type, UserIntentEnum.QUERY_ORDER.getKey()))) {
                // 卡片历史使用商品或订单 ID，减少传给模型的内容。
                reply = message.getBizData();
            }
            if (reply != null && !reply.isBlank()) {
                context.add(new UserMessage(message.getUserMessage()));
                context.add(new AssistantMessage(reply));
            }
        });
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
        private static Answer chat(String text) {
            return new Answer(UserIntentEnum.CHAT.getKey(), text, null, null);
        }

        private static Answer card(UserIntentEnum type, List<?> cards, List<String> ids) {
            return new Answer(type.getKey(), JsonUtils.convertObj2Json(cards),
                    ids.isEmpty() ? null : JsonUtils.convertObj2Json(ids), null);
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
