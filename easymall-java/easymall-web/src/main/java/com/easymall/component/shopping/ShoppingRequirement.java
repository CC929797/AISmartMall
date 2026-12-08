package com.easymall.component.shopping;

import java.math.BigDecimal;
import java.util.List;

/**
 * 导购服务用于筛选和排序的本轮需求。硬条件进入商品或 SKU 校验，
 * 用途与偏好用于挑选结果、排序和解释推荐。缺少约束的字段用 {@code null} 或空列表表达。
 *
 * @param minPrice SKU 最低价，单位为元，包含该价格。为空时没有下限
 * @param maxPrice SKU 最高价，单位为元，包含该价格。为空时没有上限
 * @param inStock 为 {@code true} 时要求 SKU 库存大于零。为 {@code false} 时用户未要求有货
 * @param category 用户指定的商品品类，可用于匹配商城分类或商品标题
 * @param brand 用户明确提到的品牌
 * @param model 用户明确提到的型号
 * @param referencedProductId 「还是刚才那款」等问法从同一会话历史定位到的单一商品 ID
 * @param measurements 数值规格约束，例如 32 GB 内存和 1 TB 硬盘。同一 SKU 必须满足列表中的每一项
 * @param attribute 颜色、尺码等按文本匹配的规格条件
 * @param purpose 用户明确提到的主要用途，例如 Java 开发
 * @param preferences 无线、静音等影响推荐选择的偏好
 * @param preferLowerPrice 为 {@code true} 时按更低的 SKU 价格优先排序
 * @param clarification 预算冲突、商品指代不清或规格暂不支持时用于追问的文案。为空时可继续检索
 */
public record ShoppingRequirement(BigDecimal minPrice, BigDecimal maxPrice, boolean inStock,
                                  String category, String brand, String model, String referencedProductId,
                                  List<Measurement> measurements, Attribute attribute, String purpose, List<String> preferences,
                                  boolean preferLowerPrice, String clarification) {
    /**
     * 是否含有需要在同一 SKU 上一起核对的价格、库存或具体规格条件。
     */
    public boolean hasSkuConstraints() {
        return minPrice != null || maxPrice != null || inStock || !measurements.isEmpty() || attribute != null;
    }

    /**
     * 用户给出了具体型号，或者明确指向历史中的一件商品。
     */
    public boolean hasExactTarget() {
        return model != null || referencedProductId != null;
    }

    /** 规格的物理维度或用途。统一单位后，前端展示仍可使用目录中录入的原始规格。
     */
    public enum Dimension {
        /**
         * 仅知道数值是容量，用户未指定它属于内存还是存储。单位为 GB。
         */
        CAPACITY,
        /**
         * 运行内存容量，单位为 GB。
         */
        MEMORY,
        /**
         * 硬盘或其他存储容量，单位为 GB。
         */
        STORAGE,
        /**
         * 长度，单位为毫米。
         */
        LENGTH,
        /**
         * 重量，单位为克。
         */
        WEIGHT
    }

    /**
     * 用户对规格数值的比较关系，例如「至少」包含边界，「低于」排除边界。
     */
    public enum Comparison {
        EXACT, AT_MOST, LESS_THAN, AT_LEAST, MORE_THAN;

        /**
         * 比较换算到相同单位的目录规格与用户要求。数值相同时，小数位数的差异不影响比较结果。
         *
         * @param observed 商品目录中读取并换算后的规格值
         * @param required 用户要求的规格值
         * @return 规格是否满足当前比较关系
         */
        public boolean matches(BigDecimal observed, BigDecimal required) {
            int comparison = observed.compareTo(required);
            return switch (this) {
                case EXACT -> comparison == 0;
                case AT_MOST -> comparison <= 0;
                case LESS_THAN -> comparison < 0;
                case AT_LEAST -> comparison >= 0;
                case MORE_THAN -> comparison > 0;
            };
        }
    }

    /**
     * 一条数值规格及其比较关系。{@code value} 使用 {@link Dimension} 对应的统一单位。
     * @param dimension 规格的物理维度或用途
     * @param value     规格值，使用 {@link Dimension} 对应的统一单位
     * @param comparison 比较关系，例如「至少」包含边界，「低于」排除边界
     */
    public record Measurement(Dimension dimension, BigDecimal value, Comparison comparison) {}

    /**
     * 需要精确匹配的文字规格，例如属性名为「颜色」、属性值为「白色」。
     */
    public record Attribute(String property, String value) {}
}
