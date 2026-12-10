package com.easymall.entity.query;

import java.math.BigDecimal;
import java.util.List;

/**
 * 目录短语查询参数。将同一条问句的多个候选分界一次交给 MyBatis，由目录检验哪些分界成立。
 * 商品状态查商品表，预算和库存查绑定了匹配属性的同一条 SKU。
 *
 * @param terms 原话中可能成立的「规格片段、商品词」组合
 * @param onSaleStatus 商品表中的在售状态值
 * @param minPrice SKU 实价的含边界下限，未设置时为 null
 * @param maxPrice SKU 实价的含边界上限，未设置时为 null
 * @param inStock 是否要求命中规格的库存大于零
 * @param limit SQL 排序后返回的候选行上限，页面卡片数量由上层另外限制
 */
public record ShoppingSkuPhraseQuery(List<Term> terms, Integer onSaleStatus, BigDecimal minPrice,
                                     BigDecimal maxPrice, boolean inStock, int limit) {
    /**
     * 原话的一种解释。例如「粉红棕口红」可生成片段「粉红棕」和商品词「口红」。
     *
     * @param fragment 从原话保留的连续规格文本，可包含数字、字母和标点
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
