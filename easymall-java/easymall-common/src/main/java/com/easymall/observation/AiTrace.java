package com.easymall.observation;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/** 一次受理对应一条链路。ID 仅进入日志，指标标签只使用内部枚举或固定分类。 */
public final class AiTrace {
    private static final Logger LOG = LoggerFactory.getLogger(AiTrace.class);
    private static final ThreadLocal<AiTrace> CURRENT = new ThreadLocal<>();
    // 后台任务可能没有关联的聊天消息。使用空对象后，检索等共用代码可以直接调用观测方法。
    public static final AiTrace NONE = new AiTrace(null, null, null, 0);
    private final MeterRegistry meters;
    private final String traceId;
    private final Integer messageId;
    private final long start;
    private final AtomicBoolean first = new AtomicBoolean();

    public AiTrace(MeterRegistry meters, String traceId, Integer messageId, long start) {
        this.meters = meters;
        this.traceId = traceId;
        this.messageId = messageId;
        this.start = start;
    }

    // 仅覆盖阶段工作线程内的同步调用。异步订阅在建流时捕获实例，不依赖线程继承。
    public static AiTrace current() {
        AiTrace trace = CURRENT.get();
        return trace == null ? NONE : trace;
    }

    public <T> T scoped(Supplier<T> work) {
        AiTrace previous = CURRENT.get();
        CURRENT.set(this);
        try {
            return work.get();
        } finally {
            // 线程池会复用线程。最外层调用结束时清理绑定，嵌套调用结束时恢复外层消息的链路。
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    // 这里只捕获记录指标和日志时的异常。业务代码由 scoped 执行，异常仍交给原来的流程处理。
    private void observe(Runnable record) {
        if (this == NONE) return;
        try {
            record.run();
        } catch (RuntimeException ignored) {
            LOG.warn("AI observation unavailable traceId={} messageId={}", traceId, messageId);
        }
    }

    // nanoTime 只用于计算时间差。指标保留纳秒精度，日志换算为毫秒方便排查。
    private void timer(String name, long nanos, String... tags) {
        if (meters != null) meters.timer(name, tags).record(nanos, TimeUnit.NANOSECONDS);
    }

    public void accepted(boolean duplicate) {
        observe(() -> {
            long nanos = System.nanoTime() - start;
            LOG.info("AI traceId={} messageId={} event=accept duplicate={} ms={}", traceId, messageId, duplicate, nanos / 1000000);
            timer("ai.accept.duration", nanos, "duplicate", Boolean.toString(duplicate));
        });
    }

    public void first(boolean card) {
        observe(() -> {
            // 卡片事件和完成事件可能携带同一批卡片。用原子操作确保每条消息只统计一次首响应。
            if (!first.compareAndSet(false, true)) return;
            long nanos = System.nanoTime() - start;
            LOG.info("AI traceId={} messageId={} event=first kind={} ms={}", traceId, messageId, card ? "card" : "text", nanos / 1000000);
            timer(card ? "ai.response.first.card" : "ai.response.first.token", nanos);
        });
    }

    public void terminal(String status, String business, String code) {
        observe(() -> {
            long nanos = System.nanoTime() - start;
            LOG.info("AI traceId={} messageId={} event=terminal status={} business={} code={} ms={}",
                    traceId, messageId, status, business, code, nanos / 1000000);
            timer("ai.request.duration", nanos, "status", status);
        });
    }

    public void span(String kind, String phase, String status, long started) {
        observe(() -> {
            long nanos = System.nanoTime() - started;
            LOG.info("AI traceId={} messageId={} event={} phase={} status={} ms={}",
                    traceId, messageId, kind, phase, status, nanos / 1000000);
            timer("ai." + kind + ".duration", nanos, "phase", phase, "status", status);
        });
    }

    // kind 和 result 会成为指标标签，只传固定分类，避免每个用户或商品都产生一套指标。
    public void decision(String kind, String result) {
        observe(() -> {
            LOG.info("AI traceId={} messageId={} event={} result={}", traceId, messageId, kind, result);
            if (meters != null) meters.counter("ai.decision", "kind", kind, "result", result).increment();
        });
    }

    public void prompt(String type, long version) {
        observe(() -> LOG.info("AI traceId={} messageId={} event=prompt type={} version={}", traceId, messageId, type, version));
    }

    private static String identifier(Object value) {
        return value != null && value.toString().matches("[a-zA-Z0-9._:/-]{1,96}") ? value.toString() : "unknown";
    }

    /** 仅接收公开商品或 FAQ 编号与实际文档版本，不记录问句、向量、订单或 SKU 内容。 */
    public <T> void index(String lane, int raw, List<T> visible, Function<T, ?> id, Function<T, ?> version) {
        observe(() -> {
            // 同一商品的多个 SKU 可能共享一个文档版本。只对日志里的编号和版本去重、截断，visible 仍统计全部可见文档。
            var ids = visible.stream().map(item -> identifier(id.apply(item)) + "@" + identifier(version.apply(item)))
                    .distinct().limit(64).toList();
            LOG.info("AI traceId={} messageId={} event=index lane={} raw={} visible={} candidates={}",
                    traceId, messageId, lane, raw, visible.size(), ids);
            if (meters != null) meters.summary("ai.retrieval.visible", "lane", lane).record(visible.size());
        });
    }

    public void model(String operation, String name, Integer input, Integer output, String status, long started) {
        observe(() -> {
            long nanos = System.nanoTime() - started;
            LOG.info("AI traceId={} messageId={} event=model operation={} model={} inputTokens={} outputTokens={} status={} ms={}",
                    traceId, messageId, operation, identifier(name), input, output, status, nanos / 1000000);
            timer("ai.model.duration", nanos, "operation", operation, "status", status);
            tokens(operation, "input", input);
            // 向量模型返回数值向量，没有生成正文的输出 Token，因此跳过这个方向。
            if (!"EMBEDDING".equals(operation)) tokens(operation, "output", output);
        });
    }

    private void tokens(String operation, String direction, Integer tokens) {
        if (meters == null) return;
        // 缺失用量只累计缺失次数。把未知值当成零会拉低每次调用的平均用量。
        if (tokens == null) meters.counter("ai.tokens.unavailable", "operation", operation, "direction", direction).increment();
        else meters.summary("ai.tokens", "operation", operation, "direction", direction).record(tokens);
    }
}
