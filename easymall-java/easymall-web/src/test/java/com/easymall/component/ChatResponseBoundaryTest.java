package com.easymall.component;

import com.easymall.commonent.RedisComponent;
import com.easymall.entity.enums.RagDataTypeEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.service.AgentMessageService;
import com.easymall.service.OrderInfoService;
import com.easymall.service.ProductInfoService;
import com.easymall.task.RagDataTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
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

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(component, "chatClient", client);
        ReflectionTestUtils.setField(component, "redisComponent", mock(RedisComponent.class));
        ReflectionTestUtils.setField(component, "agentMessageService", messages);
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
        message.setUserMessage("synthetic");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "not json", "{\"intent\":\"GLOBAL\"}", "{\"intent\":null}", "{\"intent\":\"CHAT\"} []"})
    void malformedIntentStopsBeforeRetrieval(String body) {
        when(call.content()).thenReturn(body);
        assertThatThrownBy(() -> component.answer(message, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_INTENT_RESPONSE");
        verifyNoInteractions(vectors, products, orders);
    }

    @Test
    void emptyProductRetrievalIsASuccessfulEmptyCardWithoutASecondModelCall() {
        when(call.content()).thenReturn("{\"intent\":\"product_search\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.PRODUCT))).thenReturn(List.of());
        ChatComponent.Answer answer = component.answer(message, ignored -> {}).block();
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
        ChatComponent.Answer answer = component.answer(message, ignored -> {}).block();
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
        assertThatThrownBy(() -> component.answer(message, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("INVALID_PRODUCT_RESPONSE");
        verifyNoInteractions(products);
    }

    @Test
    void vectorFailureIsDifferentFromEmptyRetrieval() {
        when(call.content()).thenReturn("{\"intent\":\"PRODUCT_SEARCH\"}");
        when(vectors.similaritySearch(any(org.springframework.ai.vectorstore.SearchRequest.class)))
                .thenThrow(new IllegalStateException("synthetic vector error"));
        assertThatThrownBy(() -> component.answer(message, ignored -> {}).block())
                .isInstanceOf(ChatComponent.AnswerException.class).hasMessage("RETRIEVAL_FAILED");
        verifyNoInteractions(products);
    }

    @Test
    void completedTextAndContextAreKeptSeparateFromLiveChunks() {
        when(call.content()).thenReturn("{\"intent\":\"CHAT\"}");
        when(rag.visibleDocuments(any(), eq(RagDataTypeEnum.FAQ))).thenReturn(List.of());
        when(stream.content()).thenReturn(Flux.just("part ", "two"));
        List<String> chunks = new ArrayList<>();
        ChatComponent.Answer answer = component.answer(message, chunks::add).block();
        assertThat(chunks).containsExactly("part ", "two");
        assertThat(answer.text()).isEqualTo("part two");
        // 意图识别和普通回答都只读取当前消息之前的已完成历史。
        ArgumentCaptor<AgentMessageQuery> query = ArgumentCaptor.forClass(AgentMessageQuery.class);
        verify(messages, times(2)).findListByParam(query.capture());
        assertThat(query.getAllValues()).allSatisfy(value -> {
            assertThat(value.getStatus()).isEqualTo(2);
            assertThat(value.getMaxMessageId()).isEqualTo(122);
        });
    }

    @Test
    void orderLookupStillUsesAuthenticatedOwnerAndInvalidTargetProducesGuidance() {
        when(call.content()).thenReturn("{\"intent\":\"QUERY_ORDER\"}",
                "{\"intent\":\"QUERY_ORDER\",\"payOrderId\":\"PAY123\"}");
        when(orders.findListByParam(any())).thenReturn(List.of());
        assertThat(component.answer(message, ignored -> {}).block().bizType()).isEqualTo("query_order");
        assertThat(component.answer(message, ignored -> {}).block().errorCode()).isEqualTo("INVALID_ARGUMENT");
        verify(orders).findListByParam(argThat(query -> query.getUserId().equals(message.getUserId())));
    }
}
