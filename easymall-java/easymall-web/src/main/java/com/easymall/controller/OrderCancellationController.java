package com.easymall.controller;

import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.service.OrderCancellationService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * 候选卡只能生成待确认提案。真正执行仍必须单独调用 AgentActionController.confirm。
 */
@RestController
@RequestMapping("/agent/actions/messages")
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "cancel-order-enabled"}, havingValue = "true")
public class OrderCancellationController extends ABaseController {
    private final OrderCancellationService orderCancellationService;

    public OrderCancellationController(OrderCancellationService orderCancellationService) {
        this.orderCancellationService = orderCancellationService;
    }

    /**
     * 查询用户之前是否已经选择过订单，以及对应的操作状态
     * @param messageId 消息Id
     */
    @GetMapping("/{messageId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO selected(@PathVariable("messageId") int messageId) {
        return getSuccessResponseVO(orderCancellationService.selected(getCurrentUser().userId(), messageId));
    }

    /**
     * 用户主动选择某一笔订单，并生成待确认的操作提案
     * @param messageId 消息Id
     * @param orderId 订单Id
     */
    @PostMapping("/{messageId}/select/{orderId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO select(@PathVariable("messageId") int messageId, @PathVariable("orderId") String orderId) {
        return getSuccessResponseVO(orderCancellationService.select(getCurrentUser().userId(), messageId, orderId));
    }
}
