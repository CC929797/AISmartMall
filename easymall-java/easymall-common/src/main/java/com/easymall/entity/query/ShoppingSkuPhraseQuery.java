package com.easymall.entity.query;

import java.math.BigDecimal;
import java.util.List;

/**
 * 目录短语查询参数。将同一条问句的多个候选分界一次交给 MyBatis，由目录检验哪些分界成立。
 * 例如「竹炭分区、带 3E 棕的床垫」可以用「竹炭分区 / 床垫」作为一个分界，再追加「3E 棕」作为必选条件。
 * 候选分界之间可以择一，确定分界后，文字规格、整组尺寸、预算和库存都须在同一条 SKU 上成立。
 *
 * @param terms 原话中可能成立的「主规格片段、商品词」组合，同一轮可提交多个待验证的分界
 * @param requiredAttributes 每个分界共用的附加规格，必须全部在同一条 SKU 绑定的属性中命中
 * @param dimensionPatterns 由尺寸和单位换算生成的正则。每组长宽须出现在同一个已绑定属性值中
 * @param onSaleStatus 商品表中的在售状态值
 * @param minPrice SKU 实价的含边界下限，未设置时为 null
 * @param maxPrice SKU 实价的含边界上限，未设置时为 null
 * @param inStock 是否要求命中规格的库存大于零
 * @param limit SQL 排序后返回的候选行上限，页面卡片数量由上层另外限制
 */
public record ShoppingSkuPhraseQuery(List<Term> terms, List<Term> requiredAttributes, List<String> dimensionPatterns,
                                     Integer onSaleStatus, BigDecimal minPrice, BigDecimal maxPrice, boolean inStock, int limit) {
    /**
     * 原话的一种解释。例如「粉红棕口红」可生成片段「粉红棕」和商品词「口红」。
     *
     * @param fragment 从原话保留的连续规格文本，可包含数字、字母和标点。仅查整组尺寸时可为空
     * @param canonicalSize 片段符合尺码写法时的规范值，例如「XL 码」为 {@code xl}，其他片段为空字符串
     * @param subject 商品词，需匹配商品标题或目录分类，为空时只按规格查找
     */
    public record Term(String fragment, String canonicalSize, String subject) {}

    /**
     * 一条目录命中。使用商品 ID 和 SKU 标识定位具体规格，同一商品可以同时命中多个 SKU。
     *
     * @param productId 命中规格所属的商品 ID
     * @param skuHash SKU 的属性值 ID 组合标识，出卡后也用于详情页预选规格
     * @param fragment 由该 SKU 属性证实的规格片段，用于二次核验及选定分界
     * @param subject 该命中使用的商品词，用于区分不同的分界解释
     */
    public record Match(String productId, String skuHash, String fragment, String subject) {}
}
