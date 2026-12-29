package com.easymall.configuration;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** 装配购物助手使用的聊天模型与向量检索使用的 Embedding 模型。 */
@Configuration
public class SpringAIConfiguration {
    /**
     * 以下指定的是Dashscope（自定义模型）的配置
     */
    @Value("${spring.ai.dashscope.base-url:}")
    private String dashscopeBaseUrl;

    @Value("${spring.ai.dashscope.api-key:}")
    private String dashscopeApiKey;

    @Value("${spring.ai.dashscope.embedding.model:}")
    private String dashscopeEmbeddingModel;

    /**
     * 创建购物助手的 ChatClient，沿用 Spring AI 已解析的模型参数和服务地址。
     * 同步意图识别与商品筛选使用 RestClient，流式回答使用支持主动关闭连接的 WebClient。
     *
     * @param openAiChatModel 自动装配的聊天模型，沿用模型选项，仅对当前聊天客户端接管重试
     * @param openAiApi 已按项目配置装配的模型 API，提供服务地址、请求路径和认证
     * @param webClients 流式客户端构建器来源
     * @param restClients 同步客户端构建器来源
     * @param limits 连接时限与生成 Token 上限等配置
     * @return 购物助手注入使用的聊天客户端
     */
    @Bean
    public ChatClient chatClient(OpenAiChatModel openAiChatModel, OpenAiApi openAiApi,
                                 ObjectProvider<WebClient.Builder> webClients, ObjectProvider<RestClient.Builder> restClients,
                                 AiExecutionProperties limits) {
        Map<String,Object> extraBody = new HashMap<>();
        extraBody.put("enable_thinking",false);
        // 在当前购物助手的构建器上配置连接取消，以便每次流式请求独立停止。
        WebClient.Builder streamingClient = webClients.getIfAvailable(WebClient::builder).clone()
                .clientConnector(AiStreamCancellation.connector(limits));
        // 同步意图分析和 FAQ 选择走 RestClient，不会继承上面 WebClient 的连接/读取超时。
        // 部分阻塞式 HTTP 客户端不能立刻响应线程中断，额外限制底层等待时间，防止超时后长期占用工作线程。
        // 复制构建器以保留已有的拦截器，同时避免改变其他业务对 RestClient 的使用方式。
        var httpLimits = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(Duration.ofSeconds(limits.getConnectTimeoutSeconds()))
                .withReadTimeout(Duration.ofSeconds(limits.getReadTimeoutSeconds()));
        RestClient.Builder synchronousClient = restClients.getIfAvailable(RestClient::builder).clone()
                .requestFactory(ClientHttpRequestFactoryBuilder.detect().build(httpLimits));
        // 创建购物助手的聊天模型，并配置流式客户端。
        OpenAiChatModel cancellableChat = openAiChatModel.mutate()
                // 同步聊天也由 AiStageRunner 按消息剩余时间决定是否补试。关闭此客户端内部的循环和退避，
                // 避免一次应用层请求又在 SDK 里执行多轮。其他客户端和离线索引任务的装配不受影响。
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
                .openAiApi(openAiApi.mutate().restClientBuilder(synchronousClient)
                        .webClientBuilder(streamingClient).build())
                .build();
        // 创建购物助手的聊天客户端，并配置默认选项。
        return ChatClient.builder(cancellableChat)
                .defaultOptions(OpenAiChatOptions.builder()
                        .extraBody(extraBody)
                        .internalToolExecutionEnabled(false)
                        .streamUsage(limits.isStreamUsage())
                        .maxTokens(limits.getMaxOutputTokens())
                        .build())
                .build();
    }

    /**
     * 指定EmbeddingModel的实现(默认)
     * @param openAiEmbeddingModel
     * @return
     */
    @Primary
    @Bean
    public EmbeddingModel embeddingModel(OpenAiEmbeddingModel openAiEmbeddingModel) {
        return openAiEmbeddingModel;
    }

    //如果 使用其他的向量模型,比如豆包的就开启下面这个,豆包没有按照标准的openai标准,所以需要自定义向量模型解析
    /*
    @Bean
    @Primary
    public EmbeddingModel embeddingModel() {
        return new CustomMultimodalEmbeddingModel(otheraiBaseUrl, otheraiEmbeddingsPath,otheraiApiKey, otheraiEmbeddingModel);
    }
*/

    //本地ollama 配置
/*
    @Bean
    @Primary
    public ChatClient chatClient(OllamaChatModel ollamaChatModel) {
        return ChatClient.builder(ollamaChatModel)
                .defaultOptions(OllamaChatOptions.builder().disableThinking().build())//禁用思考
                .build();
    }
*/

/*    @Bean
    @Primary
    public EmbeddingModel embeddingModel(OllamaEmbeddingModel ollamaEmbeddingModel) {
        return ollamaEmbeddingModel;
    }*/
}
