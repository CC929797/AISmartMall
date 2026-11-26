package com.easymall.entity.po;

import lombok.Getter;
import lombok.Setter;

import java.util.Date;

/**
 * 购物助手的一条会话记录。会话与消息分别存储，同一用户可以有多个独立会话。
 */
@Getter
@Setter
public class AiConversation {
    /**
     * 会话 UUID。历史查询、消息发送和 WebSocket 推送都使用它标识会话。
     */
    private String conversationId;
    /**
     * 会话所属用户 ID。创建时取自登录态，后端按此字段校验会话访问权限。
     */
    private String ownerId;
    /**
     * 会话列表中显示的标题。可由用户填写，迁移的旧记录使用「历史会话」。
     */
    private String title;
    /**
     * 归档状态。归档后的会话仍可阅读历史，无法受理新消息。
     */
    private boolean archived;
    /**
     * 当前占用该会话的消息 ID。为空时会话没有活动消息。
     * 终态提交时按这个 ID 释放占用，防止迟到的旧结果清掉新消息。
     */
    private Integer activeMessageId;
    /**
     * 会话创建时间。历史迁移时优先使用该用户最早的消息时间。
     */
    private Date createdAt;
    /**
     * 会话最近更新时间，受理、释放和归档时更新，用于会话列表排序。
     */
    private Date updatedAt;
}
