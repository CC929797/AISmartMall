package com.easymall.service;

import com.easymall.commonent.EsSearchComponent;
import com.easymall.component.shopping.ShoppingFollowUp;
import com.easymall.component.shopping.ShoppingRequirement;
import com.easymall.configuration.ShoppingSearchProperties;
import com.easymall.service.ProductFactService.ProductMatch;
import com.easymall.service.ProductFactService.RecommendationResult;
import com.easymall.service.ProductSearchService.Recall;
import com.easymall.service.ProductSearchService.SkuKey;
import com.easymall.task.RagDataTask;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.VectorStore;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProductSearchServiceTest {
    private final ProductFactService facts = mock(ProductFactService.class);
    private final RagDataTask rag = mock(RagDataTask.class);
    private final ShoppingSearchProperties options = new ShoppingSearchProperties();
    private final ProductSearchService search = new ProductSearchService(
            mock(EsSearchComponent.class), mock(VectorStore.class), rag, facts, options);

    @Test
    void reciprocalRanksPreferSharedSkuAndProvideDeterministicTies() {
        var green = new SkuKey("P", "GREEN");
        var red = new SkuKey("P", "RED");
        var shared = new SkuKey("S", "XL");

        // 前两项虽然来自同一件商品，却是不同 SKU。只有两路都命中的 XL 会叠加名次分。
        assertThat(ProductSearchService.fuse(List.of(green, shared), List.of(red, shared), 60))
                .containsExactly(shared, green, red);
    }

    @Test
    void actualSkuHitKeepsItsPlaceAndCannotFuseWithUnavailableSize() {
        options.setSkuPerProduct(2);
        var requirement = ShoppingRequirement.forCategory("女装");
        var followUp = new ShoppingFollowUp("女装", ShoppingFollowUp.Kind.NEW_SEARCH, null, List.of());
        var recall = new Recall(List.of("SWEATER"), List.of(new SkuKey("SWEATER", null),
                new SkuKey("SWEATER", "GREENXL"), new SkuKey("SWEATER", "GREEN2XL")), null, null);
        when(facts.matchSkus(List.of("SWEATER"), requirement)).thenReturn(List.of(
                match("SWEATER", "REDXL"), match("SWEATER", "GREENXL"), match("SWEATER", "OTHER")));

        var result = search.rank(recall, requirement, followUp);

        assertThat(result.keywordRanks()).containsExactly(new SkuKey("SWEATER", "REDXL"), new SkuKey("SWEATER", "GREENXL"));
        assertThat(result.vectorRanks()).containsExactly(new SkuKey("SWEATER", "GREENXL"));
        assertThat(result.cards()).extracting(RecommendationResult::propertyValueIdHash).containsExactly("GREENXL");
    }

    @Test
    void verifiedHistoryCanSupplyTheNewBudgetSkuAfterBothSourcesMiss() {
        var requirement = com.easymall.component.shopping.RequirementExtractor.extract("鱼竿，换成20元以内", null, null);
        var followUp = new ShoppingFollowUp("鱼竿，换成20元以内", ShoppingFollowUp.Kind.PRICE_CHANGE, null, List.of("ROD"));
        when(rag.publishedProductReferences(List.of("ROD"))).thenReturn(List.of("ROD"));
        when(facts.matchSkus(List.of("ROD"), requirement)).thenReturn(List.of(match("ROD", "ROD36")));

        var result = search.rank(new Recall(List.of(), List.of(), null, null), requirement, followUp);

        assertThat(result.cards()).extracting(RecommendationResult::propertyValueIdHash).containsExactly("ROD36");
        assertThat(result.fusedRanks()).isEmpty();
    }

    private static ProductMatch match(String productId, String skuHash) {
        var card = new RecommendationResult(productId, productId, "", 0, skuHash,
                new BigDecimal("18.16"), new BigDecimal("18.16"), 7, List.of(), "now", List.of());
        return new ProductMatch(card, 0);
    }
}
