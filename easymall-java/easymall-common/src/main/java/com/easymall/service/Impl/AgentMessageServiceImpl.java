package com.easymall.service.Impl;

import com.easymall.validation.AiCommentInputs;

import java.util.Date;
import java.util.List;
import java.util.UUID;

import com.easymall.entity.enums.AgentMessageStatusEnum;
import jakarta.annotation.Resource;

import org.springframework.stereotype.Service;

import com.easymall.entity.enums.PageSize;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.vo.PaginationResultVO;
import com.easymall.entity.query.SimplePage;
import com.easymall.mappers.AgentMessageMapper;
import com.easymall.service.AgentMessageService;
import com.easymall.utils.StringTools;


/**
 * AI 消息的数据库读写实现，负责按预期状态写入终态。
 */
@Service("agentMessageService")
public class AgentMessageServiceImpl implements AgentMessageService {

	@Resource
	private AgentMessageMapper<AgentMessage, AgentMessageQuery> agentMessageMapper;

	/**
	 * 根据条件查询列表
	 */
	@Override
	public List<AgentMessage> findListByParam(AgentMessageQuery param) {
		return this.agentMessageMapper.selectList(param);
	}

	/**
	 * 根据条件查询列表
	 */
	@Override
	public Integer findCountByParam(AgentMessageQuery param) {
		return this.agentMessageMapper.selectCount(param);
	}

	/**
	 * 分页查询方法
	 */
	@Override
	public PaginationResultVO<AgentMessage> findListByPage(AgentMessageQuery param) {
		int count = this.findCountByParam(param);
		int pageSize = param.getPageSize() == null ? PageSize.SIZE15.getSize() : param.getPageSize();

		SimplePage page = new SimplePage(param.getPageNo(), count, pageSize);
		param.setSimplePage(page);
		List<AgentMessage> list = this.findListByParam(param);
		PaginationResultVO<AgentMessage> result = new PaginationResultVO(count, page.getPageSize(), page.getPageNo(), page.getPageTotal(), list);
		return result;
	}

	/**
	 * 新增
	 */
	@Override
	public Integer add(AgentMessage bean) {
		return this.agentMessageMapper.insert(bean);
	}

	/**
	 * 批量新增
	 */
	@Override
	public Integer addBatch(List<AgentMessage> listBean) {
		if (listBean == null || listBean.isEmpty()) {
			return 0;
		}
		return this.agentMessageMapper.insertBatch(listBean);
	}

	/**
	 * 批量新增或者修改
	 */
	@Override
	public Integer addOrUpdateBatch(List<AgentMessage> listBean) {
		if (listBean == null || listBean.isEmpty()) {
			return 0;
		}
		return this.agentMessageMapper.insertOrUpdateBatch(listBean);
	}

	/**
	 * 多条件更新
	 */
	@Override
	public Integer updateByParam(AgentMessage bean, AgentMessageQuery param) {
		StringTools.checkParam(param);
		return this.agentMessageMapper.updateByParam(bean, param);
	}

	/**
	 * 多条件删除
	 */
	@Override
	public Integer deleteByParam(AgentMessageQuery param) {
		StringTools.checkParam(param);
		return this.agentMessageMapper.deleteByParam(param);
	}

	/**
	 * 根据MessageId获取对象
	 */
	@Override
	public AgentMessage getAgentMessageByMessageId(Integer messageId) {
		return this.agentMessageMapper.selectByMessageId(messageId);
	}

	/**
	 * 根据MessageId修改
	 */
	@Override
	public Integer updateAgentMessageByMessageId(AgentMessage bean, Integer messageId) {
		return this.agentMessageMapper.updateByMessageId(bean, messageId);
	}

	/**
	 * 根据MessageId删除
	 */
	@Override
	public Integer deleteAgentMessageByMessageId(Integer messageId) {
		return this.agentMessageMapper.deleteByMessageId(messageId);
	}

	/**
	 * 保存消息
	 * @param userId 用户ID
	 * @param userMessage 用户消息
	 */
	@Override
	public AgentMessage saveMessage(String userId, String userMessage) {
		return saveMessage(userId, userMessage, null, null, null);
	}

	/** 落库提问、会话标识和执行期限，供事务中的会话占用与后续恢复使用。 */
	@Override
	public AgentMessage saveMessage(String userId, String userMessage, String conversationId,
	                                String clientRequestId, Date executionDeadlineAt) {
		// 服务可能由非 HTTP 入口调用，必须在插入消息前检查身份和文本规模。
		AiCommentInputs.requireMessage(userId, userMessage);
		AgentMessage agentMessage = new AgentMessage();
		agentMessage.setUserMessage(userMessage);
		agentMessage.setUserId(userId);
		agentMessage.setConversationId(conversationId);
		agentMessage.setClientRequestId(clientRequestId);
		agentMessage.setExecutionDeadlineAt(executionDeadlineAt);
		agentMessage.setSendTime(new Date());
		agentMessage.setStatus(AgentMessageStatusEnum.NORMAL.getStatus());
		// 在开始异步执行前保存日志关联 ID，方便串联后续异常和推送。
		agentMessage.setTraceId(UUID.randomUUID().toString());
		this.agentMessageMapper.insert(agentMessage);

		return agentMessage;
	}

	/**
	 * 由数据库一次条件更新裁定完成、失败、超时和取消的先后。
	 * @param userId 用户ID
	 * @param messageId 消息ID
	 * @param status 终态
	 * @param bizType 业务类型
	 * @param assistantMessage AI回复
	 * @param bizData 业务数据
	 * @param errorCode 错误码
	 * @return 是否成功
	 */
	@Override
	public boolean finishMessage(String userId, Integer messageId, AgentMessageStatusEnum status,
	                             String bizType, String assistantMessage, String bizData, String errorCode) {
		AiCommentInputs.requireMessageId(userId, messageId);
		if (status == null || status == AgentMessageStatusEnum.NORMAL) {
			throw new IllegalArgumentException("A terminal message status is required");
		}
		AgentMessage agentMessage = new AgentMessage();
		agentMessage.setUserId(userId);
		agentMessage.setMessageId(messageId);
		agentMessage.setAssistantMessage(assistantMessage);
		agentMessage.setBizData(bizData);
		agentMessage.setBizType(bizType);
		agentMessage.setErrorCode(errorCode);
		agentMessage.setStatus(status.getStatus());
		// 重复回调或迟到结果影响零行，之前写入的终态继续有效
		// 如果此时消息状态为0代表用户取消，则不更新，后续前端返回用户取消
		return agentMessageMapper.finishActive(agentMessage, AgentMessageStatusEnum.NORMAL.getStatus()) == 1;
	}

	/**
	 * 取消复用统一的终态更新规则。
	 * */
	@Override
	public boolean cancelMessage(String userId, Integer messageId) {
		// 取消消息，更改数据库中此消息的状态
		return finishMessage(userId, messageId, AgentMessageStatusEnum.CANCEL, null, "用户取消", null, null);
	}

	/**
	 * 常规 AI 阶段的有效性检查使用 NORMAL，也就是仍处于回答中的数据库状态。
	 */
	@Override
	public boolean isExecutionActive(AgentMessage message) {
		return agentMessageMapper.isExecutionActive(message, AgentMessageStatusEnum.NORMAL.getStatus());
	}

	/**
	 * 查询超期但仍活动的消息，批次和状态约束由 Mapper 传给 SQL。
	 */
	@Override
	public List<AgentMessage> findExpiredExecutions(int limit) {
		// 截止时间和扫描上界使用相同的 JDBC 时间转换，避免 JVM 与 MySQL 会话时区不同时漏扫。
		return agentMessageMapper.selectExpiredExecutions(AgentMessageStatusEnum.NORMAL.getStatus(), new Date(), limit);
	}
}
