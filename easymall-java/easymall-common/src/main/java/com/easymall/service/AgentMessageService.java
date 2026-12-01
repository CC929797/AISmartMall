package com.easymall.service;

import java.util.List;
import java.util.Date;

import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.vo.PaginationResultVO;


/**
	 * AI 消息的持久化服务，提供消息受理、历史查询和终态更新。
 */
public interface AgentMessageService {

	/**
	 * 根据条件查询列表
	 */
	List<AgentMessage> findListByParam(AgentMessageQuery param);

	/**
	 * 根据条件查询列表
	 */
	Integer findCountByParam(AgentMessageQuery param);

	/**
	 * 分页查询
	 */
	PaginationResultVO<AgentMessage> findListByPage(AgentMessageQuery param);

	/**
	 * 新增
	 */
	Integer add(AgentMessage bean);

	/**
	 * 批量新增
	 */
	Integer addBatch(List<AgentMessage> listBean);

	/**
	 * 批量新增/修改
	 */
	Integer addOrUpdateBatch(List<AgentMessage> listBean);

	/**
	 * 多条件更新
	 */
	Integer updateByParam(AgentMessage bean,AgentMessageQuery param);

	/**
	 * 多条件删除
	 */
	Integer deleteByParam(AgentMessageQuery param);

	/**
	 * 根据MessageId查询对象
	 */
	AgentMessage getAgentMessageByMessageId(Integer messageId);


	/**
	 * 根据MessageId修改
	 */
	Integer updateAgentMessageByMessageId(AgentMessage bean,Integer messageId);


	/**
	 * 根据MessageId删除
	 */
	Integer deleteAgentMessageByMessageId(Integer messageId);

	/**
	 * 保存待执行消息并生成日志关联 ID。
	 *
	 * @param userId 消息所属用户 ID
	 * @param userMessage 用户输入
	 * @return 保存后的回答中消息
	 */
	AgentMessage saveMessage(String userId,String userMessage);

	/**
	 * 在会话受理事务中保存一条回答中的消息，并取得后续占用会话所需的自增 ID。
	 *
	 * @param userId 发起用户 ID
	 * @param userMessage 提问正文
	 * @param conversationId 所属会话 UUID
	 * @param clientRequestId 同一次发送在网络重试时沿用的编号
	 * @param executionDeadlineAt 回收超期占用时使用的截止时间
	 * @return 已保存并填充消息 ID 的记录
	 */
	AgentMessage saveMessage(String userId, String userMessage, String conversationId,
	                         String clientRequestId, Date executionDeadlineAt);

	/**
	 * 仅在指定用户的消息仍处于回答中时写入终态。
	 *
	 * @param userId 消息所属用户 ID
	 * @param messageId 消息 ID
	 * @param status 要写入的终态
	 * @param bizType 答复的业务类型，可为空
	 * @param assistantMessage 完整答复或面向用户的结果提示
	 * @param bizData 与答复关联的业务数据，可为空
	 * @param errorCode 执行或业务指引的结果码，可为空
	 * @return 本次调用是否成功更新了消息
	 */
	boolean finishMessage(String userId, Integer messageId, AgentMessageStatusEnum status,
	                      String bizType, String assistantMessage, String bizData, String errorCode);

	/**
	 * 尝试将本人正在回答的消息设为取消。
	 *
	 * @param userId 消息所属用户 ID
	 * @param messageId 消息 ID
	 * @return 本次调用是否成功写入取消状态
	 */
    boolean cancelMessage(String userId, Integer messageId);

	/**
	 * 根据持久化状态确认指定消息仍处于回答中，并且仍占用它所属的会话。
	 */
	boolean isExecutionActive(AgentMessage message);

	/**
	 * 读取一批截止时间已到且仍占用会话的消息。
	 * 查询结果只是恢复候选，实际终态由会话事务决定。
	 */
	List<AgentMessage> findExpiredExecutions(int limit);
}