package com.easymall.mappers;

import org.apache.ibatis.annotations.Param;

import java.util.Date;
import java.util.List;

/**
 *  数据库操作接口
 */
public interface AgentMessageMapper<T,P> extends BaseMapper<T,P> {

	/**
	 * 根据MessageId更新
	 */
	 Integer updateByMessageId(@Param("bean") T t,@Param("messageId") Integer messageId);


	/**
	 * 根据MessageId删除
	 */
	 Integer deleteByMessageId(@Param("messageId") Integer messageId);


	/**
	 * 根据MessageId获取对象
	 */
	 T selectByMessageId(@Param("messageId") Integer messageId);

	 /**
	  * 按消息 ID、所属用户和预期状态原子写入终态及答复。
	  *
	  * @param message 要保存的终态及消息内容
	  * @param activeStatus 数据库中预期的回答中状态
	  * @return 更新的行数，只有返回 1 才表示本次成功写入终态
	  */
	 int finishActive(@Param("bean") T message, @Param("activeStatus") int activeStatus);

	 /**
	  * 同时核对用户、会话、消息状态以及会话当前的活动消息 ID。
	  * 供执行器在启动下一阶段前快速确认任务仍有效。
	  */
	 boolean isExecutionActive(@Param("bean") T message, @Param("activeStatus") int activeStatus);

	 /**
	  * 按截止时间顺序读取一批仍占用会话的超期消息，由上层会话事务再次检查并写终态。
	  *
	  * @param activeStatus 预期的回答中状态
	  * @param now 恢复扫描的时间上界，使用和写入截止时间一致的 JDBC 转换
	  * @param limit 每批读取上限
	  * @return 本轮扫描找到的待恢复消息
	  */
	 List<T> selectExpiredExecutions(@Param("activeStatus") int activeStatus, @Param("now") Date now,
	                                 @Param("limit") int limit);

}
