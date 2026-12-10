package com.easymall.entity.query;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * 已提取出明确规格条件时的商品候选查询。例如「绿色 XL 女装」先筛选分类，再检查同一条 SKU 的颜色和尺码。
 * SQL 在应用 SKU 条件后限制候选数，让排序靠后的合格商品也有机会被选中。
 *
 * @param onSaleStatus 商品表中的在售状态值
 * @param categoryIds 已解析的商城分类 ID，可匹配商品的直接分类或父分类
 * @param titleTerms 按标题查找时使用的商品词，在品类未对应到商城分类时使用
 * @param attributes 同一条 SKU 需要同时满足的规格条件
 * @param minPrice SKU 实价的含边界下限，未设置时为 null
 * @param maxPrice SKU 实价的含边界上限，未设置时为 null
 * @param inStock 是否要求同一条 SKU 的库存大于零
 * @param limit 返回的候选商品 ID 数量上限
 */
public record ShoppingSkuQuery(Integer onSaleStatus, Set<String> categoryIds, List<String> titleTerms,
                               List<Attribute> attributes, BigDecimal minPrice, BigDecimal maxPrice,
                               boolean inStock, int limit) {
    /**
     * 一个 SQL 规格条件。一个条件可有多个等效写法，例如商城中的「颜色」和「颜色分类」。
     *
     * @param names 可接受的目录属性名，空列表表示可查询 SKU 实际绑定的任意属性
     * @param values 片段模式使用第一项，等值模式可列出多个写法，例如 {@code xl} 和「XL 码」
     * @param fragment 是否在完整目录值内查找连续片段，尺码等属性通常使用等值模式
     */
    public record Attribute(List<String> names, List<String> values, boolean fragment) {}
}
