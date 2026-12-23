package com.easymall.service;

import com.easymall.entity.constants.Constants;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductPropertyValue;
import com.easymall.entity.po.ProductSku;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.entity.query.ProductPropertyValueQuery;
import com.easymall.entity.query.ProductSkuQuery;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.mappers.ProductPropertyValueMapper;
import com.easymall.mappers.ProductSkuMapper;
import com.easymall.mcp.McpReadCall;
import com.easymall.mcp.ReadModels.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Web 和 MCP 共用的只读业务边界。认证只能说明当前请求代表谁，资源是否属于他仍由数据库决定。
 * 不调用带有浏览记录、销量更新等副作用的控制器，也不依赖向量索引中的历史价格和库存。
 */
@Service
@Transactional(readOnly = true)
public class McpReadService {
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orders;
    private final ProductSkuMapper<ProductSku, ProductSkuQuery> skus;
    private final ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> properties;

    public McpReadService(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders,
                          ProductSkuMapper<ProductSku, ProductSkuQuery> skus,
                          ProductPropertyValueMapper<ProductPropertyValue, ProductPropertyValueQuery> properties) {
        this.orders = orders;
        this.skus = skus;
        this.properties = properties;
    }

    /**
     * 订单查询
     * 单笔订单仅接受主订单号，空编号不能退化为列表查询。SQL 强制同时匹配用户、订单和可见日期。
     * 返回前再次精确比较，避免数据库大小写不敏感等行为扩大可见范围。
     * 他人的订单、已删除、超出时间范围和不存在的订单统一返回 empty，不能据此探测订单归属。
     */
    public Optional<OrderSummary> findOwnedOrder(String owner, String orderId) {
        if (owner == null || owner.isBlank()) throw new SecurityException("缺少订单归属");
        McpReadCall.requireResourceId(orderId);
        LocalDate today = LocalDate.now();
        return Optional.ofNullable(orders.selectOwnedSummary(owner, orderId,
                        today.minusDays(Constants.LATEST_ORDER_DAYS), today.plusDays(1), OrderStatusEnum.DELETE.getStatus()))
                .filter(order -> owner.equals(order.getUserId()) && orderId.equals(order.getOrderId()))
                .filter(order -> !OrderStatusEnum.DELETE.getStatus().equals(order.getOrderStatus()))
                .map(OrderSummary::from);
    }

    /**
     * 商品详情
     * 只查询本商品属性表一次，再按每个 SKU 的属性值 ID 顺序还原规格，不能串用其他商品的属性。
     */
    public Optional<ProductDetail> detail(String productId) {
        var rows = listed(productId);
        if (rows.isEmpty()) return Optional.empty();
        var query = new ProductPropertyValueQuery();
        query.setProductId(productId);
        var labels = new HashMap<String, Specification>();
        for (var value : properties.selectList(query)) {
            if (productId.equals(value.getProductId())) {
                labels.put(value.getPropertyValueId(), new Specification(value.getPropertyName(), value.getPropertyValue()));
            }
        }
        var variants = rows.stream().map(row -> new Variant(row.skuId(), specifications(row, labels),
                row.price(), available(row))).toList();
        var first = rows.getFirst();
        return Optional.of(new ProductDetail(productId, first.productName(), first.cover(), variants));
    }

    /**
     * 商品库存
     * 库存查询按 SKU 区分，只展示是否有货，省去规格文字查询。实际下单仍须重新校验库存。
     */
    public Optional<ProductStock> stock(String productId) {
        var rows = listed(productId);
        if (rows.isEmpty()) return Optional.empty();
        return Optional.of(new ProductStock(productId, rows.stream()
                .map(row -> new StockState(row.skuId(), available(row))).toList()));
    }

    /**
     * 列出商品
     * @param productId 商品编号
     * @return 商品列表
     */
    private List<ProductSkuMapper.ListingRow> listed(String productId) {
        McpReadCall.requireResourceId(productId);
        return skus.selectListedVariants(productId, ProductStatusEnum.ON_SALE.getStatus()).stream()
                .filter(row -> productId.equals(row.productId())).toList();
    }

    /**
     * 检查库存
     * @param row SKU列表行
     * @return 是否有货
     */
    private static boolean available(ProductSkuMapper.ListingRow row) {
        return row.stock() != null && row.stock() > 0;
    }

    /**
     * 还原规格
     * @param row SKU列表行
     * @param labels 属性标签
     * @return 规格列表
     */
    private static List<Specification> specifications(ProductSkuMapper.ListingRow row, Map<String, Specification> labels) {
        if (row.propertyValueIds() == null) {
            return List.of();
        }
        return Arrays.stream(row.propertyValueIds().split("-")).map(labels::get).filter(Objects::nonNull).toList();
    }
}
