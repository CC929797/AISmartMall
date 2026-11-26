package com.easymall.service;

import com.easymall.commonent.RedisComponent;
import com.easymall.component.ChatComponent;
import com.easymall.component.ChatComponent.Answer;
import com.easymall.component.ChatComponent.AnswerException;
import com.easymall.entity.dto.MessageSendDTO;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.ExecutorServiceSignletionEnum;
import com.easymall.entity.enums.MessageOutPutTypeEnum;
import com.easymall.entity.enums.ResponseCodeEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import com.easymall.validation.AiCommentInputs;
import com.easymall.websocket.message.MessageHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * 用户端 AI 消息的执行入口，负责异步调度、超时控制、终态落库和消息推送。
 */
@Service
@Slf4j
public class AiExecutionService {
    private static final Scheduler AI_SCHEDULER =
            Schedulers.fromExecutor(ExecutorServiceSignletionEnum.INSTANCE.getExecutorService());

    private final AiConversationService conversations;
    private final ChatComponent chat;
    private final RedisComponent redis;
    private final MessageHandler transport;
    private final Duration executionTimeout;

    public AiExecutionService(AiConversationService conversations, ChatComponent chat, RedisComponent redis,
                              @Qualifier("messageHandler4Redis") MessageHandler transport,
                              @Value("${ai.execution.timeout-seconds:60}") long timeoutSeconds) {
        if (timeoutSeconds < 1) {
            throw new IllegalArgumentException("AI执行超时秒数必须为正数");
        }
        this.conversations = conversations;
        this.chat = chat;
        this.redis = redis;
        this.transport = transport;
        this.executionTimeout = Duration.ofSeconds(timeoutSeconds);
    }

    /**
     * 用户发送消息，启动 AI 回答。
     * 校验登录身份和输入，保存回答中的消息后启动异步执行。
     * HTTP 响应用于确认消息已受理，回答分片和最终结果通过 WebSocket 发送。
     *
     * @param user 发起请求时取得的登录用户
     * @param text 用户输入的消息
     * @param conversationId 当前会话 ID
     * @param clientRequestId 同一次发送在重试时沿用的客户端请求 ID
     * @return 消息快照，包含前端用于关联事件的会话 ID 和消息 ID
     */
    public AgentMessage sendMessage(CurrentUser user, String text, String conversationId, String clientRequestId) {
        //校验用户身份
        if (user == null || user.role() != CurrentUser.Role.USER || user.userId() == null || user.userId().isBlank()) {
            throw new BusinessException(ResponseCodeEnum.CODE_901);
        }
        //校验用户的输入信息和用户ID
        AiCommentInputs.requireMessage(user.userId(), text);

        // 会话服务先提交消息和活动占用。只有本次首次受理成功时才调度模型，重试直接返回原消息。
        AiConversationService.Acceptance acceptance = conversations.accept(user.userId(), conversationId, clientRequestId, text, executionTimeout);
        AgentMessage message = acceptance.message();
        if (!acceptance.startExecution()) {
            return message;
        }

        //启动异步执行
        Mono.defer(() -> chat.answer(message, chunk -> send(message, MessageOutPutTypeEnum.OUTPUTTING,
                        AgentMessageStatusEnum.NORMAL.getStatus(), null, chunk, null)))
                .subscribeOn(AI_SCHEDULER)
                // 超时从订阅开始计时，等待线程池执行的时间也计入。
                .timeout(executionTimeout)
                // 终态回调需要访问数据库，切换线程以免阻塞模型回调或超时计时线程。
                .publishOn(Schedulers.boundedElastic())
                // 终态回调：完成或失败
                .subscribe(answer -> complete(message, answer), error -> fail(message, error));
        return message;
    }

    /**
     * 尝试取消本人正在执行的消息。如果完成或失败已先落库，返回数据库里的实际终态。
     */
    public AgentMessage cancelMessage(String userId, String conversationId, Integer messageId) {
        // 校验用户身份和消息 ID
        AiCommentInputs.requireMessageId(userId, messageId);
        // 尝试取消消息
        AiConversationService.Cancellation result = conversations.cancel(userId, conversationId, messageId);
        AgentMessage stored = result.message();
        if (result.cancelled()) {
            // 成功写入取消终态并释放占用后，再设置短期 Redis 标记，供转发层拦截迟到的分片。
            try {
                // 在Redis设置取消标记
                redis.cancelMessage(userId, messageId);
            } catch (RuntimeException exception) {
                logFailure(stored, "CANCEL_SIGNAL_FAILED", exception);
            }
            // 发送取消结果
            send(stored, MessageOutPutTypeEnum.DONE, stored.getStatus(), stored.getBizType(),
                    stored.getAssistantMessage(), stored.getErrorCode());
        }
        return stored;
    }

    /**
     * 完成对话
     * @param message 用户消息
     * @param answer AI回答
     */
    private void complete(AgentMessage message, Answer answer) {
        try {
            // 数据库更改消息状态为完成
            finish(message, AgentMessageStatusEnum.COMPLETE, answer.bizType(), answer.text(), answer.bizData(), answer.errorCode());
        } catch (RuntimeException exception) {
            // 正文写入异常时尝试落库简短失败提示，条件更新会保留已经写入的终态。
            fail(message, exception, "PERSISTENCE_FAILED");
        }
    }

    /**
     * 对话失败
     * 终态写入异常时，尝试落库简短失败提示，条件更新会保留已经写入的终态。
     */
    private void fail(AgentMessage message, Throwable error) {
        String code = failureCode(error);
        fail(message, error, code);
    }

    private void fail(AgentMessage message, Throwable error, String code) {
        logFailure(message, code, error);
        boolean timedOut = "EXECUTION_TIMEOUT".equals(code);
        String userMessage = timedOut ? "回答超时，请重新发送。" : switch (code) {
            case "INVALID_INTENT_RESPONSE", "INVALID_PRODUCT_RESPONSE", "EMPTY_CHAT_RESPONSE" ->
                    "暂时无法生成有效回答，请换一种说法再试。";
            case "EXECUTION_UNAVAILABLE" -> "购物助手暂时繁忙，请稍后重试。";
            default -> "暂时无法回答，请稍后重试。";
        };
        try {
            finish(message, timedOut ? AgentMessageStatusEnum.TIMED_OUT : AgentMessageStatusEnum.FAILED,
                    null, userMessage, null, code);
        } catch (RuntimeException persistenceError) {
            logFailure(message, "TERMINAL_STATE_WRITE_FAILED", persistenceError);
        }
    }

    /**
     * 取得终态写入权后再发布事件，完成、失败和超时采用同一规则。
     */
    private void finish(AgentMessage message, AgentMessageStatusEnum status, String bizType,
                        String text, String bizData, String errorCode) {
        // 会话服务在同一事务内写入终态并释放该消息的活动位置，事务成功后才对外推送。
        if (conversations.finish(message, status, bizType, text, bizData, errorCode)) {
            MessageOutPutTypeEnum event = status == AgentMessageStatusEnum.COMPLETE ? MessageOutPutTypeEnum.DONE : MessageOutPutTypeEnum.ERROR;
            send(message, event, status.getStatus(), bizType, text, errorCode);
        }
    }


    /**
     * 把 AI 回答的文字分片或最终结果推给浏览器
     * @param message 消息
     * @param event 事件类型
     * @param status 状态码
     * @param bizType 业务类型
     * @param text AI回复内容
     * @param errorCode 错误码
     */
    private void send(AgentMessage message, MessageOutPutTypeEnum event, int status,
                      String bizType, String text, String errorCode) {
        MessageSendDTO<Void> reply = new MessageSendDTO<>();
        reply.setMessageId(message.getMessageId());
        reply.setUserId(message.getUserId());
        // 用户 ID 用于路由到指定用户的连接，会话 ID 供浏览器将事件关联到正确的会话。
        reply.setConversationId(message.getConversationId());
        reply.setStatus(status);
        reply.setOutPutType(event.getType());
        reply.setUserMessage(message.getUserMessage());
        reply.setAssistantMessage(text);
        reply.setBizType(bizType);
        reply.setErrorCode(errorCode);
        reply.setTraceId(message.getTraceId());
        try {
            // 推送消息给Redis的Topic订阅
            transport.sendMessage(reply);
        } catch (RuntimeException exception) {
            // 推送故障只记日志，客户端仍可从历史记录读取已保存的终态。
            logFailure(message, "MESSAGE_PUBLISH_FAILED", exception);
        }
    }

    /**
     * 优先识别异常链中的超时，再使用对应执行阶段提供的错误码。
     */
    private String failureCode(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof SocketTimeoutException
                    || cause instanceof HttpTimeoutException || cause instanceof io.netty.handler.timeout.TimeoutException) {
                return "EXECUTION_TIMEOUT";
            }
        }
        if (error instanceof AnswerException answerError) {
            return answerError.code();
        }
        return error instanceof RejectedExecutionException ? "EXECUTION_UNAVAILABLE" : "EXECUTION_FAILED";
    }

    /**
     * 记录失败日志
     * @param message 用户消息
     * @param code 错误码
     * @param error 异常
     */
    private void logFailure(AgentMessage message, String code, Throwable error) {
        Throwable cause = error.getCause() == null ? error : error.getCause();
        log.warn("AI消息异常 traceId={} messageId={} code={} cause={}",
                message.getTraceId(), message.getMessageId(), code, cause.getClass().getSimpleName());
    }
}
