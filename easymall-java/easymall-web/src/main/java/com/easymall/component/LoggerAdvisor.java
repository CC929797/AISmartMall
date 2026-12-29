package com.easymall.component;

import com.easymall.observation.AiTrace;
import org.springframework.ai.chat.metadata.EmptyUsage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import reactor.core.publisher.Flux;
import java.util.concurrent.atomic.AtomicLong;

/** 仅提取模型标识、用量和时间。建流时捕获链路，每次订阅单独统计。 */
@Slf4j
public class LoggerAdvisor implements CallAdvisor, StreamAdvisor {
    private final boolean summaryEnabled;

    public LoggerAdvisor() {
        this(false);
    }

    public LoggerAdvisor(boolean summaryEnabled) {
        this(summaryEnabled, "CHAT");
    }

    private final AiTrace trace;

    private final String operation;

    public LoggerAdvisor(boolean summaryEnabled, String operation) {
        this.summaryEnabled = summaryEnabled;
        // 在阶段工作线程上保存当前链路。流式响应可能切换线程，届时再读 ThreadLocal 可能取不到原消息。
        this.trace = AiTrace.current();
        this.operation = operation;
    }
    @Override
    public String getName() {
        return getClass().getSimpleName();
    }
    @Override
    public int getOrder() {
        return 0;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        var call = new Call();
        try {
            ChatClientResponse response = chain.nextCall(request);
            call.accept(response);
            call.finish("ok");
            return response;
        } catch (RuntimeException failure) {
            call.finish("error");
            throw failure;
        }
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        Flux<ChatClientResponse> responses = chain.nextStream(request);
        // 每次订阅新建一个 Call，重试时重新计时，避免沿用上一次订阅的用量和分片数。
        return responses.transformDeferred(stream -> {
            var call = new Call();
            return stream.doOnNext(call::accept)
                    // 正常结束、异常和取消都要收尾。用户中途取消时可能还没有收到用量数据。
                    .doFinally(signal -> call.finish(switch (signal) {
                        case ON_COMPLETE -> "ok";
                        case CANCEL -> "cancel";
                        default -> "error";
                    }));
        });
    }

    private final class Call {
        final long started = System.nanoTime();
        final AtomicLong chunks = new AtomicLong();
        String model;
        Integer input;
        Integer output;

        synchronized void accept(ChatClientResponse response) {
            chunks.incrementAndGet();
            if (trace == AiTrace.NONE || response == null || response.chatResponse() == null) return;
            var metadata = response.chatResponse().getMetadata();
            if (metadata == null) return;
            if (metadata.getModel() != null && !metadata.getModel().isBlank()) model = metadata.getModel();
            var usage = metadata.getUsage();
            // OpenAI 流末尾给出累计用量，不能将各分片重复相加。全零占位不视为实测。
            if (usage == null || usage instanceof EmptyUsage) return;
            Integer in = usage.getPromptTokens();
            Integer out = usage.getCompletionTokens();
            if (in != null && in > 0) input = in;
            // 本帧已有正数输入用量时，允许输出为零。缺少有效计量的占位帧不能覆盖之前的统计。
            if (out != null && (out > 0 || (out == 0 && in != null && in > 0))) output = out;
        }

        synchronized void finish(String status) {
            trace.model(operation, model, input, output, status, started);
            // 此开关只控制额外的摘要日志。上面的链路用量统计独立执行。
            if (summaryEnabled) {
                log.info("模型调用结束，状态={}，分片数={}，耗时毫秒={}", status, chunks.get(),
                        (System.nanoTime() - started) / 1_000_000);
            }
        }
    }
}