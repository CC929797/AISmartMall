package com.easymall.component.shopping;

import com.easymall.component.AiHistoryContext.History;

import java.util.List;

/** 识别依赖上一轮的三个导购问法，提供本轮要检索的条件和可复用的商品引用。 */
public record ShoppingFollowUp(String question, Kind kind, String productId, List<String> priorCandidates) {
    public enum Kind { NEW_SEARCH, TARGET_REPLY, SAME_PRODUCT, PRICE_CHANGE }

    public static ShoppingFollowUp resolve(String question, History history) {
        if (history.pendingTargetQuestion() != null) {
            String target = RequirementExtractor.targetReply(question);
            if (target != null) {
                return new ShoppingFollowUp(RequirementExtractor.answerTargetQuestion(target, history.pendingTargetQuestion()),
                        Kind.TARGET_REPLY, null, List.of());
            }
        }
        var previous = history.previousShopping();
        List<String> ids = previous == null ? List.of() : previous.productIds();
        if (RequirementExtractor.refersToSameProduct(question)
                || (previous != null && RequirementExtractor.isBareMeasurement(question))) {
            return new ShoppingFollowUp(question, Kind.SAME_PRODUCT, ids.size() == 1 ? ids.getFirst() : null, List.of());
        }
        if (previous != null && RequirementExtractor.changesBudget(question)) {
            // 换预算沿用商品方向。只把之前的商品补为候选，规格与预算重新按本轮要求校验。
            String category = RequirementExtractor.knownCategory(previous.question());
            String query = RequirementExtractor.knownCategory(question) == null && category != null
                    ? category + "，" + question : question;
            return new ShoppingFollowUp(query, Kind.PRICE_CHANGE, null, ids);
        }
        return new ShoppingFollowUp(question, Kind.NEW_SEARCH, null, List.of());
    }

    public boolean usesHistory() {
        return kind != Kind.NEW_SEARCH;
    }

    public boolean needsProductTarget() {
        return kind == Kind.SAME_PRODUCT && productId == null;
    }
}
