package com.easymall.controller;

import com.easymall.annotation.GlobalInterceptor;
import com.easymall.entity.vo.ResponseVO;
import com.easymall.service.OrderReviewService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/**
 * 评价编辑接口仅负责读取、整理、生成提案。用户身份来自登录态。
 * 发表和放弃复用 AgentActionController 的空请求体接口，防止确认时替换原文或星级。
 */
@RestController
@RequestMapping("/agent/actions/review-messages")
@ConditionalOnProperty(prefix = "ai.action", name = {"enabled", "review-enabled"}, havingValue = "true")
public class OrderReviewController extends ABaseController {
    private final OrderReviewService orderReviewService;

    public OrderReviewController(OrderReviewService orderReviewService) {
        this.orderReviewService = orderReviewService;
    }

    /**
     * 历史消息加载时按消息号恢复最新提案，尚未提交草稿时返回空。
     * @param messageId 消息Id
     */
    @GetMapping("/{messageId}")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO selected(@PathVariable("messageId") int messageId) {
        return getSuccessResponseVO(orderReviewService.selected(getCurrentUser().userId(), messageId));
    }

    /**
     * 编辑框文本是唯一需要整理的内容，不接收客户端拼接的模型提示词或订单资料。
     * @param content 内容
     */
    public record Experience(String content) {}

    /**
     * AI 辅助整理用户输入的评价内容
     * @param messageId 消息Id
     * @param experience 内容
     */
    @PostMapping("/{messageId}/polish")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO polish(@PathVariable("messageId") int messageId, @RequestBody Experience experience) {
        return getSuccessResponseVO(orderReviewService.polish(getCurrentUser().userId(), messageId, experience.content()));
    }

    /**
     * 生成/更新评价内容
     * 只生成新的待确认卡，用户仍须单独点击发表。
     * @param messageId 消息Id
     * @param draft 草稿
     */
    @PostMapping("/{messageId}/draft")
    @GlobalInterceptor(checkLogin = true)
    public ResponseVO draft(@PathVariable("messageId") int messageId, @RequestBody OrderReviewService.Draft draft) {
        return getSuccessResponseVO(orderReviewService.propose(getCurrentUser().userId(), messageId, draft));
    }
}
