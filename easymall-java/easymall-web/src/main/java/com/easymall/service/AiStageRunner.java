package com.easymall.service;

import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.po.AgentMessage;
import com.easymall.service.AiTaskRegistry.Execution;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.springframework.stereotype.Component;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 负责阶段级的调度、状态校验和超时。
 * 同步模型调用、向量检索和数据库查询使用固定数量的工作线程与有界队列。
 * 启动流式生成时，工作线程负责状态校验和建流，后续由响应式链路消费分片。
 */
@Component
@Slf4j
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
        // 普通阶段可能涉及业务操作，保持单次执行。只有调用方明确声明为只读的模型请求才能重试。
        return stage(message, execution, phase, action, Flux::singleOrEmpty, false);
    }

    /**
     * 用于只读的意图分析、向量检索和候选选择。每次尝试重新调用供应器，不能复用已经失败的 HTTP 请求。
     * 不允许把发消息、修改订单、发布索引等操作放进来。数据库查询仍由 blocking 单独调度。
     */
    public <T> Mono<T> modelRead(AgentMessage message, Execution execution, Phase phase, Supplier<T> action) {
        // 查询阶段不允许重试
        if (phase == Phase.QUERY) {
            throw new IllegalArgumentException("查询阶段不执行模型重试");
        }
        return stage(message, execution, phase, () -> Mono.justOrEmpty(action.get()), Flux::singleOrEmpty, true);
    }

    /**
     * 只重新建立尚未返回正文的模型流。消费函数只装配一次，拼接正文、限制长度和推送分片都在重试范围外。
     * 例如模型已推送“您好”后断线，页面会收到真实失败状态，绝不会再从头拼接第二份回答。
     */
    public <T> Mono<T> modelStream(AgentMessage message, Execution execution, Supplier<Flux<String>> open,
                                   Function<Flux<String>, Mono<T>> consume) {
        return stage(message, execution, Phase.GENERATION, open, consume, true);
    }

    /** 阶段预算只在首次订阅时计算一次，包含排队、状态检查、两次尝试和完整的流式消费。 */
    private <T, R> Mono<R> stage(AgentMessage message, Execution execution, Phase phase,
                                  Supplier<? extends Publisher<T>> action, Function<Flux<T>, Mono<R>> consume,
                                  boolean retryable) {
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
            Duration budget = totalFirst ? remaining : phaseLimit;
            // 每次订阅单独维护状态。同一阶段重试时仍核验会话归属，但只发送一次进入阶段的通知。
            // 阶段总耗时包含排队和阶段内重试，分析耗时时不要再把队列耗时加一遍。
            long begin = System.nanoTime();
            var trace = execution.trace();
            var started = new AtomicBoolean();
            Flux<T> source = Mono.defer(() -> {
                // 重试会重新订阅并提交任务，所以每次进入队列都要单独取起点。
                long queued = System.nanoTime();
                return submit(execution, () -> {
                    // 实际轮到执行时再查数据库，覆盖排队期间发生的取消、超时或活动消息切换。
                    trace.span("queue", phase.name(), "entered", queued);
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
                    if (started.compareAndSet(false, true)) execution.enter(phase.name());
                    // 执行阶段操作
                    return trace.scoped(action);
                });
            }).flatMapMany(result -> result);
            if (retryable && limits.isModelRetryEnabled()) {
                source = retryBeforeFirstResult(source, started, execution, message, phase, budget);
            }
            return consume.apply(source)
                    // 超时作用于从排队到阶段取到结果的整段时间，并向上游传播取消。
                    .timeout(budget,
                            Mono.error(new DeadlineExceeded(totalFirst ? "EXECUTION_TIMEOUT" : phase.name() + "_TIMEOUT")))
                    .onErrorMap(AiStageRunner::hasTransportTimeout,
                            failure -> new DeadlineExceeded(phase.name() + "_TIMEOUT", failure))
                    // Mono 正常结束但没有发出值时，回调参数为 null。例如消息已被取消，阶段直接返回空。
                    .doOnSuccess(value -> trace.span("stage", phase.name(), value == null ? "empty" : "ok", begin))
                    .doOnError(error -> trace.span("stage", phase.name(), error instanceof DeadlineExceeded ? "timeout" : "error", begin))
                    .doOnCancel(() -> trace.span("stage", phase.name(), "cancel", begin));
        });
    }

    /**
     * 上游连接偶尔一直不返回，等到阶段超时才重试已经没有预算。因此在首个结果前给第二次请求预留约三分之一。
     * 正常情况下意图/检索首次等待 10 秒，生成等待约 26.7 秒。阶段预算过短时保留原有的单次机会。
     * 排队或核验会话还没结束时不提前取消。首个结果之后只受外层阶段总时限和 HTTP 读超时约束。
     */
    private <T> Flux<T> retryBeforeFirstResult(Flux<T> source, AtomicBoolean started, Execution execution,
                                               AgentMessage message, Phase phase, Duration budget) {
        if (budget.compareTo(Duration.ofSeconds(3)) < 0) return source;
        var delivered = new AtomicBoolean();
        Mono<Long> firstLimit = Mono.delay(budget.minus(budget.dividedBy(3)))
                .flatMap(tick -> started.get() ? Mono.just(tick) : Mono.never());
        return source.timeout(firstLimit, ignored -> Mono.never())
                .doOnNext(ignored -> delivered.set(true))
                .onErrorResume(error -> {
                    // 首次超时会先取消原订阅，阻塞调用收到中断，流式连接由 AiStreamCancellation 关闭。
                    // 仅返回原始的冷流，不递归套用本方法，第二次失败按原错误处理，不能无限重试。
                    if (!started.get() || delivered.get() || execution.stopped() || !transientFailure(error)) {
                        return Flux.error(error);
                    }
                    // 仅记录异常类型和消息编号，便于区分握手断连与超时，不把原问题、模型响应或认证信息写入日志。
                    execution.trace().decision("retry", phase.name());
                    log.warn("AI 首次请求异常，阶段内重试一次 messageId={} phase={} cause={}",
                            message.getMessageId(), phase, org.springframework.core.NestedExceptionUtils
                                    .getMostSpecificCause(error).getClass().getSimpleName());
                    return source;
                });
    }

    /**
     * 客户端通常把底层异常包装多次。只放行超时、连接中断以及模型 SDK 标记的临时故障。
     * 不按异常消息中的关键词判断，证书校验失败、非法入参、响应解析错误等都不应通过反复请求来掩盖。
     */
    private static boolean transientFailure(Throwable error) {
        boolean retry = hasTransportTimeout(error);
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException || cause instanceof java.util.concurrent.CancellationException
                    || cause instanceof java.security.cert.CertificateException || cause instanceof javax.net.ssl.SSLPeerUnverifiedException
                    || cause instanceof org.springframework.ai.retry.NonTransientAiException) return false;
            if (cause instanceof java.net.SocketException || cause instanceof java.nio.channels.ClosedChannelException
                    || cause instanceof java.io.EOFException || cause instanceof reactor.netty.http.client.PrematureCloseException
                    || cause instanceof org.springframework.ai.retry.TransientAiException) retry = true;
        }
        return retry;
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
