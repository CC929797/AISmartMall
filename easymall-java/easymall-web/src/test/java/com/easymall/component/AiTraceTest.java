package com.easymall.component;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.easymall.observation.AiTrace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiTraceTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AiTrace trace = new AiTrace(meters, "trace-private", 987654, System.nanoTime());

    @Test void restoresScopeAndSeparatesFirstEventsWithoutIdentifierLabels() {
        assertThatThrownBy(() -> trace.scoped(() -> {
            assertThat(AiTrace.current()).isSameAs(trace);
            throw new IllegalStateException();
        })).isInstanceOf(IllegalStateException.class);
        assertThat(AiTrace.current()).isSameAs(AiTrace.NONE);
        trace.first(false);
        trace.first(false);
        new AiTrace(meters, "second", 2, System.nanoTime()).first(true);
        trace.span("stage", "QUERY", "ok", System.nanoTime());
        assertThat(meters.get("ai.response.first.token").timer().count()).isOne();
        assertThat(meters.get("ai.response.first.card").timer().count()).isOne();
        meters.forEachMeter(m -> assertThat(m.getId().getTags().toString()).doesNotContain("trace-private", "987654"));
    }

    @Test void cumulativeUsageIsRecordedOnceAndMissingIsNotZero() {
        var request = mock(ChatClientRequest.class);
        var chain = mock(StreamAdvisorChain.class);
        var empty = frame(new EmptyUsage());
        var full = frame(new DefaultUsage(41, 9));
        when(chain.nextStream(request)).thenReturn(Flux.just(empty, full, full, empty), Flux.just(empty));
        var advisor = trace.scoped(() -> new LoggerAdvisor(false, "CHAT"));
        advisor.adviseStream(request, chain).subscribeOn(Schedulers.parallel()).blockLast();
        advisor.adviseStream(request, chain).blockLast();
        // doFinally 可能运行在已唤醒订阅者之后。
        org.awaitility.Awaitility.await().untilAsserted(() -> {
            assertThat(meters.get("ai.tokens").tag("direction", "input").summary().totalAmount()).isEqualTo(41);
            assertThat(meters.get("ai.tokens").tag("direction", "output").summary().totalAmount()).isEqualTo(9);
            assertThat(meters.get("ai.tokens.unavailable").tag("direction", "input").counter().count()).isOne();
        });
    }

    @Test void logHasNoRequestOrRawResponseAndNoForgedLine() {
        Logger log = (Logger) LoggerFactory.getLogger(AiTrace.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        log.addAppender(events);
        try {
            trace.model("CHAT", "bad\nprivate-data", null, null, "error", System.nanoTime());
            trace.index("keyword", 1, List.of("P1"), s -> s, s -> 7);
            assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(line -> line.contains("inputTokens=null outputTokens=null"))
                    .anyMatch(line -> line.contains("P1@7"))
                    .noneMatch(line -> line.contains("private-data"));
        } finally {
            log.detachAppender(events);
        }
    }

    private ChatClientResponse frame(org.springframework.ai.chat.metadata.Usage usage) {
        var response = mock(ChatClientResponse.class);
        var chat = mock(ChatResponse.class);
        when(response.chatResponse()).thenReturn(chat);
        when(chat.getMetadata()).thenReturn(ChatResponseMetadata.builder().model("fixture").usage(usage).build());
        return response;
    }
}
