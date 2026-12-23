package com.easymall.action;

/** 与聊天的完成、停止和断线完全独立。只有待确认提案能被用户放弃。 */
public enum AiActionStatus {
    /**
     * PENDING_CONFIRMATION: 待确认
     * EXECUTING: 执行中
     * SUCCEEDED: 成功
     * FAILED: 失败
     * UNKNOWN: 未知
     * CANCELLED: 取消
     * EXPIRED: 过期
     */
    PENDING_CONFIRMATION, EXECUTING, SUCCEEDED, FAILED, UNKNOWN, CANCELLED, EXPIRED;

    /** 状态机白名单。查证只允许收敛到确定结果，禁止重新领取执行权。 */
    public boolean accepts(AiActionStatus next) {
        return switch (this) {
            case PENDING_CONFIRMATION -> next == EXECUTING || next == CANCELLED || next == EXPIRED || next == FAILED;
            case EXECUTING -> next == SUCCEEDED || next == FAILED || next == UNKNOWN;
            case UNKNOWN -> next == SUCCEEDED || next == FAILED;
            default -> false;
        };
    }
}
