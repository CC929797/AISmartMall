package com.easymall.configuration;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/** 导购召回配置。参数可通过环境变量调整，便于在相同样本上比较两种模式。 */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties("ai.shopping")
public class ShoppingSearchProperties {
    /**
     * 检索模式。VECTOR 保留原来的向量召回与结果筛选，供回退和对照使用。HYBRID 为混合模式，先向量检索，再混合检索。
     */
    public enum RetrievalMode {
        VECTOR, HYBRID
    }

    /**
     * 混合模式用于正常导购。VECTOR 保留原来的向量召回与结果筛选，供回退和对照使用。
     */
    private RetrievalMode retrievalMode = RetrievalMode.HYBRID;
    /**
     * 每路最多读取的原始文档数。混合模式需要给重复 SKU 和后续过滤预留余量。
     */
    @Min(1)
    @Max(120)
    private int keywordTopK = 30;
    /**
     * 向量检索的 TOP-K。混合模式需要给重复 SKU 和后续过滤预留余量。
     */
    @Min(1)
    @Max(120)
    private int vectorTopK = 60;
    /**
     * 混合模式向量最低相似度。向量单路基线保留原配置。
     */
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double vectorThreshold = 0.45;
    /**
     * 每件商品在每路排名中保留的 SKU 上限。
     */
    @Min(1)
    @Max(10)
    private int skuPerProduct = 3;
    /**
     * RRF 分母中的平滑常量。越大时，前后名次的分数差越小。
     */
    @Min(1)
    @Max(1000)
    private int rrfConstant = 60;
}
