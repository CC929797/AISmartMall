package com.easymall.entity.po;

import java.util.Date;
import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.utils.DateUtil;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;

import java.io.Serializable;


/** 数据库中的一轮 AI 问答，包含用户输入、完整答复及执行状态。 */
public class AgentMessage implements Serializable {


	/**
	 * 消息ID
	 */
	private Integer messageId;

	/**
	 * AI消息
	 */
	private String assistantMessage;

	/**
	 * 用户消息
	 */
	private String userMessage;

	/**
	 * 发送时间
	 */
	@JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
	@DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
	private Date sendTime;

	/**
	 * 用户ID
	 */
	private String userId;

	/**
	 * 0:用户取消 1:回答中 2:完成 3:失败 4:超时
	 */
	private Integer status;

	/**
	 * 业务类型
	 */
	private String bizType;

	/**
	 * 业务数据
	 */
	private String bizData;

	/** 执行故障或业务指引的结果码，普通成功消息可为空。 */
	private String errorCode;

	/** 受理消息时生成的日志关联 ID，历史记录可能为空。 */
	private String traceId;

	/** 该轮问答所属的会话 UUID，用于分隔同一用户的多个话题。 */
	@Getter
	@Setter
	private String conversationId;

	/** 本次发送的幂等 ID，在同一用户、同一会话内唯一。迁移前的消息可能没有此 ID。 */
	@Getter
	@Setter
	private String clientRequestId;

	/** 消息写入成功、失败、取消或超时终态的时间。旧消息可能没有可靠的时间记录。 */
	@Getter
	@Setter
	private Date completedAt;

	/** 持久化的执行截止时间，供服务重启后回收超期占用，仅供后端处理使用。 */
	@Getter
	@Setter
	@JsonIgnore
	private Date executionDeadlineAt;


	public void setMessageId(Integer messageId){
		this.messageId = messageId;
	}

	public Integer getMessageId(){
		return this.messageId;
	}

	public void setAssistantMessage(String assistantMessage){
		this.assistantMessage = assistantMessage;
	}

	public String getAssistantMessage(){
		return this.assistantMessage;
	}

	public void setUserMessage(String userMessage){
		this.userMessage = userMessage;
	}

	public String getUserMessage(){
		return this.userMessage;
	}

	public void setSendTime(Date sendTime){
		this.sendTime = sendTime;
	}

	public Date getSendTime(){
		return this.sendTime;
	}

	public void setUserId(String userId){
		this.userId = userId;
	}

	public String getUserId(){
		return this.userId;
	}

	public void setStatus(Integer status){
		this.status = status;
	}

	public Integer getStatus(){
		return this.status;
	}

	public void setBizType(String bizType){
		this.bizType = bizType;
	}

	public String getBizType(){
		return this.bizType;
	}

	public void setBizData(String bizData){
		this.bizData = bizData;
	}

	public String getBizData(){
		return this.bizData;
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

	@Override
	public String toString (){
		return "消息ID:"+(messageId == null ? "空" : messageId)+"，AI消息:"+(assistantMessage == null ? "空" : assistantMessage)+"，用户消息:"+(userMessage == null ? "空" : userMessage)+"，发送时间:"+(sendTime == null ? "空" : DateUtil.format(sendTime, DateTimePatternEnum.YYYY_MM_DD_HH_MM_SS.getPattern()))+"，用户ID:"+(userId == null ? "空" : userId)+"，0:用户取消 1:回答中 2:完成:"+(status == null ? "空" : status)+"，业务类型:"+(bizType == null ? "空" : bizType)+"，bizData:"+(bizData == null ? "空" : bizData);
	}
}
