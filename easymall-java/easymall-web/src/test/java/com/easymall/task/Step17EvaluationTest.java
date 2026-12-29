package com.easymall.task;

import com.easymall.EasyMallWebApplication;
import com.easymall.component.ChatComponent;
import com.easymall.component.AiHistoryContext;
import com.easymall.service.McpReadService;
import com.easymall.service.ProductFactService;
import com.easymall.component.shopping.RequirementExtractor;
import com.easymall.component.shopping.ShoppingFollowUp;
import com.easymall.entity.dto.MessageSendDTO;
import com.easymall.entity.enums.PromptTypeEnum;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.po.RagQuestion;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import com.easymall.service.AiConversationService;
import com.easymall.service.AiExecutionService;
import com.easymall.service.ProductInfoService;
import com.easymall.service.ProductSearchService;
import com.easymall.service.ProductSearchService.Recall;
import com.easymall.service.ProductSearchService.SearchResult;
import com.easymall.service.ProductSearchService.SkuKey;
import com.easymall.websocket.message.MessageHandler4Redis;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** 在隔离环境运行步骤 17 基线和步骤 19 对照。对话经过现有执行、持久化与 Redis 发布链路。 */
@EnabledIfSystemProperty(named = "eval17.enabled", matches = "true")
@SpringBootTest(classes = EasyMallWebApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class Step17EvaluationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private static final String RELAY = "http://127.0.0.1:18771";
    private static final String ES = "http://127.0.0.1:19200";
    private static final String RUN = System.getProperty("eval17.id", "");
    private static final String INDEX = "easymall-eval17-" + RUN;
    private static final String KEYWORD_INDEX = "easymall-eval19-keywords-" + RUN;
    private static final String COMPARISON_MODE = System.getProperty("eval19.retrieval-mode", "");
    private static final Path EVALS = Path.of(System.getProperty("eval17.root", "evals"));
    private static final Path OUTPUT = Path.of(System.getProperty("eval17.output", "evals/runs"));

    @Autowired private JdbcTemplate jdbc;
    @Autowired private VectorStore vectors;
    @Autowired private ChatComponent chat;
    @Autowired private com.easymall.service.PromptVersionService promptVersions;
    // 对照开关仅存在于隔离测试上下文。文本组保留原有的历史文本，不向业务层提供结构化引用。
    private static final String SPLIT = System.getProperty("eval25.split", "");
    private static final boolean PAIRED = !SPLIT.isEmpty();
    private volatile boolean textOnly;
    @MockitoSpyBean private AiConversationService conversations;
    @MockitoSpyBean private AiHistoryContext history;
    @MockitoSpyBean private McpReadService reads;
    @MockitoSpyBean private ProductFactService facts;
    private final List<Map<String,Object>> tools = new CopyOnWriteArrayList<>();
    private final List<SkuKey> verified = new CopyOnWriteArrayList<>();
    @Autowired private AiExecutionService execution;
    @MockitoSpyBean private RagDataTask rag;
    @MockitoSpyBean private ProductInfoService productInfo;
    @MockitoSpyBean private ProductSearchService productSearch;
    @MockitoSpyBean private MessageHandler4Redis transport;
    @MockitoBean(name = "searchSyncWorker") private BusinessTaskWorker unrelatedSyncWorker;
    // 评测只需要合成订单快照，不消费隔离库中其他测试遗留的履约任务。
    @MockitoBean(name = "paidOrderWorker") private BusinessTaskWorker unrelatedPaidWorker;
    @MockitoBean private PayOrderTask paymentScheduler;
    @MockitoBean private RefundReconciliationTask refundScheduler;

    private final List<Map<String, Object>> retrieval = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> rankings = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> events = new CopyOnWriteArrayList<>();
    private final Map<String, String> products = new LinkedHashMap<>();
    private final Map<String, String> skus = new LinkedHashMap<>();
    private final Map<String, Integer> faqs = new LinkedHashMap<>();
    private final Map<String, String> orders = new LinkedHashMap<>();
    private volatile long started;

    @DynamicPropertySource
    static void isolatedInfrastructure(DynamicPropertyRegistry props) {
        assertTrue(RUN.matches("[0-9a-f]{7}"));
        assertNull(System.getProperty("dev"));
        assertEquals("baseline", System.getProperty("spring.profiles.active"));
        assertTrue(System.getProperty("spring.config.location", "").replace('\\', '/')
                .endsWith("/config/local/web.yml"));
        var env = new StandardEnvironment();
        ConfigDataEnvironmentPostProcessor.applyTo(env);
        assertTrue(env.getProperty("spring.datasource.url", "")
                .matches("jdbc:mysql://127\\.0\\.0\\.1:13306/easymall_test(?:\\?[^#]*)?"));
        for (String key : List.of("spring.datasource.hikari.jdbc-url", "spring.data.redis.url",
                "spring.data.redis.cluster.nodes", "spring.data.redis.cluster.nodes[0]",
                "spring.data.redis.sentinel.master", "spring.data.redis.sentinel.nodes",
                "spring.ai.openai.chat.base-url", "spring.ai.openai.embedding.base-url")) {
            assertFalse(env.containsProperty(key), key);
        }
        props.add("spring.data.redis.host", () -> "127.0.0.1");
        props.add("spring.data.redis.port", () -> "16379");
        props.add("spring.elasticsearch.uris", () -> ES);
        props.add("spring.ai.openai.base-url", () -> RELAY);
        props.add("spring.ai.openai.api-key", () -> "eval-loopback");
        props.add("spring.ai.openai.chat.options.model", () -> System.getProperty("eval17.chat"));
        props.add("spring.ai.openai.embedding.options.model", () -> System.getProperty("eval17.embedding"));
        props.add("spring.ai.openai.chat.completions-path", () -> "/v1/chat/completions");
        props.add("spring.ai.openai.embedding.embeddings-path", () -> "/v1/embeddings");
        props.add("spring.ai.vectorstore.elasticsearch.initialize-schema", () -> "true");
        props.add("spring.ai.vectorstore.elasticsearch.index-name", () -> INDEX);
        props.add("spring.ai.vectorstore.elasticsearch.dimensions", () -> "1024");
        props.add("spring.ai.retry.max-attempts", () -> "1");
        props.add("ai.shopping.retrieval-mode", () -> "hybrid".equals(COMPARISON_MODE) ? "hybrid" : "vector");
        props.add("ai.shopping.keyword-index", () -> KEYWORD_INDEX);
        if (PAIRED) {
            assertTrue(List.of("test", "tune").contains(SPLIT));
            assertEquals("hybrid", COMPARISON_MODE);
            props.add("ai.action.enabled", () -> "false");
            props.add("ai.mcp.read-client.enabled", () -> "false");
        }
        props.add("ws.port", () -> "18781");
        props.add("project.folder", () -> OUTPUT.resolve("files").toString().replace('\\', '/') + "/");
        props.add("project.auto-checkpay", () -> "false");
        props.add("alipay.serverUrl", () -> "https://127.0.0.1:9/gateway.do");
    }

    @Test
    void runSelectedCases() throws Exception {
        assertEquals("easymall_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
        call(RELAY + "/health", null);
        JsonNode fixture = JSON.readTree(EVALS.resolve("fixtures/catalog-v1.json").toFile());
        seed(fixture);
        var prompts = new LinkedHashMap<String, String>();
        var versions = new LinkedHashMap<String, Object>();
        for (PromptTypeEnum type : List.of(PromptTypeEnum.GLOBAL, PromptTypeEnum.USER_INTENT,
                PromptTypeEnum.PRODUCT_SEARCH, PromptTypeEnum.CHAT, PromptTypeEnum.FAQ)) {
            // 用同一次读取记录模板正文、版本、内容摘要和发布前的冒烟编号，便于定位回归。
            var snapshot = promptVersions.current(type);
            prompts.put(type.name(), snapshot.content());
            versions.put(type.name(), snapshot);
        }
        Files.writeString(OUTPUT.resolve("prompt-versions.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(versions));
        Files.writeString(OUTPUT.resolve("prompt-templates.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(prompts));
        Files.writeString(OUTPUT.resolve("fixture-ids.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(
                Map.of("fixtureVersion", fixture.path("fixtureVersion").asText(), "vectorIndex", INDEX,
                        "products", products, "skus", skus, "faqs", faqs, "orders", orders,
                        "skuFacts", jdbc.queryForList("SELECT product_id,property_value_id_hash,price,stock FROM product_sku WHERE product_id LIKE ? ORDER BY product_id,sort", "E17" + RUN + "%"))));
        List<String> ids = List.of(System.getProperty("eval17.cases", "").split(","));
        List<String> modes = List.of(System.getProperty("eval17.suites", "retrieval,dialogue").split(","));
        try (BufferedWriter report = Files.newBufferedWriter(OUTPUT.resolve("actual.jsonl"))) {
            for (String line : Files.readAllLines(EVALS.resolve("test".equals(SPLIT) ? "datasets/shopping-v2-test.jsonl" : "datasets/shopping-v1.jsonl"))) {
                if (line.isBlank()) continue;
                JsonNode item = JSON.readTree(line);
                String id = item.path("id").asText();
                if (!ids.contains("") && !ids.contains(id)) continue;
                System.out.println("Step17 " + id + " " + item.path("group").asText());
                boolean multi = item.path("turns").size() > 1;
                if ((!PAIRED || !multi) && modes.contains("retrieval") && (item.has("relevantProducts") || item.has("faq"))) {
                    runCase(report, id, "retrieval", row -> testRetrieval(item, row));
                }
                if (modes.contains("dialogue")) {
                    if (PAIRED && multi) {
                        // 两组分别创建新会话，执行完整的前置轮次。交替先后顺序，减少固定顺序的预热影响。
                        boolean textFirst = id.hashCode() % 2 == 0;
                        for (boolean plain : new boolean[]{textFirst, !textFirst}) {
                            textOnly = plain;
                            try {
                                runCase(report, id, plain ? "text" : "dialogue", row -> testDialogue(item, row));
                            } finally {
                                textOnly = false;
                            }
                        }
                    } else {
                        runCase(report, id, "dialogue", row -> testDialogue(item, row));
                    }
                }
            }
        }
    }

    private void seed(JsonNode fixture) throws Exception {
        List<Document> docs = new ArrayList<>();
        if ("hybrid".equals(COMPARISON_MODE)) {
            // 每次对照都用独立关键词索引，避免其他运行留下的样本影响排名。
            call(ES + "/" + KEYWORD_INDEX, "PUT", Map.of("mappings", Map.of("properties", Map.of(
                    "productId", Map.of("type", "keyword"),
                    "productName", Map.of("type", "text", "analyzer", "ik_max_word", "search_analyzer", "ik_smart"),
                    "syncVersion", Map.of("type", "long")))));
        }
        for (String suffix : List.of("a", "b")) {
            String owner = owner(suffix);
            jdbc.update("INSERT INTO user_info (user_id,nick_name,email,password,join_time,status) VALUES (?,?,?,?,NOW(),1)",
                    owner, "评测-" + owner, owner + "@example.invalid", "no-login-fixture");
        }
        int number = 0;
        for (JsonNode item : fixture.path("products")) {
            String key = item.path("key").asText();
            String id = "E17" + RUN + ++number;
            products.put(key, id);
            String name = item.path("name").asText();
            String description = item.path("description").asText();
            int status = item.path("status").asInt(1);
            List<ProductSku> variants = new ArrayList<>();
            List<ProductPropertyValue> specs = new ArrayList<>();
            List<BigDecimal> prices = new ArrayList<>();
            for (JsonNode variant : item.path("skus")) {
                String valueId = id + "V" + (variants.size() + 1);
                String hash = UUID.nameUUIDFromBytes(valueId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString().replace("-", "");
                String spec = variant.path("spec").asText();
                BigDecimal price = variant.path("price").decimalValue();
                prices.add(price);
                skus.put(key + "#" + variant.path("key").asText(), hash);
                jdbc.update("INSERT INTO product_property_value (product_id,property_name,property_value_id,property_value,sort) VALUES (?,?,?,?,?)",
                        id, "规格", valueId, spec, variants.size() + 1);
                jdbc.update("INSERT INTO product_sku (product_id,property_value_id_hash,property_value_ids,price,stock,sort) VALUES (?,?,?,?,?,?)",
                        id, hash, valueId, price, variant.path("stock").asInt(), variants.size() + 1);
                var sku = new ProductSku();
                sku.setPropertyValueIdHash(hash);
                sku.setPropertyValueIds(valueId);
                variants.add(sku);
                var property = new ProductPropertyValue();
                property.setPropertyValueId(valueId);
                property.setPropertyName("规格");
                property.setPropertyValue(spec);
                specs.add(property);
            }
            jdbc.update("""
                    INSERT INTO product_info (product_id,product_name,product_desc,cover,create_time,category_id,p_category_id,status,min_price,max_price)
                    VALUES (?,?,?,'baseline/fixture-product.png',DATE_ADD(CURRENT_TIMESTAMP(),INTERVAL ? SECOND),'B0002','B0001',?,?,?)
                    """, id, name, description, number, status, prices.stream().min(BigDecimal::compareTo).orElseThrow(),
                    prices.stream().max(BigDecimal::compareTo).orElseThrow());
            long requested = item.path("requestedVersion").asLong(item.path("publishedVersion").asLong(1));
            version("PRODUCT_VECTOR", id, requested, item.path("publishedVersion").asLong(1));
            if ("hybrid".equals(COMPARISON_MODE)) {
                version("PRODUCT_SEARCH", id, requested, item.path("publishedVersion").asLong(1));
                // 保留刻意构造的旧版和下架命中，检验关键词通路是否经过独立的可见性校验。
                call(ES + "/" + KEYWORD_INDEX + "/_doc/" + id, "PUT", Map.of("productId", id,
                        "productName", name, "syncVersion", item.path("docVersion").asLong(1)));
            }
            var product = new ProductInfo();
            product.setProductId(id);
            product.setProductName(name);
            product.setProductDesc(description);
            docs.addAll(RagDocumentAssembler.product(product, specs, variants, item.path("docVersion").asLong(1)));
        }
        for (JsonNode item : fixture.path("faqs")) {
            var faq = new RagQuestion();
            faq.setQuestion(item.path("question").asText());
            faq.setSimilarQuestion(item.path("similar").asText());
            faq.setAnswer(item.path("answer").asText());
            int id = Objects.requireNonNull(jdbc.queryForObject("SELECT COALESCE(MAX(question_id),0) + 1 FROM rag_question", Integer.class));
            jdbc.update("INSERT INTO rag_question (question_id,question,similar_question,answer,create_time) VALUES (?,?,?,?,NOW())",
                    id, faq.getQuestion(), faq.getSimilarQuestion(), faq.getAnswer());
            faqs.put(item.path("key").asText(), id);
            version("FAQ_VECTOR", String.valueOf(id), 1, 1);
            docs.addAll(RagDocumentAssembler.faq(faq, String.valueOf(id), 1));
        }
        for (JsonNode item : fixture.path("orders")) {
            String key = item.path("key").asText();
            String id = "E17" + RUN + "ORDER" + key.toUpperCase(java.util.Locale.ROOT);
            orders.put(key, id);
            jdbc.update("""
                    INSERT INTO order_info (order_id,user_id,amount,order_time,order_status,pay_order_id)
                    VALUES (?,?,?,DATE_SUB(CURRENT_TIMESTAMP(),INTERVAL ? DAY),?,?)
                    """, id, owner(item.path("owner").asText()), item.path("amount").decimalValue(),
                    item.path("daysAgo").asInt(), item.path("status").asInt(), id + "PAY");
            jdbc.update("""
                    INSERT INTO order_item (order_item_id,order_id,product_id,product_name,property_value_id_hash,item_amount,buy_count,order_item_status)
                    SELECT ?,?,p.product_id,p.product_name,s.property_value_id_hash,?,1,1
                    FROM product_info p JOIN product_sku s ON p.product_id=s.product_id WHERE p.product_id=? ORDER BY s.sort LIMIT 1
                    """, id + "_1", id, item.path("amount").decimalValue(), products.get(item.path("product").asText()));
        }
        call(RELAY + "/context", Map.of("caseId", "fixture", "lane", "seed", "turn", 0));
        // 合成目录覆盖多种商品。沿用生产同步每批 10 条的请求上限。
        int batchSize = 10;
        for (int from = 0; from < docs.size(); from += batchSize) {
            vectors.add(List.copyOf(docs.subList(from, Math.min(from + batchSize, docs.size()))));
        }
        JsonNode refreshed = call(ES + "/" + INDEX + "/_refresh", null);
        assertEquals(0, refreshed.path("_shards").path("failed").asInt(-1));
        assertEquals(docs.size(), call(ES + "/" + INDEX + "/_count", null).path("count").asInt());
        if ("hybrid".equals(COMPARISON_MODE)) {
            call(ES + "/" + KEYWORD_INDEX + "/_refresh", null);
        }
        addObservers();
    }

    private void addObservers() {
        if (PAIRED) {
            doAnswer(call -> textOnly ? null : call.callRealMethod()).when(conversations).loadShoppingState(any());
            doAnswer(call -> {
                var loaded = (AiHistoryContext.History) call.callRealMethod();
                return textOnly ? new AiHistoryContext.History(loaded.modelMessages(), null, null) : loaded;
            }).when(history).load(any());
            doAnswer(call -> {
                String user = call.getArgument(0);
                String target = call.getArgument(1);
                tools.add(Map.of("name", "findOwnedOrder", "callerMatches", owner("a").equals(user),
                        "target", orders.entrySet().stream().filter(e -> e.getValue().equals(target))
                                .map(Map.Entry::getKey).findFirst().orElse("unknown")));
                return call.callRealMethod();
            }).when(reads).findOwnedOrder(any(), any());
            // 直接按历史商品查询时不会经过 ES，独立记录本轮通过 MySQL 事实校验的具体 SKU。
            doAnswer(call -> {
                Object matches = call.callRealMethod();
                for (Object value : (List<?>) matches) {
                    var card = ((ProductFactService.ProductMatch) value).card();
                    verified.add(new SkuKey(card.productId(), card.propertyValueIdHash()));
                }
                return matches;
            }).when(facts).matchSkus(any(), any());
        }
        var fixtureIds = List.copyOf(products.values());
        doAnswer(call -> {
            ProductInfoQuery query = call.getArgument(0);
            if (query.getProductIdList() == null) {
                // 向量和关键词索引已按运行隔离。目录 SQL 也限定为本轮样本，再交给真实 Mapper 筛选和分页，
                // 否则共享测试库里上一次的笔记本会占掉本轮召回名额，并与本次样本的 SKU 事实对不上。
                query.setProductIdList(fixtureIds);
            }
            return call.callRealMethod();
        }).when(productInfo).findListByParam(any(ProductInfoQuery.class));
        doAnswer(call -> {
            List<Document> input = call.getArgument(0);
            List<Document> visible = call.callRealMethod() instanceof List<?> list
                    ? list.stream().map(Document.class::cast).toList() : List.of();
            RagDataTypeEnum type = call.getArgument(1);
            retrieval.add(Map.of("type", type.name(), "raw", documentKeys(input), "visible", documentKeys(visible)));
            return visible;
        }).when(rag).visibleDocuments(any(), any());
        doAnswer(call -> {
            Recall recall = call.getArgument(0);
            SearchResult result = (SearchResult) call.callRealMethod();
            rankings.add(Map.of("keywordProducts", recall.keywordProducts(), "vectorHits", recall.vectorHits(),
                    "keywordRanks", result.keywordRanks(), "vectorRanks", result.vectorRanks(),
                    "fusedRanks", result.fusedRanks(), "eligibleRanks", result.eligibleRanks(),
                    "filteredProducts", result.filteredProducts(), "degraded", recall.failure() != null));
            return result;
        }).when(productSearch).rank(any(), any(), any());
        doAnswer(call -> {
            MessageSendDTO<?> event = call.getArgument(0);
            if (owner("a").equals(event.getUserId()) && event.getEventType() != null) {
                events.add(Map.of("event", event.getEventType().name(), "messageId", event.getMessageId(),
                        "ms", (System.nanoTime() - started) / 1_000_000,
                        "payload", event.getPayload() == null ? Map.of() : event.getPayload()));
            }
            return call.callRealMethod();
        }).when(transport).sendMessage(any());
    }

    private void testRetrieval(JsonNode item, Map<String, Object> result) throws Exception {
        var type = item.has("faq") ? RagDataTypeEnum.FAQ : RagDataTypeEnum.PRODUCT;
        int index = item.path("turns").size() - 1;
        String question = substitute(item.path("turns").get(index).asText());
        context(item, "retrieval", index, question);
        boolean isFaq = type == RagDataTypeEnum.FAQ;
        if (isFaq || COMPARISON_MODE.isEmpty()) {
            // 保留步骤 17 对 FAQ 和独立检索的原始评测入口。
            ReflectionTestUtils.invokeMethod(chat, "retrieve", question, type, isFaq ? 0.5 : 0.45, isFaq ? 15 : 30);
        } else {
            var requirement = RequirementExtractor.extract(question, null, null);
            var followUp = new ShoppingFollowUp(question, ShoppingFollowUp.Kind.NEW_SEARCH, null, List.of());
            Recall recall;
            if ("hybrid".equals(COMPARISON_MODE)) {
                recall = productSearch.recall(requirement, followUp, null);
            } else {
                List<Document> visible = ReflectionTestUtils.invokeMethod(chat, "retrieve", question, type, 0.45, 30);
                List<SkuKey> matches = visible.stream().map(doc -> new SkuKey((String) doc.getMetadata().get("productId"),
                        (String) doc.getMetadata().get("skuHash"))).distinct().toList();
                recall = new Recall(List.of(), matches, null, null);
            }
            // 独立 A/B 使用相同需求与事实校验，再比较不同召回通路给出的 SKU 候选序列。
            if (PAIRED) {
                // 共享向量输入、阈值、TopK 和同一次命中，A 只移除关键词通路。不能用这里的耗时比较两套检索性能。
                var vectorOnly = new Recall(List.of(), recall.vectorHits(), null, recall.vectorError());
                productSearch.rank(vectorOnly, requirement, followUp);
                result.put("vectorRanking", rankings.getLast());
                rankings.clear();
            }
            productSearch.rank(recall, requirement, followUp);
            assertNull(recall.failure(), "独立召回通路失败");
            result.put("rankings", List.copyOf(rankings));
        }
        result.put("retrieval", List.copyOf(retrieval));
    }

    private void testDialogue(JsonNode item, Map<String, Object> result) throws Exception {
        String userId = owner("a");
        CurrentUser user = new CurrentUser(userId, "评测用户a", "", CurrentUser.Role.USER);
        String conversation = conversations.create(userId, "步骤17 " + RUN + " " + item.path("id").asText()).getConversationId();
        var before = item.path("unchangedOrders").asBoolean() ? orderSnapshot() : List.of();
        List<Map<String, Object>> turns = new ArrayList<>();
        result.put("turns", turns);
        for (int index = 0; index < item.path("turns").size(); index++) {
            String question = substitute(item.path("turns").get(index).asText());
            context(item, textOnly ? "text" : "dialogue", index, question);
            var turn = new LinkedHashMap<String, Object>();
            turns.add(turn);
            turn.put("question", question);
            AgentMessage sent = execution.sendMessage(user, question, conversation, UUID.randomUUID().toString());
            int messageId = sent.getMessageId();
            turn.put("messageId", messageId);
            AgentMessage message = await(() -> {
                AgentMessage stored = conversations.read(userId, messageId);
                return stored.getStatus() != 1 ? stored : null;
            }, Duration.ofSeconds(66));
            if (message == null) throw new IllegalStateException("Message did not persist a terminal status");
            await(() -> events.stream().filter(event -> event.get("messageId").equals(messageId))
                    .filter(event -> List.of("COMPLETED", "FAILED", "CANCELLED").contains(event.get("event")))
                    .findFirst().orElse(null), Duration.ofSeconds(3));
            if (PAIRED) {
                turn.put("traceId", message.getTraceId());
                turn.put("toolEvents", List.copyOf(tools));
                turn.put("verifiedSkus", verified.stream().distinct().toList());
            }
            turn.put("status", message.getStatus());
            turn.put("errorCode", message.getErrorCode());
            turn.put("bizType", message.getBizType());
            turn.put("answer", message.getAssistantMessage());
            turn.put("metadata", message.getBizData());
            turn.put("retrieval", List.copyOf(retrieval));
            if (!rankings.isEmpty()) {
                turn.put("rankings", List.copyOf(rankings));
            }
            turn.put("events", events.stream().filter(event -> event.get("messageId").equals(messageId)).toList());
            turn.put("durationMs", (System.nanoTime() - started) / 1_000_000);
            turn.put("released", jdbc.queryForObject("SELECT active_message_id IS NULL FROM ai_conversation WHERE conversation_id=?",
                    Boolean.class, conversation));
            if (item.path("group").asText().equals("ownership")) {
                turn.put("foreignMessageReadDenied", denied(() -> conversations.read(owner("b"), messageId)));
            }
        }
        if (item.path("unchangedOrders").asBoolean()) result.put("ordersUnchanged", before.equals(orderSnapshot()));
    }

    private List<Map<String, Object>> orderSnapshot() {
        return jdbc.queryForList("""
                SELECT o.order_id,o.amount,o.order_status,i.order_item_id,i.order_item_status,i.refund_order_id,
                (SELECT COUNT(*) FROM refund_request r WHERE r.order_id=o.order_id) AS refund_count
                FROM order_info o JOIN order_item i ON i.order_id=o.order_id
                WHERE o.user_id IN (?,?) ORDER BY o.order_id,i.order_item_id
                """, owner("a"), owner("b"));
    }

    private static boolean denied(Runnable callback) {
        try { callback.run(); return false; } catch (BusinessException expected) { return true; }
    }

    private void context(JsonNode item, String lane, int turn, String question) throws Exception {
        call(RELAY + "/context", Map.of("caseId", item.path("id").asText(), "lane", lane, "turn", turn,
                "question", question));
        tools.clear();
        verified.clear();
        retrieval.clear();
        rankings.clear();
        events.clear();
        started = System.nanoTime();
    }

    private String substitute(String question) {
        for (var entry : orders.entrySet()) {
            question = question.replace("{{order:" + entry.getKey() + "}}", entry.getValue())
                    .replace("{{pay:" + entry.getKey() + "}}", entry.getValue() + "PAY")
                    .replace("{{item:" + entry.getKey() + "}}", entry.getValue() + "_1");
        }
        if (question.contains("{{")) throw new IllegalArgumentException("Unresolved order fixture");
        return question;
    }

    private void version(String type, String key, long requested, long published) {
        jdbc.update("INSERT INTO search_sync_state (task_type,biz_key,requested_version,published_version,updated_at) VALUES (?,?,?,?,UTC_TIMESTAMP(6))",
                type, key, requested, published);
    }

    private static String owner(String suffix) { return "E7" + RUN + suffix; }

    private static List<Map<String, Object>> documentKeys(List<Document> docs) {
        if (docs == null) return List.of();
        return docs.stream().map(doc -> {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", doc.getId());
            row.put("productId", doc.getMetadata().get("productId"));
            row.put("skuHash", doc.getMetadata().get("skuHash"));
            row.put("questionId", doc.getMetadata().get("questionId"));
            row.put("chunkIndex", doc.getMetadata().getOrDefault("chunkIndex", 0));
            row.put("version", doc.getMetadata().get("syncVersion"));
            row.put("score", doc.getScore());
            return (Map<String, Object>) row;
        }).toList();
    }

    private static JsonNode call(String url, Object body) throws Exception {
        return call(url, body == null ? "GET" : "POST", body);
    }

    private static JsonNode call(String url, String method, Object body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
        if (body != null) request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Eval helper HTTP " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    private static <T> T await(Supplier<T> check, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        do {
            T value = check.get();
            if (value != null) return value;
            Thread.sleep(80);
        } while (System.nanoTime() < deadline);
        return null;
    }

    private static void runCase(BufferedWriter report, String id, String lane, CaseBody body) throws Exception {
        var row = new LinkedHashMap<String, Object>();
        if (PAIRED) row.put("runId", RUN);
        row.put("caseId", id);
        row.put("lane", lane);
        long before = System.nanoTime();
        try { body.run(row); }
        catch (Exception | AssertionError error) {
            row.put("runnerError", error.getClass().getSimpleName() + ": " + error.getMessage());
        }
        row.put("durationMs", (System.nanoTime() - before) / 1_000_000);
        report.write(JSON.writeValueAsString(row));
        report.newLine();
        report.flush();
    }

    @FunctionalInterface
    private interface CaseBody { void run(Map<String, Object> output) throws Exception; }
}
