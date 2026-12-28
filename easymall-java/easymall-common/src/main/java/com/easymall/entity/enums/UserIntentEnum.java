package com.easymall.entity.enums;

import java.util.Arrays;
import java.util.Optional;

public enum UserIntentEnum {
    PRODUCT_SEARCH("product_search", "搜索商品"),
    /** 聊天消息中的实时 SKU 比较卡，正文为结构化数据。 */
    PRODUCT_COMPARISON("product_comparison", "商品比较"),
    QUERY_ORDER("query_order", "订单查询"),
    /** 待付款取消的候选或动作引用。聊天完成只代表已展示卡片，不代表订单取消成功。 */
    CANCEL_PROPOSAL("cancel_proposal", "取消订单确认"),
    /** 退款候选或单条明细的待确认动作。聊天完成不会触发资金操作。 */
    REFUND_PROPOSAL("refund_proposal", "明细退款确认"),
    /** 只代表已展示收货候选或确认卡，订单完成状态由动作接口回查。 */
    RECEIPT_PROPOSAL("receipt_proposal", "确认收货"),
    // 候选卡仅允许进入编辑页面，不代表用户已经授权发表。
    REVIEW_PROPOSAL("review_proposal", "商品评价"),
    // 已核验的政策正文及来源快照，沿用业务卡片协议，不进入历史知识依据。
    FAQ("faq", "政策问答"),
    CHAT("chat", "普通聊天");

    UserIntentEnum(String key, String desc) {
        this.key = key;
        this.desc = desc;
    }

    private String key;
    private String desc;

    public static UserIntentEnum getByCode(String code) {
        Optional<UserIntentEnum> typeEnum = Arrays.stream(UserIntentEnum.values()).filter(value -> value.toString().equals(code)).findFirst();
        return typeEnum == null || typeEnum.isEmpty() ? null : typeEnum.get();
    }

    public String getKey() {
        return key;
    }

    public String getDesc() {
        return desc;
    }
}
