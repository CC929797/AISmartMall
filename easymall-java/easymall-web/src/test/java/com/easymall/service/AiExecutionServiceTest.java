package com.easymall.service;

import com.easymall.commonent.RedisComponent;
import com.easymall.component.ChatComponent;
import com.easymall.component.ChatComponent.Answer;
import com.easymall.entity.dto.MessageSendDTO;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import com.easymall.websocket.ChannelContextUtils;
import com.easymall.websocket.message.MessageHandler;
import com.easymall.websocket.message.MessageHandler4Redis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用模拟依赖验证 AI 消息终态、推送顺序和取消竞争。 */
class AiExecutionServiceTest {
    private static final CurrentUser OWNER = new CurrentUser("INPUT00001", "synthetic", null, CurrentUser.Role.USER);
    private static final int MESSAGE_ID = 12;

    private final AiConversationService conversations = mock(AiConversationService.class);
    private final ChatComponent chat = mock(ChatComponent.class);
    private final RedisComponent redis = mock(RedisComponent.class);
    private final MessageHandler transport = mock(MessageHandler.class);
    private AiExecutionService service;
    private AgentMessage accepted;

    @BeforeEach
    void setUp() {
        accepted = message(OWNER.userId(), 1, null);
        when(conversations.accept(eq(OWNER.userId()), isNull(), isNull(), eq("question"), any()))
                .thenReturn(new AiConversationService.Acceptance(accepted, true));
        when(conversations.finish(same(accepted), any(), nullable(String.class),
                anyString(), nullable(String.class), nullable(String.class))).thenReturn(true);
        service = new AiExecutionService(conversations, chat, redis, transport, 10);
    }

    @Test
    void springSelectsTheRedisTransportEvenWithAnotherMessageHandler() {
        try (var context = new AnnotationConfigApplicationContext()) {
            // 注册已构造的测试替身，让 Spring 只装配待验证的执行服务和 Redis 消息处理器。
            var beans = context.getBeanFactory();
            beans.registerSingleton("aiConversationService", conversations);
            beans.registerSingleton("chatComponent", chat);
            beans.registerSingleton("redisComponent", redis);
            beans.registerSingleton("redissonClient", mock(RedissonClient.class));
            beans.registerSingleton("channelContextUtils", mock(ChannelContextUtils.class));
            beans.registerSingleton("otherMessageHandler", transport);
            context.register(MessageHandler4Redis.class, AiExecutionService.class);
            context.refresh();
            assertThat(ReflectionTestUtils.getField(context.getBean(AiExecutionService.class), "transport"))
                    .isSameAs(context.getBean("messageHandler4Redis"));
        }
    }

    @Test
    void repeatedAcceptanceReturnsStoredMessageWithoutStartingTheModel() {
        when(conversations.accept(eq(OWNER.userId()), eq(accepted.getConversationId()), eq("request"), eq("question"), any()))
                .thenReturn(new AiConversationService.Acceptance(accepted, false));

        assertThat(service.sendMessage(OWNER, "question", accepted.getConversationId(), "request")).isSameAs(accepted);
        verifyNoInteractions(chat, redis, transport);
    }

    @Test
    void completesInTheDatabaseBeforePublishingTheFullAnswer() {
        when(chat.answer(same(accepted), any())).thenReturn(Mono.just(new Answer("chat", "whole reply", null, null)));
        AtomicBoolean persisted = new AtomicBoolean();
        when(conversations.finish(accepted, AgentMessageStatusEnum.COMPLETE,
                "chat", "whole reply", null, null)).thenAnswer(call -> { persisted.set(true); return true; });
        doAnswer(call -> {
            assertThat(persisted).isTrue();
            return null;
        }).when(transport).sendMessage(any());

        assertThat(service.sendMessage(OWNER, "question", null, null).getStatus()).isEqualTo(1);
        verify(transport, timeout(3000)).sendMessage(argThat(event -> event.getStatus() == 2
                && event.getOutPutType() == 1 && "whole reply".equals(event.getAssistantMessage())
                && accepted.getTraceId().equals(event.getTraceId())
                && accepted.getConversationId().equals(event.getConversationId())));
        assertThat(accepted.getAssistantMessage()).isNull();
    }

    @Test
    void streamErrorReplacesPartialTextWithADurableFailure() {
        when(chat.answer(same(accepted), any())).thenAnswer(invocation -> {
            java.util.function.Consumer<String> chunk = invocation.getArgument(1);
            return Mono.defer(() -> {
                chunk.accept("partial");
                return Mono.error(new IllegalStateException("synthetic model error"));
            });
        });
        service.sendMessage(OWNER, "question", null, null);

        verify(transport, timeout(3000)).sendMessage(argThat(event -> event.getStatus() == 3
                && event.getOutPutType() == 2 && "EXECUTION_FAILED".equals(event.getErrorCode())));
        verify(conversations).finish(accepted, AgentMessageStatusEnum.FAILED,
                null, "暂时无法回答，请稍后重试。", null, "EXECUTION_FAILED");
        verify(conversations, never()).finish(any(), eq(AgentMessageStatusEnum.COMPLETE),
                any(), any(), any(), any());
    }

    @Test
    void stopsANeverEndingStreamAtTheExecutionDeadline() {
        AtomicBoolean cancelled = new AtomicBoolean();
        when(chat.answer(same(accepted), any())).thenReturn(Mono.<Answer>never().doOnCancel(() -> cancelled.set(true)));
        new AiExecutionService(conversations, chat, redis, transport, 1).sendMessage(OWNER, "question", null, null);

        verify(transport, timeout(5000)).sendMessage(argThat(event -> event.getStatus() == 4
                && "EXECUTION_TIMEOUT".equals(event.getErrorCode())));
        assertThat(cancelled).isTrue();
    }

    @Test
    void cancellationWinnerPublishesOnceAndLateCompletionDoesNotPublish() {
        // 暂存模型结果，先让取消成功，再模拟完成回调迟到。
        Sinks.One<Answer> answer = Sinks.one();
        when(chat.answer(same(accepted), any())).thenReturn(answer.asMono());
        AgentMessage cancelled = message(OWNER.userId(), 0, "用户取消");
        when(conversations.cancel(OWNER.userId(), null, MESSAGE_ID)).thenReturn(
                new AiConversationService.Cancellation(cancelled, true), new AiConversationService.Cancellation(cancelled, false));
        when(conversations.finish(accepted, AgentMessageStatusEnum.COMPLETE,
                "chat", "late", null, null)).thenReturn(false);

        service.sendMessage(OWNER, "question", null, null);
        assertThat(service.cancelMessage(OWNER.userId(), null, MESSAGE_ID).getStatus()).isZero();
        assertThat(service.cancelMessage(OWNER.userId(), null, MESSAGE_ID).getStatus()).isZero();
        answer.tryEmitValue(new Answer("chat", "late", null, null)).orThrow();
        verify(conversations, timeout(3000)).finish(accepted, AgentMessageStatusEnum.COMPLETE,
                "chat", "late", null, null);
        verify(redis).cancelMessage(OWNER.userId(), MESSAGE_ID);
        verify(transport).sendMessage(argThat(event -> event.getStatus() == 0));
        verifyNoMoreInteractions(transport);
    }

    @Test
    void cancellationLoserReturnsTheCompletedReplyAndForeignMessagesAreHidden() {
        when(conversations.cancel(OWNER.userId(), null, MESSAGE_ID)).thenReturn(
                new AiConversationService.Cancellation(message(OWNER.userId(), 2, "actual answer"), false));
        when(conversations.cancel("INPUT00002", null, MESSAGE_ID)).thenThrow(new BusinessException("foreign"));
        assertThat(service.cancelMessage(OWNER.userId(), null, MESSAGE_ID).getAssistantMessage()).isEqualTo("actual answer");
        assertThatThrownBy(() -> service.cancelMessage("INPUT00002", null, MESSAGE_ID)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(redis, transport);
    }

    @Test
    void transportFailureCannotChangeACommittedSuccess() {
        when(chat.answer(same(accepted), any())).thenReturn(Mono.just(new Answer("chat", "saved", null, null)));
        doThrow(new IllegalStateException("synthetic unavailable transport")).when(transport).sendMessage(any(MessageSendDTO.class));
        service.sendMessage(OWNER, "question", null, null);
        verify(transport, timeout(3000)).sendMessage(any());
        verify(conversations).finish(accepted, AgentMessageStatusEnum.COMPLETE,
                "chat", "saved", null, null);
        verify(conversations, never()).finish(any(), eq(AgentMessageStatusEnum.FAILED),
                any(), any(), any(), any());
    }

    private AgentMessage message(String userId, int status, String text) {
        AgentMessage message = new AgentMessage();
        message.setUserId(userId);
        message.setMessageId(MESSAGE_ID);
        message.setStatus(status);
        message.setUserMessage("question");
        message.setTraceId("synthetic-trace");
        message.setConversationId("3a01f379-f981-4abb-a17f-4fcd91593ffc");
        message.setAssistantMessage(text);
        return message;
    }
}
