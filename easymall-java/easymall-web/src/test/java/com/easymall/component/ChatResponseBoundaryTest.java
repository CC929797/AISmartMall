package com.easymall.component;

import com.easymall.commonent.RedisComponent;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.service.AgentMessageService;
import com.easymall.service.AiConversationService;
import com.easymall.service.AiStageRunner;
import com.easymall.service.AiTaskRegistry.Execution;
import com.easymall.service.OrderInfoService;
import com.easymall.service.ProductInfoService;
import com.easymall.task.RagDataTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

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
        ReflectionTestUtils.setField(component, "productInfoService", products);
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
    void validCandidateIdsAreIntersectedWithRetrievalBeforeLookingUpOnSaleProducts() {
        // 模拟模型返回未召回的 ID 和重复 ID，商品查询只能收到一个有效候选。
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}",
                "[{\"productId\":\"P1\"},{\"productId\":\"outside\"},{\"productId\":\"P1\"}]");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("synthetic", Map.of("productId", "P1"))));
        ProductInfo product = new ProductInfo();
        product.setProductId("P1");
        when(products.findListByParam(any())).thenReturn(List.of(product));
        ChatComponent.Answer answer = component.answer(message, execution, ignored -> {}).block();
        assertThat(answer.bizData()).isEqualTo("[\"P1\"]");
        ArgumentCaptor<ProductInfoQuery> query = ArgumentCaptor.forClass(ProductInfoQuery.class);
        verify(products).findListByParam(query.capture());
        assertThat(query.getValue().getProductIdList()).containsExactly("P1");
    }

    @Test
    void nullProductCandidateBecomesAStructuredFailure() {
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}", "[null]");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT)))
                .thenReturn(List.of(new Document("synthetic", Map.of("productId", "P1"))));
        assertThatThrownBy(() -> component.answer(message, execution, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_PRODUCT_RESPONSE");
        verifyNoInteractions(products);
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
