package com.easymall.service;

import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.po.AgentMessage;
import com.easymall.service.AiTaskRegistry.Execution;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 负责阶段级的调度、状态校验和超时。
 * 同步模型调用、向量检索和数据库查询使用固定数量的工作线程与有界队列。
 * 启动流式生成时，工作线程负责状态校验和建流，后续由响应式链路消费分片。
 */
@Component
public class AiStageRunner implements AutoCloseable {
    private final AiConversationService conversations;
    private final AiExecutionProperties limits;
    private final ThreadPoolExecutor executor;
    // 只在 AI 工作线程一次执行期间存在，供同一条消息在满队列时交接下一阶段。
    private final ThreadLocal<WorkerTurn> workerTurn = new ThreadLocal<>();

    public AiStageRunner(AiConversationService conversations, AiExecutionProperties limits) {
        this.conversations = conversations;
        this.limits = limits;
        // 保留有界队列和拒绝策略，阻塞操作只在 AI 工作线程运行。
        executor = new ThreadPoolExecutor(limits.getWorkers(), limits.getWorkers(), 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(limits.getQueueCapacity()),
                Thread.ofPlatform().name("ai-execution-", 1).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 在工作线程里调用同步阶段，并把结果交给后续响应式链路。
     * 可以用在查询历史、识别意图、检索或读取订单等只返回一次结果的操作上。
     */
    public <T> Mono<T> blocking(AgentMessage message, Execution execution, Phase phase, Supplier<T> action) {
        return run(message, execution, phase, () -> Mono.justOrEmpty(action.get()));
    }

    /**
     * 订阅时才提交阶段任务。阶段使用配置的时限与整条请求剩余时间中较短的一个。
     *
     * @param message 已受理的消息，提供持久化的总截止时间与会话归属
     * @param execution 当前执行记录，保存本地取消状态和正在执行的阶段
     * @param phase 下一阶段的类型，用于选择时限和超时错误码
     * @param action 通过状态检查后才调用的操作，流式回答以完整结果结束
     * @return 阶段结果。消息已终结或不再占用会话时返回空
     */
    public <T> Mono<T> run(AgentMessage message, Execution execution, Phase phase, Supplier<Mono<T>> action) {
        return Mono.defer(() -> {
            // 计算剩余时限，阶段时限与总时限取短者
            Duration remaining = remaining(message);
            // 如果剩余时限为负，说明已经超时
            if (remaining.isNegative() || remaining.isZero()) {
                return Mono.error(new DeadlineExceeded("EXECUTION_TIMEOUT"));
            }
            // 根据阶段类型获取阶段时限
            Duration phaseLimit = Duration.ofSeconds(switch (phase) {
                case INTENT -> limits.getIntentTimeoutSeconds();
                case RETRIEVAL -> limits.getRetrievalTimeoutSeconds();
                case QUERY -> limits.getQueryTimeoutSeconds();
                case GENERATION -> limits.getGenerationTimeoutSeconds();
            });
            // 判断是使用总时限还是阶段时限
            boolean totalFirst = remaining.compareTo(phaseLimit) <= 0;
            // 提交任务
            return submit(execution, () -> {
                // 实际轮到执行时再查数据库，覆盖排队期间发生的取消、超时或活动消息切换。
                if (execution.stopped() || !conversations.isExecutionActive(message)) {
                    return Mono.<T>empty();
                }
                // 状态查询期间还可能收到本地取消信号，因此进入实际操作前再检查一次。
                if (execution.stopped()) {
                    return Mono.<T>empty();
                }
                if (!remaining(message).isPositive()) {
                    throw new DeadlineExceeded("EXECUTION_TIMEOUT");
                }
                // 进入阶段
                execution.enter(phase.name());
                // 执行阶段操作
                return action.get();
            }).flatMap(result -> result)
                    // 超时作用于从排队到阶段取到结果的整段时间，并向上游传播取消。
                    .timeout(totalFirst ? remaining : phaseLimit,
                            Mono.error(new DeadlineExceeded(totalFirst ? "EXECUTION_TIMEOUT" : phase.name() + "_TIMEOUT")))
                    .onErrorMap(AiStageRunner::hasTransportTimeout,
                            failure -> new DeadlineExceeded(phase.name() + "_TIMEOUT", failure));
        });
    }

    /** 根据数据库受理时保存的绝对截止时间计算剩余时长，阶段切换时沿用这个截止时间。 */
    static Duration remaining(AgentMessage message) {
        return Duration.between(Instant.now(), message.getExecutionDeadlineAt().toInstant());
    }

    /**
     * 将线程池任务包装成可取消的 Mono。
     * 阶段还在排队时移除队列项，阶段已启动时通过 FutureTask 发送线程中断。
     */
    private <T> Mono<T> submit(Execution execution, Supplier<T> action) {
        return Mono.create(sink -> {
            FutureTask<Void> task = new FutureTask<>(() -> {
                try {
                    sink.success(action.get());
                } catch (Throwable failure) {
                    Exceptions.throwIfFatal(failure);
                    sink.error(failure);
                }
                return null;
            });
            Runnable queuedTask = () -> runOnWorker(execution, task);
            sink.onCancel(() -> {
                task.cancel(true);
                executor.remove(queuedTask);
            });
            // 先挂取消，再排队。取消恰好发生在入队前时，移走已取消的占位任务。
            if (task.isCancelled()) return;
            try {
                executor.execute(queuedTask);
            } catch (RejectedExecutionException rejected) {
                WorkerTurn turn = workerTurn.get();
                if (executor.isShutdown() || turn == null || turn.execution != execution || turn.next != null) {
                    throw rejected;
                }
                // 上一阶段发出结果时，工作线程仍在回调里。先登记下一阶段，等本阶段退出后复用当前线程。
                // 每个线程最多暂存同一条消息的一个后续阶段，独立的取消和超时仍作用于它的 FutureTask。
                turn.next = task;
            }
            if (task.isCancelled()) executor.remove(queuedTask);
        });
    }

    /** 当前阶段收尾后才运行交接的任务，下一阶段可以先完成订阅和超时设置。 */
    private void runOnWorker(Execution execution, FutureTask<Void> task) {
        WorkerTurn turn = new WorkerTurn(execution);
        workerTurn.set(turn);
        try {
            while (task != null) {
                task.run();
                task = turn.next;
                turn.next = null;
            }
        } finally {
            workerTurn.remove();
        }
    }

    private static final class WorkerTurn {
        private final Execution execution;
        private FutureTask<Void> next;

        private WorkerTurn(Execution execution) {
            this.execution = execution;
        }
    }

    /** 沿异常原因链识别 HTTP、Socket 或执行超时，供阶段超时错误分类使用。 */
    static boolean hasTransportTimeout(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException
                    || cause instanceof io.netty.handler.timeout.TimeoutException) return true;
        }
        return false;
    }

    /** Spring 容器关闭时通知线程池中断运行任务并清空等待队列。 */
    @PreDestroy
    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** 映射意图识别、向量检索、数据库查询与模型生成的阶段时限。 */
    public enum Phase { INTENT, RETRIEVAL, QUERY, GENERATION }

    /** 携带稳定的阶段或总时限错误码，由执行服务统一落库并推送。 */
    static final class DeadlineExceeded extends RuntimeException {
        private final String code;

        DeadlineExceeded(String code) {
            this(code, null);
        }

        DeadlineExceeded(String code, Throwable cause) {
            super(code, cause);
            this.code = code;
        }

        String code() {
            return code;
        }
    }
}
