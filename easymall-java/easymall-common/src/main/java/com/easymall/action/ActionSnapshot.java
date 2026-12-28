package com.easymall.action;

import java.math.BigDecimal;
import java.util.List;

/**
 * AI 动作确认内容。
 * 服务端从订单事实构建的确认内容。取消时包含整个支付组，退款时只包含选定明细。
 * 列表顺序由具体业务按稳定编号确定，数量、实付金额或规则版本变化均需重新确认。
 * 评价文本和星级只在评价时出现，不能由确认接口二次提交。
 * @param ruleVersion 规则版本
 * @param items 订单明细列表
 * @param currency 币种
 * @param reason 取消原因
 * @param reviewContent 评价文本
 * @param rating 星级
 * @param refundSourceHash 退款时额外固定成交商品、SKU、支付单和渠道。仅保存摘要，旧卡缺少该字段时仍可读取。
 */
public record ActionSnapshot(String ruleVersion, List<Item> items, String currency,
                             String reason, String reviewContent, Integer rating,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             String refundSourceHash) {
    /** 非退款动作沿用原构造方式和序列化结果，保证已有取消提案的快照仍能通过校验。 */
    public ActionSnapshot(String ruleVersion, List<Item> items, String currency,
                          String reason, String reviewContent, Integer rating) {
        this(ruleVersion, items, currency, reason, reviewContent, rating, null);
    }
    /**
     * 防止调用方在展示之后修改列表。金额、状态和是否允许部分退款由对应业务策略核实。
     */
    public ActionSnapshot {
        items = List.copyOf(items);
        if (items.isEmpty() || ruleVersion == null || ruleVersion.isBlank()
                || currency == null || currency.isBlank() || (rating != null && (rating < 1 || rating > 5))) {
            throw new IllegalArgumentException("确认内容不完整");
        }
    }

    /**
     * 一行表示一次实际受影响的购买明细，amount 为该行合计金额。
     */
    public record Item(String orderId, String orderItemId, String product, String specification,
                       int quantity, BigDecimal amount,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       String receiptLineHash) {
        /** 收货时额外固定商品与 SKU 身份，防止同名同价的明细被替换。其他动作保持原有 JSON 和构造方式。 */
        public Item(String orderId, String orderItemId, String product, String specification,
                    int quantity, BigDecimal amount) {
            this(orderId, orderItemId, product, specification, quantity, amount, null);
        }

        public Item {
            if (orderId == null || orderId.isBlank() || quantity < 1 || amount == null || amount.signum() < 0) {
                throw new IllegalArgumentException("订单明细无效");
            }
        }
    }
}
