package com.easymall.component;

import com.easymall.observation.AiTrace;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.stereotype.Component;

/** 复用 Spring AI 同步向量调用的观测，不读取请求文本，也不把后台建索引计入对话。 */
@Component
public final class EmbeddingUsageHandler implements ObservationHandler<EmbeddingModelObservationContext> {
    private record Attempt(AiTrace trace, long started) {}

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof EmbeddingModelObservationContext;
    }

    @Override
    public void onStart(EmbeddingModelObservationContext context) {
        var trace = AiTrace.current();
        // 把消息链路和开始时间保存在本次向量请求的上下文中，并发调用各自读取自己的记录。
        if (trace != AiTrace.NONE) context.put(Attempt.class, new Attempt(trace, System.nanoTime()));
    }

    @Override
    public void onStop(EmbeddingModelObservationContext context) {
        Attempt attempt = context.get(Attempt.class);
        if (attempt == null) return;
        var metadata = context.getResponse() == null ? null : context.getResponse().getMetadata();
        var usage = metadata == null ? null : metadata.getUsage();
        Integer tokens = usage == null ? null : usage.getPromptTokens();
        attempt.trace().model("EMBEDDING", metadata == null ? null : metadata.getModel(),
                tokens != null && tokens > 0 ? tokens : null, null,
                context.getError() == null ? "ok" : "error", attempt.started());
    }
}
