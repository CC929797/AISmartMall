package com.easymall.entity.po;

import java.util.Date;
import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.utils.DateUtil;
import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.format.annotation.DateTimeFormat;

import java.io.Serializable;


/**
 * rag问题
 */
public class RagQuestion implements Serializable {


	/**
	 * 自增ID
	 */
	private Integer questionId;

	/**
	 * 问题
	 */
	private String question;

	/**
	 * 相似问题
	 */
	private String similarQuestion;

	/**
	 * 答案
	 */
	private String answer;

	/**
	 * 创建时间
	 */
	@JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
	@DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
	private Date createTime;

	/**
	 * 标题
	 * 标题和适用条件随每个向量片段保存。生效区间采用左闭右开，空边界表示该方向不设限。
	 */
	private String title;

	/**
	 * 适用条件
	 */
	private String applicableConditions;

	/**
	 * 是否启用 1表示启用，0表示不启用
	 */
	private Integer enabled;

	/**
	 * 开始生效时间
	 */
	@JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
	@DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
	private Date effectiveFrom;

	/**
	 * 结束生效时间
	 */
	@JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
	@DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
	private Date effectiveTo;

	/**
	 * 更新时间
	 */
	@JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss", timezone = "GMT+8")
	@DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss")
	private Date updateTime;

	public String getTitle() {
		return title;
	}

	public void setTitle(String value) {
		this.title = value;
	}

	public String getApplicableConditions() {
		return applicableConditions;
	}

	public void setApplicableConditions(String value) {
		this.applicableConditions = value;
	}

	public Integer getEnabled() {
		return enabled;
	}

	public void setEnabled(Integer value) {
		this.enabled = value;
	}

	public Date getEffectiveTo() {
		return effectiveTo;
	}

	public void setEffectiveTo(Date value) {
		this.effectiveTo = value;
	}

	public Date getUpdateTime() {
		return updateTime;
	}

	public void setUpdateTime(Date value) {
		this.updateTime = value;
	}

	public Date getEffectiveFrom() {
		return effectiveFrom;
	}

	public void setEffectiveFrom(Date value) {
		this.effectiveFrom = value;
	}

	public void setQuestionId(Integer questionId){
		this.questionId = questionId;
	}

	public Integer getQuestionId(){
		return this.questionId;
	}

	public void setQuestion(String question){
		this.question = question;
	}

	public String getQuestion(){
		return this.question;
	}

	public void setSimilarQuestion(String similarQuestion){
		this.similarQuestion = similarQuestion;
	}

	public String getSimilarQuestion(){
		return this.similarQuestion;
	}

	public void setAnswer(String answer){
		this.answer = answer;
	}

	public String getAnswer(){
		return this.answer;
	}

	public void setCreateTime(Date createTime){
		this.createTime = createTime;
	}

	public Date getCreateTime(){
		return this.createTime;
	}

	@Override
	public String toString (){
		return "自增ID:"+(questionId == null ? "空" : questionId)+"，问题:"+(question == null ? "空" : question)+"，相似问题:"+(similarQuestion == null ? "空" : similarQuestion)+"，答案:"+(answer == null ? "空" : answer)+"，创建时间:"+(createTime == null ? "空" : DateUtil.format(createTime, DateTimePatternEnum.YYYY_MM_DD_HH_MM_SS.getPattern()));
	}
}
