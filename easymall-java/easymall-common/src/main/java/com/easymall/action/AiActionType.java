package com.easymall.action;

/** 只定义稳定的业务名称。枚举中存在某项不代表已授权，必须另有对应的后端执行器。 */
public enum AiActionType {
    CANCEL_ORDER, REFUND, CONFIRM_RECEIPT, PRODUCT_REVIEW
}
