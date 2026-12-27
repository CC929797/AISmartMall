package com.easymall.mappers;

import com.easymall.refund.RefundRequest;
import com.easymall.refund.RefundLine;
import com.easymall.action.AiActionRequest;
import com.easymall.refund.RefundStatus;
import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface RefundRequestMapper {
    /** 候选、确认前复核和最终领取共用相同的可退条件。加锁仅用于已锁定所属主单的退款事务。 */
    List<RefundLine> refundableLines(@Param("owner") String owner, @Param("orderId") String orderId,
                                     @Param("itemId") String itemId, @Param("locked") boolean locked);

    /** 同一事务内绑定 AI 动作和真实退款单。普通订单页退款不调用此方法。 */
    int bindAction(@Param("a") AiActionRequest action, @Param("refundId") String refundId);

    RefundRequest find(@Param("refundId") String refundId);
    RefundRequest findByRequest(@Param("userId") String userId, @Param("requestId") String requestId);
    RefundRequest findActive(@Param("orderItemId") String orderItemId);
    List<RefundRequest> findByItems(@Param("userId") String userId, @Param("itemIds") List<String> itemIds);
    int insert(RefundRequest request);
    List<RefundRequest> findDue(@Param("limit") int limit);
    int claim(@Param("refundId") String refundId, @Param("version") long version);
    int resolve(@Param("refundId") String refundId, @Param("version") long version,
                @Param("status") RefundStatus status, @Param("error") String error);
}
