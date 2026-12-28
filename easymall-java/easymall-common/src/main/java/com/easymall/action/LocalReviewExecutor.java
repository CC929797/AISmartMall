package com.easymall.action;

import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.service.OrderCommentService;
import com.easymall.validation.AiCommentInputs;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static com.easymall.action.AiActionStatus.*;

/**
 * Web 本地执行和 MCP 服务端共用的文字首评入口。评价以订单明细为目标，
 * 但唯一性属于主订单，因此同一订单的不同明细也必须竞争同一把订单行锁。
 */
public final class LocalReviewExecutor implements ActionExecutor {
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper;
    private final AiActionMapper aiActionMapper;
    private final OrderCommentService orderCommentService;
    private final TransactionTemplate tx;

    public LocalReviewExecutor(OrderInfoMapper<OrderInfo, OrderInfoQuery> orderInfoMapper, AiActionMapper aiActionMapper,
                               OrderCommentService orderCommentService, PlatformTransactionManager manager) {
        this.orderInfoMapper = orderInfoMapper;
        this.aiActionMapper = aiActionMapper;
        this.orderCommentService = orderCommentService;
        this.tx = new TransactionTemplate(manager);
    }

    @Override
    public AiActionType type() {
        return AiActionType.PRODUCT_REVIEW;
    }
    @Override
    public String toolName() {
        return "local.publishReview";
    }
    @Override
    public String lookupToolName() {
        return "local.lookupReview";
    }

    /** 只冻结一件购买明细和用户最终核对的原文。确认阶段不再调用模型或读取浏览器中的编辑框。 */
    public static ActionSnapshot snapshot(ActionSnapshot.Item line, String content, Integer rating) {
        return new ActionSnapshot("review-item-v1", List.of(line), "CNY", null, content, rating);
    }

    /**
     * 创建、领取、执行前均重新查询。即便名称价格相同，换了商品或 SKU 也会因为明细摘要变化而失效。
     * @param orders 订单数据访问对象
     * @param owner 所有者
     * @param id 动作 ID
     * @param expected 预期动作快照
     * @return 是否匹配
     */
    static boolean matches(OrderInfoMapper<OrderInfo, OrderInfoQuery> orders, String owner, String id, ActionSnapshot expected) {
        if (expected == null || id == null || id.isBlank() || expected.items().size() != 1) {
            return false;
        }
        var line = expected.items().getFirst();
        if (!id.equals(line.orderItemId()) || line.receiptLineHash() == null) {
            return false;
        }
        AiCommentInputs.requireComment(owner, line.orderId(), expected.reviewContent(), null, expected.rating());
        var current = orders.reviewLines(owner, line.orderId(), id, null);

        return current.size() == 1 && snapshot(current.getFirst(), expected.reviewContent(), expected.rating()).equals(expected);
    }

    @Override
    public boolean allowed(String owner, String id, ActionSnapshot expected) {
        return matches(orderInfoMapper, owner, id, expected);
    }

    /**
     * 先锁已确认动作，再锁主单。结果绑定、已评价标记和首评记录必须一起提交，防止超时后重复发表。
     * @param action 动作请求
     * @param expected 预期动作快照
     * @return 动作执行结果
     */
    @Override
    public Outcome execute(AiActionRequest action, ActionSnapshot expected) {
        // 验证动作请求
        if (action.actionType() != type() || action.status() != EXECUTING || expected == null
                || !expected.equals(AiActionService.decode(action))) {
            throw new SecurityException("评价确认无效");
        }
        try {
            return tx.execute(status -> {
                // 锁定动作
                var current = aiActionMapper.lock(action.ownerId(), action.actionId());
                // 验证动作快照
                if (current == null || !current.businessRequestId().equals(action.businessRequestId())
                        || !current.parametersHash().equals(action.parametersHash())
                        || !expected.equals(AiActionService.decode(current))) {
                    throw new SecurityException("评价已变更");
                }
                // 是否是查看动作
                if (current.businessResultId() != null || current.status() != EXECUTING) {
                    return lookup(current);
                }
                // 获取订单Id
                var orderId = expected.items().getFirst().orderId();
                // 获取要评价的订单
                var order = orderInfoMapper.selectOrderForUpdate(orderId);
                // 验证订单
                if (order == null || !action.ownerId().equals(order.getUserId())
                        || !allowed(action.ownerId(), action.targetId(), expected)
                        || aiActionMapper.bindReview(action) != 1) {
                    return new Outcome(FAILED, null);
                }
                // 提交评价
                orderCommentService.postItemComment(action.ownerId(), orderId, action.targetId(), expected.reviewContent(), expected.rating());
                // 返回结果
                return new Outcome(SUCCEEDED, action.targetId());
            });
        } catch (BusinessException rejected) {
            // 业务拒绝时事务已回滚；其他异常交给动作框架按未知结果查证，不自动重发。
            return new Outcome(FAILED, null);
        }
    }

    /** 即使订单页已发表同样的文字，也不能代替本动作的事务凭据。查证不写入任何评价。 */
    @Override
    public Outcome lookup(AiActionRequest action) {
        return action.actionType() == type() && action.targetId().equals(action.businessResultId())
                ? new Outcome(SUCCEEDED, action.targetId()) : new Outcome(UNKNOWN, null);
    }
}
