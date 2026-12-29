package com.easymall.service.order;

import com.easymall.entity.constants.Constants;
import com.easymall.entity.enums.DateTimePatternEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mcp.ReadModels.OrderSummary;
import com.easymall.service.OrderInfoService;
import com.easymall.utils.DateUtil;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.List;

/** 仅向会话层提供本人近期订单的展示摘要，时间窗口和可见范围由订单服务维护。 */
@Service
public class RecentOrderService {
    private final OrderInfoService orders;

    public RecentOrderService(OrderInfoService orders) {
        this.orders = orders;
    }

    public List<OrderSummary> findOwned(String owner) {
        // 通用列表查询允许省略 userId。缺少服务端身份时必须在查询前拒绝。
        if (owner == null || owner.isBlank()) {
            throw new SecurityException("缺少订单归属");
        }
        String pattern = DateTimePatternEnum.YYYY_MM_DD.getPattern();
        OrderInfoQuery query = new OrderInfoQuery();
        query.setOrderTimeStart(DateUtil.getBeforeDay(Constants.LATEST_ORDER_DAYS, pattern));
        query.setOrderTimeEnd(DateUtil.format(new Date(), pattern));
        query.setUserId(owner);
        query.setOrderBy("o.order_time desc");
        query.setQueryItems(true);
        query.setExecuteOrderStatusList(new Integer[]{OrderStatusEnum.DELETE.getStatus()});
        // 查询返回后再次核验归属，不向上层传递完整订单实体。
        return orders.findListByParam(query).stream()
                .filter(order -> owner.equals(order.getUserId())).map(OrderSummary::from).toList();
    }
}
