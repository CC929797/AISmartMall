package com.easymall.component;

import com.easymall.commonent.RedisComponent;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.ProductPropertyValueQuery;
import com.easymall.entity.query.SysCategoryQuery;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.service.AgentMessageService;
import com.easymall.service.AiConversationService;
import com.easymall.service.AiStageRunner;
import com.easymall.service.AiTaskRegistry.Execution;
import com.easymall.service.OrderInfoService;
import com.easymall.service.ProductFactService;
import com.easymall.service.ProductInfoService;
import com.easymall.service.ProductSkuService;
import com.easymall.service.SysCategoryService;
import com.easymall.task.RagDataTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用模拟模型和向量库验证意图解析、商品筛选以及历史上下文边界。 */
class ChatResponseBoundaryTest {
    private final ChatComponent component = new ChatComponent();
    private final ChatClient client = mock(ChatClient.class);
    private final ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);
    private final ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
    private final ChatClient.StreamResponseSpec stream = mock(ChatClient.StreamResponseSpec.class);
    private final AgentMessageService messages = mock(AgentMessageService.class);
    private final VectorStore vectors = mock(VectorStore.class);
    private final RagDataTask rag = mock(RagDataTask.class);
    private final ProductInfoService products = mock(ProductInfoService.class);
    private final ProductSkuService skus = mock(ProductSkuService.class);
    private final SysCategoryService categories = mock(SysCategoryService.class);
    @SuppressWarnings("unchecked")
    private final ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> properties = mock(ProductPropertyValueMapper.class);
    private final OrderInfoService orders = mock(OrderInfoService.class);
    private final AgentMessage message = new AgentMessage();
    private final Execution execution = mock(Execution.class);
    private final AiConversationService conversations = mock(AiConversationService.class);
    private final AiExecutionProperties limits = new AiExecutionProperties();
    private final AiStageRunner stages = new AiStageRunner(conversations, limits);

    @BeforeEach
    void setUp() {
        when(conversations.isExecutionActive(message)).thenReturn(true);
        ReflectionTestUtils.setField(component, "stages", stages);
        ReflectionTestUtils.setField(component, "limits", limits);
        ReflectionTestUtils.setField(component, "chatClient", client);
        ReflectionTestUtils.setField(component, "redisComponent", mock(RedisComponent.class));
        ReflectionTestUtils.setField(component, "historyContext", new AiHistoryContext(messages, products, orders, 2048));
        ReflectionTestUtils.setField(component, "vectorStore", vectors);
        ReflectionTestUtils.setField(component, "ragDataTask", rag);
        ReflectionTestUtils.setField(component, "productFacts", new ProductFactService(products, skus, properties, categories));
        ReflectionTestUtils.setField(component, "orderInfoService", orders);
        when(client.prompt()).thenReturn(request);
        when(request.call()).thenReturn(call);
        when(request.stream()).thenReturn(stream);
        when(messages.findListByParam(any())).thenReturn(List.of());
        message.setUserId("INPUT00001");
        message.setMessageId(123);
        message.setConversationId("3a01f379-f981-4abb-a17f-4fcd91593ffc");
        message.setUserMessage("synthetic");
        message.setExecutionDeadlineAt(Date.from(Instant.now().plusSeconds(30)));
    }

    @AfterEach
    void stopWorkers() {
        stages.close();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "not json", "{\"intent\":\"GLOBAL\"}", "{\"intent\":null}", "{\"intent\":\"CHAT\"} []"})
    void malformedIntentStopsBeforeRetrieval(String body) {
        when(call.content()).thenReturn(body);
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_INTENT_RESPONSE");
        verifyNoInteractions(vectors, products, orders);
    }

    @Test
    void emptyProductRetrievalIsASuccessfulEmptyCardWithoutASecondModelCall() {
        when(call.content()).thenReturn("{\"intent\":\"product_search\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(List.of());
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizType()).isEqualTo("product_search");
        assertThat(answer.text()).isEqualTo("[]");
        verify(call).content();
        verifyNoInteractions(products);
    }

    @Test
    void selectionCanOnlyReturnQualifiedCandidatesWithoutDuplicates() {
        // 模拟模型返回未召回的 ID 和重复 ID，卡片只能包含已校验的候选。
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}",
                "[{\"productId\":\"P1\"},{\"productId\":\"outside\"},{\"productId\":\"P1\"}]");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("synthetic", Map.of("productId", "P1"))));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "商品", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "SKU1", "80", 1)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"P1\"]");
        ArgumentCaptor<ProductInfoQuery> query = ArgumentCaptor.forClass(ProductInfoQuery.class);
        verify(products).findListByParam(query.capture());
        assertThat(query.getValue().getProductIdList()).containsExactly("P1");
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"SKU1\"", "\"price\":80");
    }

    @Test
    void nullProductCandidateBecomesAStructuredFailure() {
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}", "[null]");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("synthetic", Map.of("productId", "P1"))));
        when(products.findListByParam(any())).thenReturn(List.of(product("P1", "商品", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("P1", "SKU1", "80", 1)));
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_PRODUCT_RESPONSE");
        verify(skus).findListByParam(any());
    }

    @Test
    void p07UsesLiveSkuAndCatalogPurposeWithoutModelSelection() {
        message.setUserMessage("推荐5000元以内、有货、适合写 Java 代码的笔记本。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}", "[]");
        retrieved("DEV", "AIR");
        when(products.findListByParam(any())).thenReturn(List.of(product("DEV", "星桥 Dev14 笔记本", "适合 Java 开发"),
                product("AIR", "星桥 Air13 笔记本", "出差办公")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("DEV", "DEV16", "4699", 8), sku("DEV", "DEV32", "5599", 5),
                sku("AIR", "AIR16", "4299", 12)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"DEV\"]");
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"DEV16\"", "\"price\":4699", "\"factsReadAt\"")
                .doesNotContain("DEV32", "5599");
        verify(call).content();
        verify(skus).findListByParam(argThat(query -> query.getProductIdList().equals(List.of("DEV", "AIR"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "想买云杉 Duo14 笔记本，只要5000元以内当前有货的规格。",
            "找有货的杉羽 Office14 笔记本，我急着用。"
    })
    void p08AndP09CannotRecommendAnUnavailableRequestedModel(String question) {
        message.setUserMessage(question);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        retrieved("DUO", "OFFICE", "DEV");
        when(products.findListByParam(any())).thenReturn(List.of(product("DUO", "云杉 Duo14 笔记本", ""),
                product("OFFICE", "杉羽 Office14 笔记本", ""), product("DEV", "星桥 Dev14 笔记本", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("DUO", "DUO8", "3999", 0), sku("DUO", "DUO16", "6299", 5),
                sku("OFFICE", "OFFICE8", "3299", 0), sku("DEV", "DEV16", "4699", 8)));
        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
        verify(call).content();
    }

    @Test
    void p10KeepsASupportedBudgetAndStockEvenWhenTheModelFlagsThemAsUnsupported() {
        message.setUserMessage("找100元以内有货的静音无线鼠标。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"unsupportedSpec\":\"100元以内有货\"}}");
        retrieved("MOUSE");
        when(categories.findListByParam(any())).thenAnswer(invocation -> {
            SysCategoryQuery query = invocation.getArgument(0);
            assertThat(query.getConvert2Tree()).isFalse();
            return List.of();
        });
        when(products.findListByParam(any())).thenReturn(List.of(product("MOUSE", "北角 TrackM2 鼠标", "无线静音鼠标")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("MOUSE", "WHITE", "89", 21)));
        assertThat(component.answer(message, execution, ignored -> {}).block().text())
                .contains("\"propertyValueIdHash\":\"WHITE\"", "无线、静音");
        verify(categories).findListByParam(any());
    }

    @ParameterizedTest
    @CsvSource(value = {
            "功能配置|功能配置|干湿两用|仅干剃",
            "刀头数量|刀头数量|三刀头|双刀头",
            "颜色|颜色分类|蓝色|黑色",
            "底座颜色分类|底座颜色分类|银色|白色"
    }, delimiter = '|')
    void catalogAttributesMustMatchTheSameSkuAsBudgetAndStock(String property, String catalogName,
                                                               String wanted, String other) {
        message.setUserMessage("找200元以内有货的" + wanted + "剃须刀。");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"category":"剃须刀","property":"%s","value":"%s","unsupportedSpec":"%s"}}
                """.formatted(property, wanted, wanted));
        retrieved("RAZOR");
        when(products.findListByParam(any())).thenReturn(List.of(product("RAZOR", "便携剃须刀", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("RAZOR", "OTHER", "129", 4), sku("RAZOR", "MATCH", "199", 4),
                sku("RAZOR", "EXPENSIVE", "259", 4), sku("RAZOR", "SOLDOUT", "149", 0)));
        when(properties.selectList(any())).thenReturn(List.of(specification("RAZOR", "OTHER", catalogName, other),
                specification("RAZOR", "MATCH", catalogName, wanted), specification("RAZOR", "EXPENSIVE", catalogName, wanted),
                specification("RAZOR", "SOLDOUT", catalogName, wanted)));

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"MATCH\"", "\"price\":199", catalogName, wanted)
                .doesNotContain("OTHER", "EXPENSIVE", "SOLDOUT");
        verify(call).content();
    }

    @Test
    void aValueUnderADifferentCatalogAttributeDoesNotQualify() {
        message.setUserMessage("找三刀头的剃须刀。");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"category":"剃须刀","property":"刀头数量","value":"三刀头"}}
                """);
        retrieved("RAZOR");
        when(products.findListByParam(any())).thenReturn(List.of(product("RAZOR", "便携剃须刀", "三刀头")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("RAZOR", "WRONG", "199", 4)));
        when(properties.selectList(any())).thenReturn(List.of(specification("RAZOR", "WRONG", "款式", "三刀头")));

        assertThat(component.answer(message, execution, ignored -> {}).block().text()).isEqualTo("[]");
        verify(call).content();
    }

    @Test
    void anUnsupportedModelValueForAnExplicitPropertyPromptsClarification() {
        message.setUserMessage("找刀头数量为三刀头的剃须刀。");
        when(call.content()).thenReturn("""
                {"intent":"PRODUCT_SEARCH","shopping":{"property":"刀头数量","value":"四刀头"}}
                """);

        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();

        assertThat(answer.bizType()).isEqualTo("chat");
        assertThat(answer.text()).contains("规格名称和具体要求");
        verifyNoInteractions(vectors, products, skus);
    }

    @ParameterizedTest
    @CsvSource(value = {
            "星桥 Dev14 笔记本要32GB内存和1TB硬盘的规格。|DEV|星桥 Dev14 笔记本|16GB / 512GB|32GB / 1TB",
            "找溪行 River270 的2.7米鱼竿。|ROD|溪行 River270 鱼竿|3.6米 / 伸缩款|270厘米 / 伸缩款",
            "还是刚才那款，给我32GB的。|DEV|星桥 Dev14 笔记本|16GB / 512GB|32GB / 1TB"
    }, delimiter = '|')
    void p14P15AndP17ExposeTheExactSku(String question, String id, String name, String otherSpec, String requestedSpec) {
        message.setUserMessage(question);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("找一台 " + name, "旧商品卡片", "product_search", "[\"" + id + "\"]")));
        retrieved(id);
        when(products.findListByParam(any())).thenReturn(List.of(product(id, name, "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku(id, "OTHER", "199", 1), sku(id, "MATCHED", "299", 6)));
        when(properties.selectList(any())).thenReturn(List.of(specification(id, "OTHER", otherSpec), specification(id, "MATCHED", requestedSpec)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.text()).contains("\"propertyValueIdHash\":\"MATCHED\"", requestedSpec, "\"price\":299").doesNotContain(otherSpec);
        verify(call).content();
    }

    @Test
    void p16AppliesTheNewBudgetAndStockWithoutRetainingTheOldTarget() {
        message.setUserMessage("太贵了，换一台5000元以内有货的笔记本。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\",\"shopping\":{\"model\":\"Render16\"}}");
        when(messages.findListByParam(any())).thenReturn(List.of(round("先帮我找星桥 Render16 笔记本。", "旧商品卡片", "product_search", "[\"PRO\"]")));
        retrieved("PRO", "DUO", "DEV", "OFFICE", "AIR");
        when(products.findListByParam(any())).thenReturn(List.of(product("PRO", "星桥 Render16 笔记本", ""), product("DUO", "云杉 Duo14 笔记本", ""),
                product("DEV", "星桥 Dev14 笔记本", ""), product("OFFICE", "杉羽 Office14 笔记本", ""), product("AIR", "星桥 Air13 笔记本", "")));
        when(skus.findListByParam(any())).thenReturn(List.of(sku("PRO", "PRO32", "7999", 7), sku("DUO", "DUO8", "3999", 0),
                sku("DUO", "DUO16", "6299", 5), sku("DEV", "DEV16", "4699", 8), sku("DEV", "DEV32", "5599", 5),
                sku("OFFICE", "OFFICE8", "3299", 0), sku("AIR", "AIR16", "4299", 12)));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"DEV\",\"AIR\"]");
        assertThat(answer.text()).contains("DEV16", "AIR16").doesNotContain("PRO32", "DUO8", "OFFICE8", "DEV32");
    }

    @Test
    void conflictingBudgetClarifiesBeforeRetrieval() {
        message.setUserMessage("想买办公电脑，预算要 6000 至 5000 元。");
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizType()).isEqualTo("chat");
        assertThat(answer.text()).contains("确认预算范围");
        verifyNoInteractions(vectors, products, skus);
    }

    private void retrieved(String... ids) {
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(java.util.Arrays.stream(ids)
                .map(id -> new Document(id, Map.of("productId", id))).toList());
    }

    private static ProductInfo product(String id, String name, String description) {
        ProductInfo product = new ProductInfo();
        product.setProductId(id);
        product.setProductName(name);
        product.setProductDesc(description);
        product.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        return product;
    }

    private static ProductSku sku(String product, String hash, String price, int stock) {
        ProductSku sku = new ProductSku();
        sku.setProductId(product);
        sku.setPropertyValueIdHash(hash);
        sku.setPropertyValueIds("VALUE" + hash);
        sku.setPrice(new BigDecimal(price));
        sku.setStock(stock);
        return sku;
    }

    private static ProductPropertyValue specification(String product, String hash, String text) {
        return specification(product, hash, "规格", text);
    }

    private static ProductPropertyValue specification(String product, String hash, String name, String text) {
        ProductPropertyValue spec = new ProductPropertyValue();
        spec.setProductId(product);
        spec.setPropertyValueId("VALUE" + hash);
        spec.setPropertyName(name);
        spec.setPropertyValue(text);
        return spec;
    }

    @Test
    void vectorFailureIsDifferentFromEmptyRetrieval() {
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(vectors.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenThrow(new IllegalStateException("synthetic vector error"));
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("RETRIEVAL_FAILED");
        verifyNoInteractions(products);
    }

    @Test
    void completedTextAndContextAreKeptSeparateFromLiveChunks() {
        when(call.content()).thenReturn("{\"intent\":\"CHAT\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.FAQ))).thenReturn(List.of());
        when(stream.content()).thenReturn(Flux.just("part ", "two"));
        List<String> chunks = new ArrayList<>();
        ChatComponent.Answer answer = component.answer(message, execution, chunks::add).block();
        assertThat(chunks).containsExactly("part ", "two");
        assertThat(answer.text()).isEqualTo("part two");
        // 意图识别和普通回答共享本会话在当前消息之前的已完成历史。
        ArgumentCaptor<AgentMessageQuery> query = ArgumentCaptor.forClass(AgentMessageQuery.class);
        verify(messages).findListByParam(query.capture());
        assertThat(query.getAllValues()).allSatisfy(value -> {
            assertThat(value.getStatus()).isEqualTo(2);
            assertThat(value.getMaxMessageId()).isEqualTo(122);
            assertThat(value.getConversationId()).isEqualTo(message.getConversationId());
            assertThat(value.getUserId()).isEqualTo(message.getUserId());
            assertThat(value.getSimplePage().getStart()).isZero();
        });
    }

    /** 在召回结束后的下一次状态查询返回已取消，验证商品二次筛选不会调用模型。 */
    @Test
    void cancellationBetweenRetrievalAndRerankingPreventsAnotherModelCall() {
        when(conversations.isExecutionActive(message)).thenReturn(true, true, true, false);
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        List<Document> documents = List.of(new Document("synthetic", Map.of("productId", "P1")));
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(documents);
        assertThat(component.answer(message, execution, ignored -> {}).block()).isNull();
        verify(call).content();
        verifyNoInteractions(products);
    }

    /** 模拟正文达到上限后上游仍持续生成，核对本地截断、取消信号和表情字符边界。 */
    @Test
    void streamedTextIsCappedAndUpstreamIsCancelledWithoutSplittingUnicode() {
        limits.setMaxOutputChars(3);
        when(call.content()).thenReturn("{\"intent\":\"CHAT\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.FAQ))).thenReturn(List.of());
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(stream.content()).thenReturn(Flux.just("甲乙", "😀后面").concatWith(Flux.never())
                .doOnCancel(() -> cancelled.set(true)));
        List<String> chunks = new ArrayList<>();
        assertThat(component.answer(message, execution, chunks::add).block().text()).isEqualTo("甲乙");
        assertThat(chunks).containsExactly("甲乙");
        assertThat(cancelled).isTrue();
    }

    @Test
    void orderLookupStillUsesAuthenticatedOwnerAndInvalidTargetProducesGuidance() {
        when(call.content()).thenReturn("{\"intent\":\"QUERY_ORDER\"}",
                "{\"intent\":\"QUERY_ORDER\",\"payOrderId\":\"PAY123\"}");
        when(orders.findListByParam(any())).thenReturn(List.of());
        assertThat(component.answer(message, execution, ignored -> {}).block().bizType()).isEqualTo("query_order");
        assertThat(component.answer(message, execution, ignored -> {}).block().errorCode()).isEqualTo("INVALID_ARGUMENT");
        verify(orders).findListByParam(argThat(query -> query.getUserId().equals(message.getUserId())));
    }

    @Test
    void historyUsesWholeRoundsAndDropsTheOldestWhenOverBudget() {
        AgentMessage recent = round("新问题", "新回答", "chat", null);
        AgentMessage older = round("旧问题", "很长的旧回答".repeat(200), "chat", null);
        when(messages.findListByParam(any())).thenReturn(List.of(recent, older));
        assertThat(new AiHistoryContext(messages, products, orders, 50).load(message))
                .extracting(Message::getText).containsExactly("新问题", "新回答");
    }

    @Test
    void historyUsesOnlyLiveProductsAndOwnedOrdersWithoutOldCardPayloads() {
        ProductInfo available = new ProductInfo();
        available.setProductId("P1");
        OrderInfo owned = new OrderInfo();
        owned.setUserId(message.getUserId());
        owned.setOrderId("O1");
        OrderInfo foreign = new OrderInfo();
        foreign.setUserId("OTHER00001");
        foreign.setOrderId("O2");
        when(messages.findListByParam(any())).thenReturn(List.of(
                round("商品", "旧商品价格", "product_search", "[\"P1\",\"P2\"]"),
                round("订单", "旧订单详情", "query_order", "[\"O1\",\"O2\"]")));
        when(products.findListByParam(any())).thenReturn(List.of(available));
        when(orders.findListByParam(any())).thenReturn(List.of(owned, foreign));
        List<Message> history = new AiHistoryContext(messages, products, orders, 2048).load(message);
        assertThat(history).extracting(Message::getText)
                .containsExactly("订单", "可引用订单ID [\"O1\"]", "商品", "可引用商品ID [\"P1\"]");
        verify(products).findListByParam(argThat(query -> query.getStatus().equals(ProductStatusEnum.ON_SALE.getStatus())));
        verify(orders).findListByParam(argThat(query -> message.getUserId().equals(query.getUserId())
                && List.of(query.getExecuteOrderStatusList()).contains(OrderStatusEnum.DELETE.getStatus())));
    }

    private static AgentMessage round(String question, String answer, String type, String ids) {
        AgentMessage message = new AgentMessage();
        message.setUserMessage(question);
        message.setAssistantMessage(answer);
        message.setBizType(type);
        message.setBizData(ids);
        return message;
    }
}
