package com.easymall.component.shopping;

import java.math.BigDecimal;
import java.util.List;

/**
 * 导购服务用于筛选和排序的本轮需求。硬条件进入商品或 SKU 校验，
 * 用途与偏好用于挑选结果、排序和解释推荐。缺少约束的字段用 {@code null} 或空列表表达。
 * 例如「找 200 元以内有货的绿色 XL 衣服」，会保存品类、预算、库存要求以及颜色和尺码两条属性。
 * 每件候选商品都要找到同一条满足全部规格、预算和库存要求的 SKU。
 *
 * @param minPrice SKU 最低价，单位为元，包含该价格。为空时没有下限
 * @param maxPrice SKU 最高价，单位为元，包含该价格。为空时没有上限
 * @param inStock 为 {@code true} 时要求 SKU 库存大于零。为 {@code false} 时用户未要求有货
 * @param category 用户指定的商品品类。「衣服」等口语别名由事实服务解析为对应的商城分类
 * @param brand 用户明确提到的品牌
 * @param model 用户明确提到的型号
 * @param referencedProductId 「还是刚才那款」等问法从同一会话历史定位到的单一商品 ID
 * @param measurements 数值规格约束，例如 32 GB 内存和 1 TB 硬盘。同一 SKU 必须满足列表中的每一项
 * @param attributes 颜色、尺码、款名等在当前 SKU 上核对的规格条件。为空列表时无需核对文本规格
 * @param purpose 用户明确提到的主要用途，例如 Java 开发
 * @param preferences 无线、静音等影响推荐选择的偏好
 * @param preferLowerPrice 为 {@code true} 时按更低的 SKU 价格优先排序
 * @param clarification 预算冲突、商品指代不清或规格暂不支持时用于追问的文案。为空时可继续检索
 * @param verifiedWeightBelow 来自参照 SKU 的实测重量上限，单位为克，严格小于该值才算更轻
 * @param keepSkuVariants 取消预算后继续展示同一商品的不同规格。只控制出卡粒度，不参与价格和库存判断。
 *                        新导购及不含此字段的旧会话默认关闭，普通分类浏览仍然每个商品展示一款。
 */
public record ShoppingRequirement(BigDecimal minPrice, BigDecimal maxPrice, boolean inStock,
                                  String category, String brand, String model, String referencedProductId,
                                  List<Measurement> measurements, List<Attribute> attributes, String purpose, List<String> preferences,
                                  boolean preferLowerPrice, String clarification, BigDecimal verifiedWeightBelow,
                                  boolean keepSkuVariants) {
    /** 初次导购没有相对重量参照，沿用已有的预算、用途和规格提取入口。 */
    public ShoppingRequirement(BigDecimal minPrice, BigDecimal maxPrice, boolean inStock,
                               String category, String brand, String model, String referencedProductId,
                               List<Measurement> measurements, List<Attribute> attributes, String purpose,
                               List<String> preferences, boolean preferLowerPrice, String clarification) {
        this(minPrice, maxPrice, inStock, category, brand, model, referencedProductId, measurements,
                attributes, purpose, preferences, preferLowerPrice, clarification, null, false);
    }

    /** 在保留绝对预算、用途和规格的基础上，把相对条件一起交给 SKU 校验。 */
    ShoppingRequirement withRelativeLimits(BigDecimal maximum, boolean cheaper, BigDecimal weightBelow) {
        return new ShoppingRequirement(minPrice, maximum, inStock, category, brand, model, referencedProductId,
                measurements, attributes, purpose, preferences, preferLowerPrice || cheaper, clarification, weightBelow, keepSkuVariants);
    }
    /** 为只指定目录分类的问句构建需求。候选仍需通过在售状态与 SKU 数据校验。 */
    public static ShoppingRequirement forCategory(String category) {
        return forCategory(category, false);
    }

    /** 只剩品类时仍优先查完整目录。展示多少种规格不应改变品类识别或缩小商品候选范围。 */
    public boolean categoryOnly() {
        return category != null && equals(forCategory(category, keepSkuVariants));
    }

    private static ShoppingRequirement forCategory(String category, boolean keepSkuVariants) {
        return new ShoppingRequirement(null, null, false, category, null, null, null,
                List.of(), List.of(), null, List.of(), false, null, null, keepSkuVariants);
    }

    /**
     * 根据目录短语创建一份新的需求。例如「有货的粉钻款项链」补入商品词「项链」和款名「粉钻款」，同时带上原库存要求。
     *
     * @param category 这次识别出来的商品词，可为空
     * @param attribute 目录短语表达的单条规格条件
     * @return 以该商品词和规格查询的新需求，沿用原本的预算、库存和其他字段
     */
    ShoppingRequirement withCatalogAttribute(String category, Attribute attribute) {
        return new ShoppingRequirement(minPrice, maxPrice, inStock, category, brand, model, referencedProductId,
                measurements, List.of(attribute), purpose, preferences, preferLowerPrice, clarification, verifiedWeightBelow, keepSkuVariants);
    }

    /** 只判断是否还有真实的价格上下限。取消价格后不能为了展示多个规格而虚构一个最高价。 */
    public boolean hasPriceConstraint() {
        return minPrice != null || maxPrice != null;
    }

    /** 预算筛选与取消预算后的重查共用这一展示规则。保留规格不代表可以跳过任何一项硬条件。 */
    public boolean showSkuVariants() {
        return hasPriceConstraint() || keepSkuVariants;
    }

    /**
     * 是否含有需要在同一 SKU 上一起核对的价格、库存或具体规格条件。
     * 多个文本规格中任意一项存在，就需要检查候选的 SKU。品类由商品级校验处理。
     */
    public boolean hasSkuConstraints() {
        return hasPriceConstraint() || inStock || !measurements.isEmpty() || !attributes.isEmpty() || verifiedWeightBelow != null;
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
     * 一条需要在 SKU 上核对的规格。「绿色 XL」会保存为「颜色=绿色」和「尺码=xl」两条记录。
     *
     * @param property 规范化后的属性名。只知道款名时为空字符串，允许查实际绑定的任意属性
     * @param value 规范化后的属性值，例如「XL 码」统一为「xl」
     * @param fragment 是否允许款名出现在更长的目录值中。尺码等完整规格仍使用等值匹配
     */
    public record Attribute(String property, String value, boolean fragment) {
        /** 默认使用规范值相等进行匹配，适用于尺码等要求完整值的规格。 */
        public Attribute(String property, String value) {
            this(property, value, false);
        }
    }
}
