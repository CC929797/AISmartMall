package com.easymall.controller;

import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.service.OrderRefundService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * AI退款
 * 明细选择与关单选择分开校验。确认、放弃和刷新统一使用 AgentActionController 的本人动作接口。
 */
@RestController
@RequestMapping("/agent/actions/refund-messages")
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "refund-enabled"}, havingValue = "true")
public class OrderRefundController extends ABaseController {
    private final OrderRefundService orderRefundService;

    public OrderRefundController(OrderRefundService orderRefundService) {
        this.orderRefundService = orderRefundService;
    }

    /**
     * 历史卡片只按消息号恢复已有动作，不会重新创建退款。
     * @param messageId 消息Id
     * @return 退款动作
     */
    @GetMapping("/{messageId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO selected(@PathVariable("messageId") int messageId) {
        return getSuccessResponseVO(orderRefundService.selected(getCurrentUser().userId(), messageId));
    }

    /**
     * 选择只创建待确认提案，金额与数量由后端读取，实际提交只能通过独立的确认按钮。
     * @param messageId 消息Id
     * @param itemId 明细Id
     * @return 退款动作
     */
    @PostMapping("/{messageId}/select/{itemId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO select(@PathVariable("messageId") int messageId, @PathVariable("itemId") String itemId) {
        return getSuccessResponseVO(orderRefundService.select(getCurrentUser().userId(), messageId, itemId));
    }
}
