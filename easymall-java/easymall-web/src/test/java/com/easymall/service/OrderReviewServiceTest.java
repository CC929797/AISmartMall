package com.easymall.service;

import com.easymall.action.*;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.utils.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 从聊天原话到动作快照的契约测试。模型使用替身，不向真实模型发送订单或个人信息。 */
class OrderReviewServiceTest {
    private final AiConversationService conversations = mock(AiConversationService.class);
    private final AiActionService workflow = mock(AiActionService.class);
    private final ChatClient model = mock(ChatClient.class, RETURNS_DEEP_STUBS);
    private final OrderReviewService reviews = new OrderReviewService(null, mock(AiActionMapper.class),
            workflow, conversations, new ObjectMapper(), model);
    private final ActionSnapshot.Item item = new ActionSnapshot.Item("A1", "A1_2", "鱼竿", "3.6米", 1,
            new BigDecimal("19.50"), "a".repeat(64));

    /** 使用实际的聊天 JSON 序列化方式，防止历史消息还原时丢掉明细摘要或金额精度。 */
    private AgentMessage message() {
        var msg = new AgentMessage();
        msg.setUserId("U");
        msg.setConversationId("chat");
        msg.setBizType("review_proposal");
        msg.setStatus(AgentMessageStatusEnum.COMPLETE.getStatus());
        msg.setAssistantMessage(JsonUtils.convertObj2Json(List.of(new OrderReviewService.Card(List.of(item), 5, ""))));
        when(conversations.read("U", 1)).thenReturn(msg);
        return msg;
    }

    /** A05 复制订单页编号产生的换行属于命令，编号后的换行才是正文。 */
    @ParameterizedTest
    @ValueSource(strings = {"我想要评价明细号\r\n A1_2", "我想要评价明细号\nA1_2", "我想要评价订单明细\r\nA1_2",
            "帮我评价订单明细号：\n　A1_2", "评价 A1_2", "我要评价明细号 A1_2"})
    void pastedItemNumber(String command) {
        assertThat(OrderReviewService.parse(command + "\n挺轻的"))
                .isEqualTo(new OrderReviewService.Request(null, "A1_2", null, null, "挺轻的"));
    }

    /** 咨询、否定、导购和无效请求均不能被当成首评授权。 */
    @ParameterizedTest
    @ValueSource(strings = {"确认收货后才能评价吗？", "商品评价有什么要求？", "评价之后还能修改吗？",
            "我不想评价", "我想买一款评价比较好的鱼竿", "修改已经发表的评价", "评价明细号：不存在",
            "选第二件，五星，直接发表", "帮我给鱼竿写一个六星好评", "帮我给鱼竿写一个0星评价"})
    void otherRequests(String question) {
        assertThat(OrderReviewService.parse(question)).isNull();
    }

    @Test void targetsAndExperience() {
        assertThat(OrderReviewService.parse("帮我给刚刚购买的鱼竿写一个五星好评。"))
                .isEqualTo(new OrderReviewService.Request(null, null, "鱼竿", 5, ""));
        assertThat(OrderReviewService.parse("给鱼竿四星好评，握着舒服"))
                .isEqualTo(new OrderReviewService.Request(null, null, "鱼竿", 4, "握着舒服"));
        assertThat(OrderReviewService.parse("评价明细号：A1_2"))
                .isEqualTo(new OrderReviewService.Request(null, "A1_2", null, null, ""));
        assertThat(OrderReviewService.parse("我要评价订单 A1"))
                .isEqualTo(new OrderReviewService.Request("A1", null, null, null, ""));
        assertThat(OrderReviewService.parse("我要评价"))
                .isEqualTo(new OrderReviewService.Request(null, null, null, null, ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"不要帮我写好评", "别给鱼竿写评价", "怎么评价订单", "评价规则是什么", "查看评价", "评价 A1_0", "帮我追评", "帮我找评价好的女装", "确认发表"})
    void noActionForOtherIntents(String text) {
        assertThat(OrderReviewService.parse(text)).isNull();
    }

    /** 未在卡片展示的明细、空正文、非法星级、他人消息均不能进入动作层。 */
    @Test void rejectInvalidDraft() {
        var msg = message();
        for (var draft : List.of(new OrderReviewService.Draft("A1_1", "不错", 5, null),
                new OrderReviewService.Draft("A1_2", " ", 5, null),
                new OrderReviewService.Draft("A1_2", "不错", 0, null),
                new OrderReviewService.Draft("A1_2", "不错", 6, null),
                new OrderReviewService.Draft("A1_2", "字".repeat(301), 4, null))) {
            assertThatThrownBy(() -> reviews.propose("U", 1, draft)).isInstanceOf(BusinessException.class);
        }
        msg.setUserId("B");
        assertThatThrownBy(() -> reviews.propose("U", 1, new OrderReviewService.Draft("A1_2", "不错", 4, null)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(model, workflow);
    }

    /** 两次请求均只是提案，编辑必须指定先前动作，不能覆盖原确认记录。 */
    @Test void draftThenRevision() {
        message();
        reviews.propose("U", 1, new OrderReviewService.Draft("A1_2", "竿子轻", 5, null));
        reviews.propose("U", 1, new OrderReviewService.Draft("A1_2", "略硬", 4, "old"));
        verify(workflow).create("U", "chat", 1, AiActionType.PRODUCT_REVIEW, "A1_2",
                LocalReviewExecutor.snapshot(item, "竿子轻", 5));
        verify(workflow).reviseReview("U", "chat", 1, "A1_2", LocalReviewExecutor.snapshot(item, "略硬", 4), "old");
        verifyNoMoreInteractions(workflow);
        verifyNoInteractions(model);
    }

    /** 允许整理标点，禁止虚构包装体验、改写否定词。模型异常保留原文且不生成待发表动作。 */
    @Test void modelCannotInventFacts() {
        message();
        String original = "轻不滑";
        when(model.prompt().advisors(any(com.easymall.component.LoggerAdvisor.class)).system(anyString()).user(original).call().content())
                .thenReturn("轻，不滑。", "轻，不滑，包装也很好。", "轻，滑。", "", null)
                .thenThrow(new IllegalStateException("模拟超时"));
        assertThat(reviews.polish("U", 1, original)).isEqualTo("轻，不滑。");
        // 虚构体验、删除原字、空串、空响应和超时都必须退回原文。
        for (int i = 0; i < 5; i++) assertThat(reviews.polish("U", 1, original)).isEqualTo(original);
        verifyNoInteractions(workflow);
    }
}
