package com.easymall.controller;

import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.service.OrderReceiptService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * AI确认收货
 * 只恢复或选择收货目标。用户身份来自登录态，确认、放弃、状态刷新复用 AgentActionController。
 */
@RestController
@RequestMapping("/agent/actions/receipt-messages")
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "confirm-receipt-enabled"}, havingValue = "true")
public class OrderReceiptController extends ABaseController {
    private final OrderReceiptService orderReceiptService;

    public OrderReceiptController(OrderReceiptService orderReceiptService) {
        this.orderReceiptService = orderReceiptService;
    }

    /**
     * 重新进入会话时只读取原动作，不创建第二张卡。
     * @param messageId 消息ID
     */
    @GetMapping("/{messageId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO selected(@PathVariable("messageId") int messageId) {
        return getSuccessResponseVO(orderReceiptService.selected(getCurrentUser().userId(), messageId));
    }

    /**
     * 选择主单仅生成快照，不能在本接口直接完成收货。
     * @param messageId 消息ID
     * @param orderId 订单ID
     */
    @PostMapping("/{messageId}/select/{orderId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO select(@PathVariable("messageId") int messageId, @PathVariable("orderId") String orderId) {
        return getSuccessResponseVO(orderReceiptService.select(getCurrentUser().userId(), messageId, orderId));
    }
}
