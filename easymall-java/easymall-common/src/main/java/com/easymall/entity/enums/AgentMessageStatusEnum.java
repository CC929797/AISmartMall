package com.easymall.entity.enums;


/**
 * AI 消息的持久化状态。编号同时用于数据库和前端展示，已有编号需保持兼容。
 */
public enum AgentMessageStatusEnum {
    CANCEL(0, "取消"),
    /** 消息已受理，只有这个状态可以通过条件更新进入终态。 */
    NORMAL(1, "正常"),
    COMPLETE(2, "完成"),
    FAILED(3, "失败"),
    TIMED_OUT(4, "超时");

    private Integer status;

    private String desc;

    AgentMessageStatusEnum(Integer status, String desc) {
        this.status = status;
        this.desc = desc;
    }

    public Integer getStatus() {
        return status;
    }

    public String getDesc() {
        return desc;
    }
}
