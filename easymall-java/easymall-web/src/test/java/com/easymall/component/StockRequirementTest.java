package com.easymall.component;

import com.easymall.component.shopping.RequirementExtractor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class StockRequirementTest {
    @ParameterizedTest
    @ValueSource(strings = {"推荐有库存的耳机", "找耳机，必须有库存", "现在有库存的耳机", "有货的耳机", "现货耳机"})
    void stockIsAConstraintNotAProductName(String input) {
        var requirement = RequirementExtractor.extract(input, null, null);
        assertThat(requirement.inStock()).isTrue();
        assertThat(RequirementExtractor.retrievalText(input, requirement)).contains("耳机").doesNotContain("库存", "有货", "现货");
    }

    @ParameterizedTest
    @ValueSource(strings = {"耳机没有库存也可以", "不要求有库存的耳机", "耳机有无库存都行", "无需有库存", "没有货"})
    void negativeAndOptionalPhrasesDoNotRequireStock(String input) {
        assertThat(RequirementExtractor.extract(input, null, null).inStock()).isFalse();
    }
}
