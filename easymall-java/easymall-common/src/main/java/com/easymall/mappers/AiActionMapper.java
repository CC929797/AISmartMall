package com.easymall.mappers;

import com.easymall.action.AiActionRequest;
import com.easymall.action.AiActionStatus;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 动作与审计共享 Mapper，事务由 AiActionService 统一管理。用户路径始终带归属条件。 */
public interface AiActionMapper {
    // 动作确认可能晚于聊天结束。用消息号和所属用户找回原链路，只读取关联所需的 trace_id。
    @org.apache.ibatis.annotations.Select("SELECT trace_id FROM agent_message WHERE message_id=#{message} AND user_id=#{owner}")
    String traceId(@Param("owner") String owner, @Param("message") int messageId);

    /**
     * 从本人会话消息创建，重复调用通过消息唯一键复用原提案。
     */
    int create(@Param("a") AiActionRequest action, @Param("ttl") long seconds);
    AiActionRequest byMessage(@Param("owner") String owner, @Param("message") int messageId);

    /**
     * 锁定动作，防止并发修改。
     */
    AiActionRequest lock(@Param("owner") String owner, @Param("id") String id);

    /** 仅在确认收货业务事务内写入本动作的主单号。与订单状态及销量一起提交或回滚。 */
    int bindReceipt(@Param("a") AiActionRequest action);

    /** 与首评同事务绑定明细号。只有此动作写入的评价才能作为成功凭据。 */
    int bindReview(@Param("a") AiActionRequest action);

    /** 只在旧版本已撤销的事务内追加新版本，版次由数据库计算，不接受客户端传值。 */
    int reviseReview(@Param("a") AiActionRequest action, @Param("previous") String previous, @Param("ttl") long ttl);

    /** 恢复最新版本，包括已放弃和已过期的版本，避免重新打开会话时复活旧卡。 */
    AiActionRequest latestReview(@Param("owner") String owner, @Param("message") int message);

    /** MCP 每次回源检查确认审计。只读查询不跨支付渠道调用持有行锁，写入前仍由各业务事务抢占。 */
    AiActionRequest confirmedAction(@Param("type") com.easymall.action.AiActionType type, @Param("owner") String owner, @Param("id") String id,
                                          @Param("tool") String tool);

    /**
     * 单独执行时间判断，避免把等待行锁前的 SQL 语句时间当作确认时间。
     */
    boolean expired(@Param("id") String id);

    /**
     * 只更新工作流字段，不提供修改目标、快照、归属或幂等号的 SQL。
     */
    int change(@Param("a") AiActionRequest previous, @Param("next") AiActionStatus next,
               @Param("result") String result, @Param("businessId") String businessId);

    /**
     * 从已更新的数据库行生成审计，业务数据与审计保持一致。
     */
    int audit(@Param("id") String id, @Param("before") AiActionStatus before,
              @Param("actor") String actor, @Param("tool") String tool);

    /**
     * 以下方法仅用于后台任务，每批限量处理，多个节点通过条件更新分配查证机会。
     */
    List<AiActionRequest> due();
    int reserveCheck(@Param("a") AiActionRequest action);
}
