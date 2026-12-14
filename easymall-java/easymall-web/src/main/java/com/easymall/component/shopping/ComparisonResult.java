package com.easymall.component.shopping;

import com.easymall.service.ProductFactService;
import com.easymall.service.ProductFactService.RecommendationResult;
import com.easymall.service.ProductFactService.Specification;

import java.math.BigDecimal;
import java.util.List;

/**
 * 比较卡的结构化数据。每列来自同一次事实查询的一条确切 SKU，按用户指定的先后顺序保存。
 * 所有规格名称和值保持商城原文，重量另提供统一的克数。字段为空时由页面显示「未提供」。
 */
public record ComparisonResult(List<Item> items) {
    public record Item(String productId, String skuHash, String name, BigDecimal price, Integer stock,
                       BigDecimal weightGrams, List<Specification> specifications, String factsReadAt) {
        /** 仅使用已重新校验的卡片数据，避免旧价或模型生成的数值流入对比。 */
        public static Item from(RecommendationResult card) {
            return new Item(card.productId(), card.propertyValueIdHash(), card.productName(),
                    card.price(), card.stock(), ProductFactService.verifiedWeightGrams(card.specifications()),
                    card.specifications(), card.factsReadAt());
        }
    }
}
