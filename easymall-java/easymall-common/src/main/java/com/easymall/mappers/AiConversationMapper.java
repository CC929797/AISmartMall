package com.easymall.mappers;

import com.easymall.entity.po.AiConversation;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 对应 ai_conversation 表，会话状态写入由服务层在持有行锁的事务内调用。 */
public interface AiConversationMapper {
    /** 插入用户主动创建的会话，时间与默认状态由数据库生成。 */
    void insert(AiConversation conversation);

    /** 在旧版调用首次发送时创建历史会话，已有历史会话时保留原会话。 */
    void ensureLegacy(@Param("owner") String owner, @Param("id") String id);

    /** 查找同一用户唯一的历史会话，用于兼容未传会话 ID 的旧请求。 */
    String legacyId(@Param("owner") String owner);

    /** 列出该用户的会话，按更新时间倒序返回。 */
    List<AiConversation> listOwned(@Param("owner") String owner);

    /** 同时限定用户和会话 ID，并锁定匹配的会话行。 */
    AiConversation lockOwned(@Param("owner") String owner, @Param("id") String id);

    /** 只为该用户当前正在执行的那一轮读取导购状态，普通会话列表不需要加载这份 JSON。 */
    String readShoppingState(@Param("owner") String owner, @Param("id") String id,
                             @Param("messageId") Integer messageId);

    /** 终态事务持有会话行锁时写入。再次限定归属与活动消息，避免跨会话或迟到回调覆盖状态。 */
    void saveShoppingState(@Param("owner") String owner, @Param("id") String id,
                           @Param("messageId") Integer messageId, @Param("state") String state);

    /** 在受理事务中记录刚插入的消息 ID，由调用方先确认会话可以接收新请求。 */
    void occupy(@Param("id") String id, @Param("messageId") Integer messageId);

    /** 只有活动位置仍指向给定消息时，才清空这个位置。 */
    void release(@Param("id") String id, @Param("messageId") Integer messageId);

    /** 设为归档并更新时间，重复归档时保留第一次归档的状态。 */
    void archive(@Param("id") String id);
}
