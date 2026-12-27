package com.easymall.refund;

import com.easymall.action.ActionSnapshot;
import java.math.BigDecimal;
import java.util.List;

/**
 * 退款明细
 * 已支付订单的一条可退明细。数量和实付金额取自购买时的订单行，与当前商品售价无关。
 * 一次动作只能包含一条完整明细，不能拆件、改价，也不能扩展到整个支付组。
 */
public record RefundLine(String orderId, String orderItemId, String product, String specification,
                         int quantity, BigDecimal amount, String sourceHash) {

    /** 从数据库投影生成不可变确认内容，提案、确认和申请事务使用同一种构造方式。 */
    public ActionSnapshot snapshot() {
        var item = new ActionSnapshot.Item(orderId, orderItemId, product, specification, quantity, amount);
        return new ActionSnapshot("refund-line-v1", List.of(item), "CNY", null, null, null, sourceHash);
    }
}
