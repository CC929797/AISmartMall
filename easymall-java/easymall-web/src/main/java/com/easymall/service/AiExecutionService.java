package com.easymall.service;

import com.easymall.commonent.RedisComponent;
import com.easymall.component.ChatComponent;
import com.easymall.component.ChatComponent.Answer;
import com.easymall.component.ChatComponent.AnswerException;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.dto.MessageSendDTO;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.MessageOutPutTypeEnum;
import com.easymall.entity.enums.ResponseCodeEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.security.CurrentUser;
import com.easymall.validation.AiCommentInputs;
import com.easymall.websocket.message.MessageHandler;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;

/**
 * 用户端 AI 消息的执行入口，串联受理事务、本地任务登记、阶段执行和结果推送。
 * <p>数据库记录会话占用和最终状态，本地注册表管理线程池任务及模型订阅的取消。
 * 用户取消、模型完成、超时和后台恢复都根据数据库终态更新结果决定是否推送。</p>
 */
@Service
@Slf4j
public class AiExecutionService {
    private final AiConversationService conversations;
    private final ChatComponent chat;
    private final RedisComponent redis;
    private final MessageHandler transport;
    private final AiTaskRegistry tasks;
    private final AiExecutionProperties limits;
    private final Duration executionTimeout;

    public AiExecutionService(AiConversationService conversations, ChatComponent chat, RedisComponent redis,
                              @Qualifier("messageHandler4Redis") MessageHandler transport,
                              AiTaskRegistry tasks, AiExecutionProperties limits) {
        this.conversations = conversations;
        this.chat = chat;
        this.redis = redis;
        this.transport = transport;
        this.tasks = tasks;
        this.limits = limits;
        this.executionTimeout = Duration.ofSeconds(limits.getTimeoutSeconds());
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

        // 先准备本地执行对象，是否需要申请容量由会话事务查重后决定。
        AiTaskRegistry.Execution execution = tasks.prepare(user.userId());
        AiConversationService.Acceptance acceptance;
        try {
            // 数据库先查重和检查会话，再为新请求预留容量。事务失败则归还预留。
            acceptance = conversations.accept(user.userId(), conversationId, clientRequestId, text, executionTimeout, execution::reserve);
        } catch (RuntimeException failure) {
            execution.close();
            throw failure;
        }
        AgentMessage message = acceptance.message();
        if (!acceptance.startExecution()) {
            // 重试只返回原消息快照，避免重复调度和重复占用名额。
            return message;
        }

        try {
            // 事务已提交并取得消息 ID，先登记再订阅。前端取消时可按消息 ID 找到这次执行。
            execution.register(message.getMessageId());
            Duration remaining = AiStageRunner.remaining(message);
            execution.bind(Mono.defer(() -> chat.answer(message, execution, chunk -> {
                        // 流式分片先查本地取消标记，终态仍以数据库为准。
                        if (!execution.stopped()) {
                            send(message, MessageOutPutTypeEnum.OUTPUTTING,
                                    AgentMessageStatusEnum.NORMAL.getStatus(), null, chunk, null);
                        }
                    }))
                    // 沿用受理时写入的绝对截止时间，把受理后的等待也计入总用时。
                    .timeout(remaining.isNegative() ? Duration.ZERO : remaining,
                            Mono.error(new AiStageRunner.DeadlineExceeded(AiConversationService.TIMEOUT_CODE)))
                    // 终态落库独立于模型和检索的阻塞队列。
                    .publishOn(Schedulers.boundedElastic())
                    // 阶段因消息已终结而返回空时，无需再次写入。仍活动的空回答按异常收尾。
                    .switchIfEmpty(Mono.defer(() -> conversations.isExecutionActive(message)
                            ? Mono.error(new IllegalStateException("AI execution returned no answer")) : Mono.empty()))
                    // 成功、失败、超时和取消均在响应式链路结束时清理登记并归还名额。
                    .doFinally(signal -> execution.close())
                    .subscribe(answer -> complete(message, answer), failure -> fail(message, failure)));
        } catch (RuntimeException failure) {
            // 已受理但登记或启动失败时，先尝试记录终态，再清理本地任务。
            fail(message, failure);
            execution.close();
        }
        return message;
    }

    /**
     * 尝试取消本人正在执行的消息。事务先校验归属并竞争取消终态。
     * 只有成功写入取消并释放会话占用的请求才会撤销本地订阅，记录取消阶段并推送结果。
     * 如果完成或失败已经落库，返回数据库中的实际快照。
     */
    public AgentMessage cancelMessage(String userId, String conversationId, Integer messageId) {
        // 校验用户身份和消息 ID
        AiCommentInputs.requireMessageId(userId, messageId);
        // 尝试取消消息
        AiConversationService.Cancellation result = conversations.cancel(userId, conversationId, messageId);
        AgentMessage stored = result.message();
        if (result.cancelled()) {
            // 先停止本地执行，再通过 Redis 通知，避免通知故障影响对模型订阅的取消。
            String phase = tasks.cancel(messageId);
            log.info("AI消息已取消 traceId={} messageId={} phase={}", stored.getTraceId(), messageId, phase);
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
     * 在独立调度器中分批扫描已超过总截止时间的活动消息。
     * 扫描只找候选，具体是否由本轮写入终态由会话事务再次确认。
     * 终态提交后再取消本地句柄并推送，重启前留下的任务也可以用同样的方式收尾。
     */
    @Scheduled(fixedDelayString = "${ai.execution.recovery-interval-ms:5000}", scheduler = "aiRecoveryScheduler")
    public void recoverExpiredMessages() {
        // 查询已过期的执行消息
        for (AgentMessage message : conversations.findExpiredExecutions(limits.getRecoveryBatchSize())) {
            try {
                // 把过期的会话变为超时
                if (conversations.recoverExpired(message)) {
                    tasks.cancel(message.getMessageId());
                    send(message, MessageOutPutTypeEnum.ERROR, AgentMessageStatusEnum.TIMED_OUT.getStatus(),
                            null, AiConversationService.TIMEOUT_TEXT, AiConversationService.TIMEOUT_CODE);
                }
            } catch (RuntimeException failure) {
                // 记录单条恢复失败的原因，并继续处理本批的其他候选。
                logFailure(message, "EXECUTION_RECOVERY_FAILED", failure);
            }
        }
    }

    /** Web 关闭时停止受理后续任务并撤销仍登记的本地订阅。 */
    @PreDestroy
    void stopExecutions() {
        tasks.shutdown();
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
        // 不同阶段的超时使用各自的错误码，共用超时状态和面向用户的提示。
        boolean timedOut = code.endsWith("_TIMEOUT");
        String userMessage = timedOut ? AiConversationService.TIMEOUT_TEXT : switch (code) {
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
     * 保留阶段执行器给出的超时错误码，其余异常按传输超时、模型错误及队列拒绝分类。
     */
    private String failureCode(Throwable error) {
        if (error instanceof AiStageRunner.DeadlineExceeded deadline) return deadline.code();
        if (AiStageRunner.hasTransportTimeout(error)) return AiConversationService.TIMEOUT_CODE;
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
