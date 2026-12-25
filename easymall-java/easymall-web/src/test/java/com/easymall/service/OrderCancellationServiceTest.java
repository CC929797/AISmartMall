package com.easymall.service;

import com.easymall.action.*;
import com.easymall.entity.po.*;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 模拟订单查询边界，检查候选卡只能转成对应的整组提案。真实事务另由 LocalCancellationMySqlIT 覆盖。 */
@SuppressWarnings("unchecked")
class OrderCancellationServiceTest {
    private final OrderInfoMapper<OrderInfo,OrderInfoQuery> orders = mock(OrderInfoMapper.class);
    private final AiActionService actions = mock(AiActionService.class);
    private final AiConversationService conversations = mock(AiConversationService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final OrderCancellationService resolver = new OrderCancellationService(orders,
            mock(AiActionMapper.class), actions, conversations, json);

    /** 两笔订单属于同一支付组。使用稳定的购买明细，避免依赖线上商品和用户。 */
    private OrderInfo pending(String id) {
        OrderInfo o = new OrderInfo();
        o.setUserId("A");
        o.setOrderId(id);
        o.setPayOrderId("P1");
        o.setOrderStatus(0);
        o.setPaymentExpiresAt(new Date(System.currentTimeMillis()+60000));
        o.setAmount(BigDecimal.TEN);
        OrderItem line = new OrderItem();
        line.setProductName("鱼竿");
        line.setOrderItemId(id+"_1");
        line.setItemAmount(BigDecimal.TEN);
        line.setBuyCount(1);
        o.setOrderItemList(List.of(line));
        return o;
    }

    @Test void chooseOnlyFromSavedCandidatesAndShowWholeGroup() throws Exception {
        var a = pending("A1");
        var b = pending("A2");
        var message = new AgentMessage();
        message.setMessageId(123);
        message.setUserId("A");
        message.setConversationId("C");
        when(orders.cancelCandidates("A",null)).thenReturn(List.of(a,b));
        var choices = resolver.prepare(message,null);
        assertThat(choices.candidates()).hasSize(2);
        verifyNoInteractions(actions);
        message.setStatus(2);
        message.setBizType("cancel_proposal");
        message.setAssistantMessage(json.writeValueAsString(List.of(choices)));
        when(conversations.read("A",123)).thenReturn(message);
        assertThatThrownBy(() -> resolver.select("A",123,"outside")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(actions);
        when(orders.cancelCandidates("A","A2")).thenReturn(List.of(b));
        when(orders.cancellationGroup("P1",false)).thenReturn(List.of(a,b));
        var snapshot = LocalCancellationExecutor.snapshot("A","P1",List.of(a,b));
        var view = new AiActionService.View("id",AiActionType.CANCEL_ORDER,AiActionStatus.PENDING_CONFIRMATION,
                Instant.now().plusSeconds(300),snapshot,"PENDING_CONFIRMATION");
        when(actions.create("A","C",123,AiActionType.CANCEL_ORDER,"P1",snapshot)).thenReturn(view);
        assertThat(resolver.select("A",123,"A2").snapshot().items()).hasSize(2);
        verify(actions,never()).confirm(anyString(),anyString());
    }

    @Test void noFallbackOnMissingTargetOrMixedOwnership() {
        var message = new AgentMessage();
        message.setUserId("A");
        assertThatThrownBy(() -> resolver.prepare(message,"missing")).isInstanceOf(BusinessException.class);
        var own = pending("A1");
        var other = pending("B1");
        other.setUserId("B");
        when(orders.cancelCandidates("A","A1")).thenReturn(List.of(own));
        when(orders.cancellationGroup("P1",false)).thenReturn(List.of(own,other));
        assertThatThrownBy(() -> resolver.prepare(message,"A1")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(actions);
    }
}
