package com.easymall.mappers;

import org.apache.ibatis.annotations.Param;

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


}
