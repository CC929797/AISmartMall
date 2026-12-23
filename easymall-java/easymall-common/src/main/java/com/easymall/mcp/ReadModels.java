package com.easymall.mcp;

import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.OrderItem;
import com.easymall.utils.DateUtil;

import java.math.BigDecimal;
import java.util.List;

/**
 * Web 与 MCP 共用的只读返回协议。按字段白名单组装，防止数据库对象新增字段时被自动发送到远端或写进聊天历史。
 * 商品查询只给出每个规格的可售状态。订单字段与购物端 OrderItem.vue 的 agent 展示模式保持一致。
 */
public final class ReadModels {
    private ReadModels() {}

    /**
     * 商品SKU属性
     * 保留商城原始属性名称和实际属性值，例如“颜色分类”和一整段色号描述。
     */
    public record Specification(String name, String value) {}

    /**
     * 商品规格
     * 规格、价格和库存状态来自同一条 SKU。库存未知或非正时不能承诺有货。
     */
    public record Variant(String skuId, List<Specification> specifications, BigDecimal price, boolean inStock) {}

    /**
     * 商品详细
     * 商品详情。多个规格，每个规格的库存状态未知或非正时不能承诺有货。
     */
    public record ProductDetail(String productId, String productName, String cover, List<Variant> variants) {}


    /**
     * SKU库存状态
     * 库存接口仅返回 SKU 标识和是否有货，不向客户端公开仓库余量。
     * @param skuId SKU编号
     * @param inStock 是否有货
     */
    public record StockState(String skuId, boolean inStock) {}

    /**
     * 商品库存
     * 商品库存。多个规格，每个规格的库存状态未知或非正时不能承诺有货。
     * @param productId 商品编号
     * @param variants 规格库存状态列表
     */
    public record ProductStock(String productId, List<StockState> variants) {}

    /**
     * 订单摘要
     * 聊天卡片不需要支付流水、用户 ID、收货地址、备注或退款流水。
     */
    public record OrderSummary(String orderId, BigDecimal amount, String orderTime, Integer orderStatus,
                               String orderStatusName, List<Line> orderItemList) {
        public static OrderSummary from(OrderInfo order) {
            // LEFT JOIN 在没有明细时仍可能映射出只有主订单号的空行，不能让前端显示一件虚构商品。
            var lines = order.getOrderItemList() == null ? List.<Line>of()
                    : order.getOrderItemList().stream().filter(item -> item.getOrderItemId() != null)
                    .map(Line::from).toList();
            String time = order.getOrderTime() == null ? null : DateUtil.format(order.getOrderTime(),
                    DateTimePatternEnum.YYYY_MM_DD_HH_MM_SS.getPattern());
            return new OrderSummary(order.getOrderId(), order.getAmount(), time, order.getOrderStatus(),
                    order.getOrderStatusName(), lines);
        }
    }

    /**
     * 订单明细
     * 订单使用下单时保存的商品快照。商品后来改价或下架，也不能改变历史实付金额。
     */
    public record Line(String orderItemId, String cover, String productId, String productName, String propertyInfo,
                       BigDecimal itemAmount, Integer buyCount, Integer orderItemStatus, String refundStatus) {
        private static Line from(OrderItem item) {
            return new Line(item.getOrderItemId(), item.getCover(), item.getProductId(), item.getProductName(),
                    item.getPropertyInfo(), item.getItemAmount(), item.getBuyCount(), item.getOrderItemStatus(),
                    item.getRefundStatus() == null ? null : item.getRefundStatus().name());
        }
    }
}
