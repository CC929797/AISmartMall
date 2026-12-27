package com.easymall.service;

import com.easymall.action.*;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.RefundRequestMapper;
import com.easymall.refund.RefundLine;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 只验证用户明确提出的退款请求、候选选择及历史恢复，真实金额和渠道幂等由隔离库测试覆盖。 */
class OrderRefundServiceTest {
    private final RefundRequestMapper requests = mock(RefundRequestMapper.class);
    private final AiActionMapper actions = mock(AiActionMapper.class);
    private final AiActionService workflow = mock(AiActionService.class);
    private final AiConversationService conversations = mock(AiConversationService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final OrderRefundService service = new OrderRefundService(requests, actions, workflow, conversations, json);

    /** 这些文本不允许退化为查询本人全部可退订单，尤其不能将无效的明细号截成主单号。 */
    @ParameterizedTest
    @ValueSource(strings = {"退款政策是什么", "怎么申请退款", "不要给我退款", "取消退款", "查询退款进度",
            "退款 A1_0", "退款 A1_1 A1_2", "申请退款10元", "帮我退一件", "明细 A1 退款", "退款 A1_1_2", "确认退款"})
    void neverProposeForQuestionOrInvalidTarget(String raw) {
        assertThat(OrderRefundService.parse(raw)).isNull();
    }

    /** 咨询、已提交的退款进度和导购中的数字不能被部分退款规则接管，保留原有问答入口。 */
    @ParameterizedTest
    @ValueSource(strings = {"退款政策是什么？", "怎么申请退款？", "退款金额怎么算？", "可以只退一件吗？",
            "帮我看看退款进度", "退款10元多久到账？", "怎么取消退款？", "帮我找10元以内的鱼竿", "不要退款，查退款进度"})
    void questionsRemainAvailableToTheNormalRouter(String raw) {
        var input = OrderRefundService.resolve(raw);
        assertThat(input.target()).isNull();
        assertThat(input.clarification()).isNull();
    }

    /** 纯数字主单号与带单位的退款金额含义不同，全角字符转换也不能破坏合法明细的下划线。 */
    @Test void validRefundIdentifiersRemainActionable() {
        var order = OrderRefundService.resolve("退款 123456");
        assertThat(order.target().orderId()).isEqualTo("123456");
        assertThat(order.clarification()).isNull();
        var line = OrderRefundService.resolve("给明细 Ａ１＿２ 申请退款！");
        assertThat(line.target().orderItemId()).isEqualTo("A1_2");
        assertThat(line.clarification()).isNull();
    }

    @Test void explicitTargetsNeverBroadenIntoAnUnrestrictedLookup() {
        assertThat(OrderRefundService.parse("我要退款").orderId()).isNull();
        assertThat(OrderRefundService.parse("帮我退款一下，明细号是 A1_2").orderItemId()).isEqualTo("A1_2");
        assertThat(OrderRefundService.parse("我要申请订单 A1 的退款").orderId()).isEqualTo("A1");
        var msg = message("请帮我给商品明细 A1_1 申请退款！");
        var target = OrderRefundService.parse(msg.getUserMessage());
        assertThat(target.orderItemId()).isEqualTo("A1_1");
        assertThatThrownBy(() -> service.prepare(msg, target)).isInstanceOf(BusinessException.class);
        verify(requests, only()).refundableLines("U", null, "A1_1", false);
        verifyNoInteractions(workflow);
    }

    /** 历史卡片保存的是候选白名单。重查时仍须读取本人订单事实，不能拿卡片上曾展示的价格提交。 */
    @Test void selectOnlyDisplayedLineAndRestoreOriginalAction() throws Exception {
        var msg = message("帮我申请退款");
        var first = new RefundLine("A1", "A1_1", "甲", "小", 1, BigDecimal.ONE, "a".repeat(64));
        var second = new RefundLine("A1", "A1_2", "乙", "大", 2, BigDecimal.TEN, "b".repeat(64));
        when(requests.refundableLines("U", null, null, false)).thenReturn(List.of(first, second));
        var card = service.prepare(msg, OrderRefundService.parse(msg.getUserMessage()));
        assertThat(card.candidates()).hasSize(2);
        msg.setAssistantMessage(json.writeValueAsString(List.of(card)));
        when(conversations.read("U", 1)).thenReturn(msg);
        when(conversations.read("X", 1)).thenReturn(msg);
        assertThatThrownBy(() -> service.select("X", 1, "A1_2")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.select("U", 1, "A1_3")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.select("U", 1, "A1_2")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(workflow);
        when(requests.refundableLines("U", null, "A1_2", false)).thenReturn(List.of(second));
        var view = new AiActionService.View("id", AiActionType.REFUND, AiActionStatus.PENDING_CONFIRMATION, null, second.snapshot(), null);
        when(workflow.create("U", "C", 1, AiActionType.REFUND, "A1_2", second.snapshot())).thenReturn(view);
        assertThat(service.select("U", 1, "A1_2")).isEqualTo(view);
        var saved = mock(AiActionRequest.class);
        when(saved.actionType()).thenReturn(AiActionType.REFUND);
        when(saved.actionId()).thenReturn("id");
        when(actions.byMessage("U", 1)).thenReturn(saved);
        when(workflow.get("U", "id")).thenReturn(view);
        assertThat(service.select("U", 1, "A1_1")).isEqualTo(view);
        verify(workflow, times(1)).create(any(), any(), anyInt(), any(), any(), any());
        verify(workflow, never()).confirm(any(), any());
    }

    private AgentMessage message(String raw) {
        var msg = new AgentMessage();
        msg.setMessageId(1);
        msg.setUserId("U");
        msg.setConversationId("C");
        msg.setStatus(AgentMessageStatusEnum.COMPLETE.getStatus());
        msg.setBizType(UserIntentEnum.REFUND_PROPOSAL.getKey());
        msg.setUserMessage(raw);
        return msg;
    }
}
