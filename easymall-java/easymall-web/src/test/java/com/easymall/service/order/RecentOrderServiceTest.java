package com.easymall.service.order;

import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mcp.ReadModels.OrderSummary;
import com.easymall.service.OrderInfoService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecentOrderServiceTest {
    private final OrderInfoService orders = mock(OrderInfoService.class);
    private final RecentOrderService service = new RecentOrderService(orders);

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void missingOwnerCannotTriggerUnscopedQuery(String owner) {
        assertThatThrownBy(() -> service.findOwned(owner)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(orders);
    }

    @Test
    void limitsQueryAndFiltersUnexpectedOwnersBeforeBuildingCards() {
        OrderInfo mine = new OrderInfo();
        mine.setUserId("me");
        mine.setOrderId("my-order");
        mine.setOrderStatus(1);
        OrderInfo other = new OrderInfo();
        other.setUserId("other");
        when(orders.findListByParam(any())).thenReturn(List.of(other, mine));

        assertThat(service.findOwned("me")).extracting(OrderSummary::orderId).containsExactly("my-order");
        var capture = ArgumentCaptor.forClass(OrderInfoQuery.class);
        verify(orders).findListByParam(capture.capture());
        var query = capture.getValue();
        assertThat(query.getUserId()).isEqualTo("me");
        assertThat(query.getOrderTimeStart()).isNotBlank();
        assertThat(query.getOrderTimeEnd()).isNotBlank();
        assertThat(query.getQueryItems()).isTrue();
        assertThat(query.getExecuteOrderStatusList()).containsExactly(OrderStatusEnum.DELETE.getStatus());
    }
}
