package com.easymall.configuration;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * 用户端购物助手的执行配置，绑定到配置文件的 ai.execution 节点。
 * <p>线程数和队列长度约束阻塞阶段，并发名额约束从受理到终结的整条请求。
 * 各项默认值可独立调整，启动时会校验数值范围。</p>
 */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties("ai.execution")
public class AiExecutionProperties {
    /**
     * 从消息受理时计算总截止时间，覆盖排队、识别、检索和生成。单位为秒。
     */
    @Min(1)
    private int timeoutSeconds = 60;
    /**
     * 执行阻塞阶段的线程数，例如同步模型调用、ES 检索和数据库查询。
     */
    @Min(1)
    @Max(64)
    private int workers = 8;
    /**
     * 待执行阶段在线程池中能排队的数量。队列满时拒绝提交，执行服务将返回繁忙结果。
     */
    @Min(1)
    @Max(1024)
    private int queueCapacity = 16;
    /**
     * 单个 Web 实例允许的在途请求数，包含排队及正在读取异步模型流的请求。
     */
    @Min(1)
    @Max(1024)
    private int maxInFlight = 16;
    /**
     * 同一用户在本实例下跨会话使用的在途名额，单会话的活动消息仍由数据库约束。
     */
    @Min(1)
    @Max(128)
    private int maxInFlightPerUser = 2;
    /**
     * 意图识别阶段的时限，执行时还要受总截止时间约束。单位为秒。
     */
    @Min(1)
    private int intentTimeoutSeconds = 15;
    /**
     * 商品或 FAQ 向量检索阶段的时限，同时作为默认 ES 读取超时。单位为秒。
     */
    @Min(1)
    private int retrievalTimeoutSeconds = 15;
    /**
     * 历史、商品详情或订单的单次数据库查询阶段时限。单位为秒。
     */
    @Min(1)
    private int queryTimeoutSeconds = 10;
    /**
     * 商品二次筛选或普通流式回答的生成阶段时限。单位为秒。
     */
    @Min(1)
    private int generationTimeoutSeconds = 40;
    /**
     * 同步聊天与流式聊天建立 HTTP 连接的时限。流式客户端传给 Reactor Netty 时会换算成毫秒。
     */
    @Min(1)
    @Max(3600)
    private int connectTimeoutSeconds = 5;
    /**
     * 模型 HTTP 读取超时。流式请求迟迟没有新数据时也受该配置约束。单位为秒。
     */
    @Min(1)
    private int readTimeoutSeconds = 30;
    /**
     * 是否允许在原阶段预算内对只读模型请求补试一次。默认开启，需要对照单次调用时可配置
     * ai.execution.model-retry-enabled=false。该选项不影响业务查询、整体截止时间和已输出正文的流。
     */
    private boolean modelRetryEnabled = true;
    /** 兼容端点需支持 stream_options.include_usage 才能开启。 */
    private boolean streamUsage;
    /**
     * 发送给 OpenAI 兼容模型的生成 Token 上限。
     */
    @Min(1)
    @Max(32768)
    private int maxOutputTokens = 2048;
    /**
     * 应用本地累计流式正文的上限，按 Java 字符计算，为 MySQL TEXT 列的 UTF-8 字节限制留出余量。
     */
    @Min(2)
    @Max(16000)
    private int maxOutputChars = 12000;
    /**
     * 每轮恢复扫描最多读取的消息数，限制一次调度处理的数据库负载。
     */
    @Min(1)
    @Max(500)
    private int recoveryBatchSize = 50;
}
