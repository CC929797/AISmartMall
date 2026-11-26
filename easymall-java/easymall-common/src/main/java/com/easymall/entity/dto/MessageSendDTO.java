package com.easymall.entity.dto;

import com.alibaba.fastjson2.annotation.JSONField;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;

/**
 * 通过 WebSocket 推送的 AI 消息分片或终态。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class MessageSendDTO<T> implements Serializable {
    private static final long serialVersionUID = -1045752033171142417L;

    @JSONField(serializeUsing = ToStringSerializer.class)
    private Integer messageId;

    private String userMessage;

    private String assistantMessage;

    private String bizType;

    /** 推送事件类型，用于区分流式分片、结束事件和错误事件。 */
    private Integer outPutType = 0;
    /** 数据库中的消息业务状态，前端据此更新消息展示。 */
    private Integer status;
    /** 对应执行故障或业务指引的结果码，可为空。 */
    private String errorCode;
    /** 用于关联本条消息和后端执行日志，可为空。 */
    private String traceId;

    /** AI 分片或终态所属的会话 ID，便于前端在多个会话间准确路由消息。 */
    @Getter
    @Setter
    private String conversationId;

    private String userId;

    public String getUserMessage() {
        return userMessage;
    }

    public void setUserMessage(String userMessage) {
        this.userMessage = userMessage;
    }

    public String getAssistantMessage() {
        return assistantMessage;
    }

    public void setAssistantMessage(String assistantMessage) {
        this.assistantMessage = assistantMessage;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public Integer getMessageId() {
        return messageId;
    }

    public void setMessageId(Integer messageId) {
        this.messageId = messageId;
    }

    public Integer getOutPutType() {
        return outPutType;
    }

    public void setOutPutType(Integer outPutType) {
        this.outPutType = outPutType;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public String getTraceId() {
        return traceId;
    }

    public void setTraceId(String traceId) {
        this.traceId = traceId;
    }

    public String getBizType() {
        return bizType;
    }

    public void setBizType(String bizType) {
        this.bizType = bizType;
    }
}
