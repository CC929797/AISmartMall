package com.easymall.component.shopping;

import com.easymall.component.AiHistoryContext.History;

import java.util.List;

/**
 * 保存本轮导购如何使用会话历史。后续用问句提取需求，并根据商品引用确定可检查的候选。
 *
 * @param question 供后续导购使用的问句。补答商品名称或调整预算时，可能带上上一轮的信息
 * @param kind 本轮命中的分支，例如补答名称、沿用同款或更改预算
 * @param productId 明确要继续查的单一商品 ID。需要追问目标或未指定唯一商品时为空
 * @param priorCandidates 调整预算时可以重新检查的上一轮商品 ID 列表
 */
public record ShoppingFollowUp(String question, Kind kind, String productId, List<String> priorCandidates) {
    public enum Kind { NEW_SEARCH, TARGET_REPLY, SAME_PRODUCT, PRICE_CHANGE }

    /**
     * 根据用户本轮原话和近期会话，决定是否接着上一轮导购以及怎样接续。
     * 按补答商品名称、沿用同款、调整预算、新问题的顺序检查，首个命中的分支直接返回。
     * 这里只整理问句和商品引用。候选召回、发布状态和 SKU 的实际价格、库存、规格由后续步骤处理。
     *
     * @param question 用户本轮发送的原话
     * @param history 已加载的会话历史，包含可能存在的上一轮导购和待补答的原问题
     * @return 给意图识别和商品搜索使用的导购上下文
     */
    public static ShoppingFollowUp resolve(String question, History history) {
        // 上一轮如果追问了「你指的是哪款商品」，这里保存的是触发追问的用户原问题。
        if (history.pendingTargetQuestion() != null) {
            String target = RequirementExtractor.targetReply(question);
            if (target != null) {
                // 「就叫鱼竿」补足了名称。把它与原问题里的「给我 3.6 米的」合到一起，保留用户已经说过的规格。
                // 此时只有商品名或型号线索，productId 留空，供后续搜索确定具体商品。
                return new ShoppingFollowUp(RequirementExtractor.answerTargetQuestion(target, history.pendingTargetQuestion()),
                        Kind.TARGET_REPLY, null, List.of());
            }
        }
        // 取紧接着本轮的导购上下文。ID 来自上一轮卡片里仍可引用的商品，没有导购上下文时用空列表。
        var previous = history.previousShopping();
        List<String> ids = previous == null ? List.of() : previous.productIds();
        // 「还是刚才那款」属于明确指代。只有上一轮是导购时，才把「3.6 米的」这类单独的数值规格当作接续。
        if (RequirementExtractor.refersToSameProduct(question)
                || (previous != null && RequirementExtractor.isBareMeasurement(question))) {
            // 一件可引用商品时锁定它的 ID。多件或没有可引用商品时留空，由后续追问具体是哪件。
            return new ShoppingFollowUp(question, Kind.SAME_PRODUCT, ids.size() == 1 ? ids.getFirst() : null, List.of());
        }
        // 上一轮是导购，本轮有「太贵」「换成」等调整措辞，并且能提取预算上限时，才进入换预算分支。
        if (previous != null && RequirementExtractor.changesBudget(question)) {
            String category = RequirementExtractor.knownCategory(previous.question());
            // 本轮只说「太贵了，换成 20 元以内」时，可补入上一轮已识别的品类，例如「鱼竿」。
            // 本轮已有明确品类时使用本轮问句。旧规格不自动拼入新问句。
            String query = RequirementExtractor.knownCategory(question) == null && category != null ? category + "，" + question : question;
            // 保存旧商品 ID 用于补充候选。同时允许召回新的商品，再用本轮条件重新核对每条 SKU。
            return new ShoppingFollowUp(query, Kind.PRICE_CHANGE, null, ids);
        }
        // 原样交给后续流程。后续可以尝试按目录查询，也可以识别为订单、普通问答等意图。
        return new ShoppingFollowUp(question, Kind.NEW_SEARCH, null, List.of());
    }

    /** 本轮是否命中了接续导购的规则。调用方据此保留导购上下文并跳过独立的分类浏览。 */
    public boolean usesHistory() {
        return kind != Kind.NEW_SEARCH;
    }

    /** 用户想沿用同一款，但历史商品无法唯一确定时，提示用户补充商品名称或型号。 */
    public boolean needsProductTarget() {
        return kind == Kind.SAME_PRODUCT && productId == null;
    }
}
