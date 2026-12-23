package com.easymall.service;

import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

/** 使用可暂停的合成阶段验证线程池队列、取消传播以及并发名额归还。 */
class AiStageRunnerTest {
    /**
     * 模拟第一次检索建立连接后一直没有响应。只有一个工作线程，第二次能返回说明首个任务已被中断并释放线程。
     * 两次都需要向会话服务确认消息仍然有效，超时任务迟到的返回值不能覆盖新结果。
     */
    @Test
    void stalledReadIsInterruptedAndRetriedInTheSameStage() {
        var conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        var limits = new AiExecutionProperties();
        limits.setWorkers(1);
        limits.setRetrievalTimeoutSeconds(3);
        var calls = new AtomicInteger();
        var interrupted = new AtomicBoolean();
        var message = message(1);
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = new AiTaskRegistry(limits).prepare("owner");
            var result = stages.modelRead(message, execution, AiStageRunner.Phase.RETRIEVAL, () -> {
                if (calls.incrementAndGet() == 1) {
                    waitFor(new CountDownLatch(1));
                    interrupted.set(Thread.currentThread().isInterrupted());
                    return "首次请求的迟到结果";
                }
                return "第二次检索结果";
            }).block(Duration.ofSeconds(5));
            assertThat(result).isEqualTo("第二次检索结果");
            assertThat(interrupted).isTrue();
            assertThat(calls).hasValue(2);
            verify(conversations, times(2)).isExecutionActive(message);
        }
    }

    /**
     * 两次建流都没有正文。第一次等待到预算的三分之二后取消，第二次也必须在原来的总截止时间到达时取消。
     * 若每次补试都重新分配一整个阶段，下面的阻塞上限会先到，断言的错误码便不再是 EXECUTION_TIMEOUT。
     */
    @Test
    void secondAttemptCannotExtendTheMessageDeadline() {
        var conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        var limits = new AiExecutionProperties();
        var calls = new AtomicInteger();
        var cancellations = new AtomicInteger();
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = new AiTaskRegistry(limits).prepare("owner");
            var message = message(1);
            message.setExecutionDeadlineAt(Date.from(Instant.now().plusSeconds(4)));
            assertThatThrownBy(() -> stages.modelStream(message, execution, () -> {
                calls.incrementAndGet();
                return reactor.core.publisher.Flux.<String>never().doOnCancel(cancellations::incrementAndGet);
            }, chunks -> chunks.collectList()).block(Duration.ofSeconds(6)))
                    .isInstanceOf(AiStageRunner.DeadlineExceeded.class).hasMessage("EXECUTION_TIMEOUT");
            assertThat(calls).hasValue(2);
            assertThat(cancellations).hasValue(2);
        }
    }

    /** 供应商连续超时时保留原阶段错误码；不能再发第三次请求，也不能把失败转换为“没有商品”或“没有政策”。 */
    @Test
    void repeatedTransportTimeoutStopsAfterOneRetry() {
        var conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        var limits = new AiExecutionProperties();
        var calls = new AtomicInteger();
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = new AiTaskRegistry(limits).prepare("owner");
            assertThatThrownBy(() -> stages.modelRead(message(1), execution, AiStageRunner.Phase.INTENT, () -> {
                calls.incrementAndGet();
                throw new RuntimeException(new java.net.SocketTimeoutException());
            }).block()).isInstanceOf(AiStageRunner.DeadlineExceeded.class).hasMessage("INTENT_TIMEOUT");
            assertThat(calls).hasValue(2);
        }
    }

    /** 第一轮传输失败后用户已取消。重新排队时必须查库并停止，不能继续请求模型或产生成功回答。 */
    @Test
    void cancellationBetweenAttemptsPreventsAnotherRequest() {
        var conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true, false);
        var limits = new AiExecutionProperties();
        var calls = new AtomicInteger();
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = new AiTaskRegistry(limits).prepare("owner");
            assertThat(stages.modelRead(message(1), execution, AiStageRunner.Phase.GENERATION, () -> {
                calls.incrementAndGet();
                throw new RuntimeException(new java.net.SocketException());
            }).block()).isNull();
            assertThat(calls).hasValue(1);
            verify(conversations, times(2)).isExecutionActive(any());
        }
    }

    /** 验证补试开关只作用于主动选择的模型调用，普通阶段和证书错误即使存在嵌套网络异常也只执行一次。 */
    @Test
    void retryDoesNotApplyToBusinessCallsOrPermanentFailures() {
        var conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        var limits = new AiExecutionProperties();
        var calls = new AtomicInteger();
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = new AiTaskRegistry(limits).prepare("owner");
            var socket = new java.net.SocketException();
            assertThatThrownBy(() -> stages.blocking(message(1), execution, AiStageRunner.Phase.QUERY, () -> {
                calls.incrementAndGet();
                throw new RuntimeException(socket);
            }).block()).hasCause(socket);
            var certificate = new java.security.cert.CertificateException(socket);
            assertThatThrownBy(() -> stages.modelRead(message(2), execution, AiStageRunner.Phase.INTENT, () -> {
                calls.incrementAndGet();
                throw new RuntimeException(certificate);
            }).block()).hasCause(certificate);
            limits.setModelRetryEnabled(false);
            assertThatThrownBy(() -> stages.modelRead(message(3), execution, AiStageRunner.Phase.INTENT, () -> {
                calls.incrementAndGet();
                throw new RuntimeException(socket);
            }).block()).hasCause(socket);
            assertThat(calls).hasValue(3);
        }
    }

    /** 唯一工作线程交接同一请求的下一阶段时，队列已经有一条消息在等待。 */
    @Test
    void acceptedMessageContinuesWhileTheStageQueueIsFull() throws Exception {
        AiConversationService conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        AiExecutionProperties limits = new AiExecutionProperties();
        limits.setWorkers(1);
        limits.setQueueCapacity(1);
        AiTaskRegistry registry = new AiTaskRegistry(limits);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var stages = new AiStageRunner(conversations, limits)) {
            var first = registry.prepare("first");
            var message = message(1);
            var result = stages.blocking(message, first, AiStageRunner.Phase.INTENT, () -> {
                started.countDown();
                return waitFor(release);
            }).flatMap(ready -> stages.blocking(message, first, AiStageRunner.Phase.RETRIEVAL,
                    () -> ready ? Thread.currentThread().getName() : "意图阶段未完成")).toFuture();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();

            var queued = stages.blocking(message(2), registry.prepare("queued"), AiStageRunner.Phase.QUERY,
                    () -> "排队消息完成").toFuture();
            var overflow = stages.blocking(message(3), registry.prepare("overflow"), AiStageRunner.Phase.QUERY,
                    () -> "满载时不应该执行").toFuture();
            assertThatThrownBy(() -> overflow.get(3, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(RejectedExecutionException.class);

            release.countDown();
            assertThat(result.get(3, TimeUnit.SECONDS)).startsWith("ai-execution-");
            assertThat(queued.get(3, TimeUnit.SECONDS)).isEqualTo("排队消息完成");
        }
    }

    /** 满载时交接的阶段仍能按自身时限中断，并让排队中的消息继续执行。 */
    @Test
    void continuationStillTimesOutWhileTheStageQueueIsFull() throws Exception {
        AiConversationService conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        AiExecutionProperties limits = new AiExecutionProperties();
        limits.setWorkers(1);
        limits.setQueueCapacity(1);
        limits.setRetrievalTimeoutSeconds(1);
        AiTaskRegistry registry = new AiTaskRegistry(limits);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = registry.prepare("first");
            var message = message(1);
            var result = stages.blocking(message, execution, AiStageRunner.Phase.INTENT, () -> {
                started.countDown();
                return waitFor(release);
            }).flatMap(ready -> stages.blocking(message, execution, AiStageRunner.Phase.RETRIEVAL, () -> {
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                }
                return ready;
            })).toFuture();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            var queued = stages.blocking(message(2), registry.prepare("queued"), AiStageRunner.Phase.QUERY,
                    () -> Thread.currentThread().isInterrupted()).toFuture();

            release.countDown();
            assertThatThrownBy(() -> result.get(4, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AiStageRunner.DeadlineExceeded.class)
                    .hasRootCauseMessage("RETRIEVAL_TIMEOUT");
            assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(queued.get(3, TimeUnit.SECONDS)).isFalse();
        }
    }

    /** 占满工作线程后取消唯一的排队项，验证空出的队列位置可以立即接收下一阶段。 */
    @Test
    void cancellingAQueuedTaskRemovesItAndMakesSpaceForTheNextTask() throws Exception {
        AiConversationService conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        AiExecutionProperties limits = new AiExecutionProperties();
        limits.setWorkers(1);
        limits.setQueueCapacity(1);
        AiTaskRegistry registry = new AiTaskRegistry(limits);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ranWhenCancelled = new AtomicBoolean();
        try (var stages = new AiStageRunner(conversations, limits)) {
            var first = stages.blocking(message(1), registry.prepare("owner"), AiStageRunner.Phase.QUERY,
                    () -> { started.countDown(); return waitFor(release); }).subscribe();
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            var queued = registry.prepare("owner");
            queued.reserve();
            queued.register(2);
            queued.bind(stages.blocking(message(2), queued, AiStageRunner.Phase.INTENT,
                    () -> { ranWhenCancelled.set(true); return true; }).doFinally(ignored -> queued.close()).subscribe());
            assertThat(registry.cancel(2)).isEqualTo("QUEUE");
            var next = stages.blocking(message(3), registry.prepare("owner"), AiStageRunner.Phase.QUERY,
                    () -> "executed").toFuture();

            release.countDown();
            assertThat(next.get(3, TimeUnit.SECONDS)).isEqualTo("executed");
            assertThat(ranWhenCancelled).isFalse();
            first.dispose();
        }
    }

    /** 模拟一直阻塞的意图识别，断言阶段超时能中断工作线程并阻止开始后续阶段。 */
    @Test
    void intentTimeoutInterruptsBlockingStageAndDoesNotStartTheNextStage() throws Exception {
        AiConversationService conversations = mock(AiConversationService.class);
        when(conversations.isExecutionActive(any())).thenReturn(true);
        AiExecutionProperties limits = new AiExecutionProperties();
        limits.setIntentTimeoutSeconds(1);
        var began = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var nextRan = new AtomicBoolean();
        try (var stages = new AiStageRunner(conversations, limits)) {
            var execution = new AiTaskRegistry(limits).prepare("owner");
            var result = stages.blocking(message(1), execution, AiStageRunner.Phase.INTENT, () -> {
                began.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                }
                return true;
            }).flatMap(value -> Mono.fromSupplier(() -> nextRan.compareAndSet(false, true))).toFuture();
            assertThat(began.await(3, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> result.get(4, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(AiStageRunner.DeadlineExceeded.class)
                    .hasRootCauseMessage("INTENT_TIMEOUT");
            assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(nextRan).isFalse();
        }
    }

    /** 只有正在执行的原消息可以取得签票身份，不能复用同账号的其他请求或已经释放的执行句柄。 */
    @Test
    void remoteCallerIsBoundToOneLiveMessage() {
        var registry = new AiTaskRegistry(new AiExecutionProperties());
        var execution = registry.prepare("owner");
        assertThatThrownBy(() -> execution.requireCaller("owner", 101)).isInstanceOf(SecurityException.class);
        execution.reserve();
        execution.register(101);
        assertThat(execution.requireCaller("owner", 101).userId()).isEqualTo("owner");
        assertThatThrownBy(() -> execution.requireCaller("other", 101)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> execution.requireCaller("owner", 102)).isInstanceOf(SecurityException.class);
        execution.close();
        assertThatThrownBy(() -> execution.requireCaller("owner", 101)).isInstanceOf(SecurityException.class);
    }

    /** 分别触发单用户和实例总限额，再重复清理同一执行以确认名额只归还一次。 */
    @Test
    void capacityCountsAllAcceptedWorkAndCanOnlyBeReleasedOnce() {
        AiExecutionProperties limits = new AiExecutionProperties();
        limits.setMaxInFlight(2);
        limits.setMaxInFlightPerUser(1);
        AiTaskRegistry registry = new AiTaskRegistry(limits);
        var first = registry.prepare("first");
        var second = registry.prepare("second");
        first.reserve();
        assertThatThrownBy(() -> registry.prepare("first").reserve()).isInstanceOf(BusinessException.class);
        second.reserve();
        assertThatThrownBy(() -> registry.prepare("third").reserve()).isInstanceOf(BusinessException.class);
        first.close();
        first.close();
        var next = registry.prepare("first");
        next.reserve();
        assertThatThrownBy(() -> registry.prepare("third").reserve()).isInstanceOf(BusinessException.class);
        second.close();
        next.close();
    }

    /** 模拟登记成功后立即收到取消，验证稍后接入的订阅也会被撤销并释放名额。 */
    @Test
    void handleAttachedAfterCancellationIsDisposedAndCapacityReturns() {
        AiExecutionProperties limits = new AiExecutionProperties();
        limits.setMaxInFlight(1);
        var registry = new AiTaskRegistry(limits);
        var execution = registry.prepare("owner");
        execution.reserve();
        execution.register(1);
        registry.cancel(1);
        var stopped = new AtomicBoolean();
        execution.bind(Mono.never().doOnCancel(() -> stopped.set(true))
                .doFinally(ignored -> execution.close()).subscribe());
        await().atMost(Duration.ofSeconds(2)).untilTrue(stopped);
        var next = registry.prepare("next");
        next.reserve();
        next.close();
    }

    private static boolean waitFor(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static AgentMessage message(int id) {
        AgentMessage message = new AgentMessage();
        message.setMessageId(id);
        message.setExecutionDeadlineAt(Date.from(Instant.now().plusSeconds(20)));
        return message;
    }
}
