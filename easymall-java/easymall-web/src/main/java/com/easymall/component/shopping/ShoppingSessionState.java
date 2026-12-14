package com.easymall.component.shopping;

import com.easymall.component.shopping.RequirementExtractor.CatalogSkuPhrase;
import com.easymall.service.ProductFactService.RecommendationResult;

import java.math.BigDecimal;
import java.util.List;

/**
 * 一条会话独有的导购状态。它独立于模型的聊天历史和 Token 预算，页面刷新后仍可继续使用。
 * 这里只记录需求、卡片位置和用户选中的规格。售价及库存每次使用前重新查库。
 * @param schemaVersion 状态数据的版本号
 * @param query 用户需求
 * @param latest 最新推荐结果
 * @param previous 上次推荐结果
 * @param selected 用户选中的 SKU
 */
public record ShoppingSessionState(int schemaVersion, Query query, CandidateList latest,
                                   CandidateList previous, SkuReference selected) {
    public static final int VERSION = 1;

    /**
     * 推荐结果先按实际出卡顺序生成列表，再在当前消息提交时填入版本。
     * 同个商品的不同 SKU 各占一格。规格失效时引用仍留在原来的格子里。
     */
    public static ShoppingSessionState pending(Query query, List<RecommendationResult> shownCards) {
        return new ShoppingSessionState(VERSION, query,
                new CandidateList(null, shownCards.stream().map(SkuReference::of).toList()), null, null);
    }

    /**
     * 发布一份新展示列表。消息 ID 就是列表版本，同一会话的一条消息只有一个最终结果。
     * 保留上份列表，供「原来那一批」使用。开始新导购时清掉已选规格，避免旧选中项成为新需求的参照。
     */
    public ShoppingSessionState publish(Integer messageId, ShoppingSessionState prior, boolean continuingTopic) {
        CandidateList earlier = null;
        SkuReference selection = null;
        if (prior != null) {
            earlier = prior.latest().positions().isEmpty() || latest.positions().equals(prior.latest().positions())
                    ? prior.previous() : prior.latest();
            // 筛选后已选 SKU 若仍在本批就保留。它已经被筛掉时，下一次相对查询需要从新列表重新确定参照。
            selection = continuingTopic && prior.selected() != null && latest.positions().contains(prior.selected()) ? prior.selected() : null;
        }
        return new ShoppingSessionState(VERSION, query, new CandidateList(messageId, latest.positions()), earlier, selection);
    }

    /** 详情卡只刷新被选规格，原推荐列表的版本和序号继续对应原来展示的结果。 */
    public ShoppingSessionState select(SkuReference reference) {
        return new ShoppingSessionState(schemaVersion, query, latest, previous, reference);
    }

    /** 商品编号和规格哈希共同定位一条 SKU。单独保存商品编号会丢失不同规格的区别。 */
    public record SkuReference(String productId, String skuHash) {
        public static SkuReference of(RecommendationResult card) {
            return new SkuReference(card.productId(), card.propertyValueIdHash());
        }
    }

    /** positions 按页面展示顺序保存，列表位置只用于定位，随后仍会复核真实状态。 */
    public record CandidateList(Integer messageId, List<SkuReference> positions) {}

    /**
     * 一份可重复执行的需求。目录路径额外带上经过确认的规格片段分界和整组尺寸。
     * 相对价格和重量单独保存参照事实，明确改预算时可以替换价格参照而不用改动其他条件。
     */
    public record Query(ShoppingRequirement requirement, CatalogSkuPhrase phrase, String recallText,
                        ReferenceFact cheaperThan, ReferenceFact lighterThan) {
        public static Query of(ShoppingRequirement requirement, CatalogSkuPhrase phrase, String recallText) {
            return new Query(requirement, phrase, recallText, null, null);
        }

        /**
         * 生成交给事实服务的硬条件。保留用户原有的含边界上限，同时要求低于参照价格。
         * 价格按商城的分精度比较，例如低于 32.50 元等价于最多 32.49 元。
         */
        public ShoppingRequirement effectiveRequirement() {
            BigDecimal maximum = requirement.maxPrice();
            if (cheaperThan != null) {
                BigDecimal relativeMaximum = cheaperThan.amount().subtract(new BigDecimal("0.01"));
                maximum = maximum == null ? relativeMaximum : maximum.min(relativeMaximum);
            }
            return requirement.withRelativeLimits(maximum, cheaperThan != null,
                    lighterThan == null ? null : lighterThan.amount());
        }
    }

    /** 记录建立相对条件时实际读取的参照 SKU、金额或克数和读取时间。 */
    public record ReferenceFact(SkuReference sku, BigDecimal amount, String readAt) {}
}
