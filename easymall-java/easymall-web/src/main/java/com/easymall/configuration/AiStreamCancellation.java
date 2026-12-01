package com.easymall.configuration;

import io.netty.channel.ChannelOption;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/**
 * 将聊天订阅的取消信号直接传给本次模型 HTTP 连接。
 * Spring AI 内部处理流式分片时，取消信号可能延迟传到底层。
 * 这里经 Reactor Context 关联订阅和连接，让取消时可以主动关闭正在读取的 HTTP 流。
 */
public final class AiStreamCancellation {
    /** Reactor Context 的内部键，只在当前响应式链路中传递。 */
    private static final Object STOP_SIGNAL = new Object();

    private AiStreamCancellation() {}

    /**
     * 创建聊天流使用的 HTTP 连接器，设置连接和读取时限。
     * 每次流式请求使用独立连接，让取消回调只关闭对应的模型请求。
     */
    static ReactorClientHttpConnector connector(AiExecutionProperties limits) {
        HttpClient client = HttpClient.newConnection()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.multiplyExact(limits.getConnectTimeoutSeconds(), 1000))
                .responseTimeout(Duration.ofSeconds(limits.getReadTimeoutSeconds()))
                .doOnResponse((response, connection) -> {
                    // 收到模型响应后，从当前请求的上下文取出信号，并把关闭操作绑定到这条连接。
                    Mono<Boolean> stop = response.currentContextView().getOrDefault(STOP_SIGNAL, null);
                    if (stop != null) stop.subscribe(ignored -> connection.dispose());
                });
        return new ReactorClientHttpConnector(client);
    }

    /**
     * 为每次订阅创建独立的取消信号。用户取消、阶段超时或正文达到本地上限，
     * 都会导致下游停止订阅，进而通知底层连接关闭。
     *
     * @param stream 模型返回的流式分片
     * @return 保留原分片内容并关联 HTTP 取消信号的流
     */
    public static <T> Flux<T> closeConnectionOnCancel(Flux<T> stream) {
        return Flux.defer(() -> {
            Sinks.One<Boolean> stop = Sinks.one();
            return stream.contextWrite(context -> context.put(STOP_SIGNAL, stop.asMono()))
                    .doOnCancel(() -> stop.tryEmitValue(true))
                    // 正常结束或失败时，结束信号监听。只有发出值的取消分支会执行关闭回调。
                    .doFinally(ignored -> stop.tryEmitEmpty());
        });
    }
}
