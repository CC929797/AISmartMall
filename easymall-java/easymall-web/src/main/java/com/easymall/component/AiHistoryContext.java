package com.easymall.component;

import com.easymall.component.shopping.RequirementExtractor;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.enums.ProductStatusEnum;
import com.easymall.entity.enums.UserIntentEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.ProductInfo;
import com.easymall.entity.query.AgentMessageQuery;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.entity.query.ProductInfoQuery;
import com.easymall.entity.query.SimplePage;
import com.easymall.exception.BusinessException;
import com.easymall.service.AgentMessageService;
import com.easymall.service.OrderInfoService;
import com.easymall.service.ProductInfoService;
import com.easymall.utils.JsonUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 把当前会话的已完成历史转换成模型可读取的用户消息和助手消息。
 * 一条 AgentMessage 保存一轮问答，进入模型时展开为一问一答。
 * 商品和订单卡片使用经当前状态校验的 ID，避免模型依据旧快照回答价格或订单状态。
 */
@Component
public class AiHistoryContext {
    static final String PENDING_PRODUCT_TARGET = "shopping:pending-target";
    /** 先限制数据库读取的最近轮数，再按 Token 预算决定保留哪些轮次。 */
    private static final int HISTORY_LIMIT = 10;
    /** 每张历史卡片参与校验的不同业务 ID 数量上限。 */
    private static final int CARD_REFERENCE_LIMIT = 20;
    /** 在正文的估算 Token 之外，为一问一答的消息格式留出余量。 */
    private static final int ROUND_OVERHEAD_TOKENS = 8;

    private final AgentMessageService messages;
    private final ProductInfoService products;
    private final OrderInfoService orders;
    private final JTokkitTokenCountEstimator tokenizer = new JTokkitTokenCountEstimator();
    /** 历史专用预算，当前提问和本次检索结果由调用方另行加入。 */
    private final int tokenBudget;

    public AiHistoryContext(AgentMessageService messages, ProductInfoService products, OrderInfoService orders,
                            @Value("${ai.history.token-budget:2048}") int tokenBudget) {
        if (tokenBudget < 0) {
            throw new IllegalArgumentException("AI历史Token预算不能为负数");
        }
        this.messages = messages;
        this.products = products;
        this.orders = orders;
        this.tokenBudget = tokenBudget;
    }

    /**
     * 读取本次提问之前的已完成历史，并返回按时间正序排列的完整轮次。
     * 同一份历史可以供意图识别和普通问答使用。
     *
     * @param current 已受理的当前消息，提供用户 ID、会话 ID 和消息 ID
     * @return 符合历史预算的模型消息以及最近一轮导购上下文
     */
    public History load(AgentMessage current) {
        if (tokenBudget == 0 || current.getConversationId() == null) {
            return new History(List.of(), null, null);
        }

        AgentMessageQuery query = new AgentMessageQuery();
        query.setUserId(current.getUserId());
        query.setConversationId(current.getConversationId());
        // Mapper 的上界包含指定 ID，减一后才能排除当前提问。已完成状态也会排除失败、取消和超时。
        query.setMaxMessageId(current.getMessageId() - 1);
        query.setStatus(AgentMessageStatusEnum.COMPLETE.getStatus());
        query.setOrderBy("message_id desc");
        query.setSimplePage(new SimplePage(0, HISTORY_LIMIT));
        // 查询历史消息
        List<Round> rounds = messages.findListByParam(query).stream().map(Round::from).toList();
        // 将同类型引用先去重，再分别批量查商品表和订单表，避免每张历史卡片单独查询。
        // 利用历史对话中AI回答的商品Id信息，去商品数据库查询可引用的商品ID
        Set<String> visibleProducts = visibleProducts(ids(rounds, UserIntentEnum.PRODUCT_SEARCH));
        // 利用历史对话中AI回答的订单Id信息，去订单数据库查询可引用的订单ID
        Set<String> ownedOrders = ownedOrders(current.getUserId(), ids(rounds, UserIntentEnum.QUERY_ORDER));

        // 先消耗预算保留最近的问答，遇到放不下的完整轮次就停止，保留一段连贯的近期历史。
        int remaining = tokenBudget;

        List<Message> history = new ArrayList<>();
        // 上一轮导购信息
        ShoppingTurn previousShopping = null;
        // 等待的目标问题
        String pendingTargetQuestion = null;
        for (Round round : rounds) {
            String reply = switch (round.type()) {
                // 校验商品和订单引用
                case PRODUCT_SEARCH -> references(round.ids(), visibleProducts, "可引用商品ID");
                // 比较卡保存上一次展示时的事实，仅向模型说明已完成比较。后续由实际 SKU 引用刷新数据。
                case PRODUCT_COMPARISON -> "已在会话里展示两款商品的规格比较。";
                // 历史页面保留来源快照，模型只知道曾回答过，避免政策更新后重复沿用旧原文。
                case FAQ -> "已回答过商城规则问题，再次咨询时请重新查询当前政策。";
                case QUERY_ORDER -> references(round.ids(), ownedOrders, "可引用订单ID");
                // 不能把候选、动作编号或未确认的提案交给模型作为已取消的证据。
                case CANCEL_PROPOSAL -> "曾展示取消订单卡片，是否执行请查看卡片实时结果。";
                // 不能将订单明细、动作编号交给模型重复使用，聊天历史也不能证明已经退款。
                case REFUND_PROPOSAL -> "曾展示明细退款卡片，实际退款结果请查看当前卡片状态。";
                // 收货结果可能在消息结束之后改变，不能从候选或旧卡推断订单已经完成。
                case RECEIPT_PROPOSAL -> "曾展示收货卡片，是否已确认收货请查看卡片实时状态。";
                // 候选明细和草稿不进入模型历史，也不能据此认定已经发表。
                case REVIEW_PROPOSAL -> "曾展示商品评价编辑卡，发表结果以当前卡片状态为准。";
                default -> round.answer();
            };
            if (round.question() == null || round.question().isBlank() || reply == null || reply.isBlank()) {
                continue;
            }
            // 计算 Token 数并判断是否超出预算
            int cost = tokenizer.estimate(round.question()) + tokenizer.estimate(reply) + ROUND_OVERHEAD_TOKENS;
            if (cost > remaining) {
                break;
            }
            // 只有历史消息才可能包含导购信息
            if (history.isEmpty()) {
                // 只有紧接着上一轮导购或追问才续接，避免把旧会话主题带入新问题。
                if (round.type() == UserIntentEnum.PRODUCT_SEARCH) {
                    previousShopping = new ShoppingTurn(round.question(), round.ids().stream().filter(visibleProducts::contains).toList());
                } else if (round.waitingForProductTarget()) {
                    pendingTargetQuestion = round.question();
                }
            }
            remaining -= cost;
            // 当前轮更早，插到列表头部。先插回复再插问题，最终顺序是「问题、回复」。
            history.addFirst(new AssistantMessage(reply));
            history.addFirst(new UserMessage(round.question()));
        }

        return new History(List.copyOf(history), previousShopping, pendingTargetQuestion);
    }

    /**
     * 在当前业务表中校验商品仍为在售状态，只返回可继续引用的商品 ID。
     */
    private Set<String> visibleProducts(List<String> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        ProductInfoQuery query = new ProductInfoQuery();
        query.setProductIdList(ids);
        query.setStatus(ProductStatusEnum.ON_SALE.getStatus());
        return products.findListByParam(query).stream().map(ProductInfo::getProductId).collect(Collectors.toSet());
    }

    /**
     * 订单引用还要满足归属本人且未删除，历史卡片中保存的 ID 只用来定位候选订单。
     */
    private Set<String> ownedOrders(String owner, List<String> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        OrderInfoQuery query = new OrderInfoQuery();
        query.setOrderIdList(ids);
        query.setUserId(owner);
        query.setExecuteOrderStatusList(new Integer[]{OrderStatusEnum.DELETE.getStatus()});
        return orders.findListByParam(query).stream().filter(order -> owner.equals(order.getUserId()))
                .map(OrderInfo::getOrderId).collect(Collectors.toSet());
    }

    /**
     * 收集同一种业务卡片的引用 ID，供当前状态校验使用。
     */
    private static List<String> ids(List<Round> rounds, UserIntentEnum type) {
        return rounds.stream().filter(round -> round.type() == type).flatMap(round -> round.ids().stream())
                .distinct().toList();
    }

    /**
     * 保留原卡片的 ID 顺序，只把查验通过的 ID 放进模型上下文。
     * 所有引用都已失效时，用提示文字保留这轮对话的含义。
     */
    private static String references(List<String> ids, Set<String> available, String label) {
        List<String> verified = ids.stream().filter(available::contains).toList();
        return verified.isEmpty() ? "当前没有可引用的结果。" : label + " " + JsonUtils.convertObj2Json(verified);
    }

    /**
     * 一轮问答的中间结构，包含待校验的业务引用。
     * @param question 用户问题
     * @param answer 模型回复
     * @param type 业务意图
     * @param ids 业务引用 ID 列表
     * @param waitingForProductTarget 是否等待商品目标问题
     */
    private record Round(String question, String answer, UserIntentEnum type, List<String> ids, boolean waitingForProductTarget) {
        private static Round from(AgentMessage message) {
            UserIntentEnum type = UserIntentEnum.CHAT;
            if (UserIntentEnum.PRODUCT_SEARCH.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.PRODUCT_SEARCH;
            } else if (UserIntentEnum.PRODUCT_COMPARISON.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.PRODUCT_COMPARISON;
            } else if (UserIntentEnum.FAQ.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.FAQ;
            } else if (UserIntentEnum.CANCEL_PROPOSAL.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.CANCEL_PROPOSAL;
            } else if (UserIntentEnum.REFUND_PROPOSAL.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.REFUND_PROPOSAL;
            } else if (UserIntentEnum.RECEIPT_PROPOSAL.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.RECEIPT_PROPOSAL;
            } else if (UserIntentEnum.REVIEW_PROPOSAL.getKey().equals(message.getBizType())) {
                // 评价原话也可能含订单号和个人体验。后续聊天只需要知道上一轮展示过编辑卡。
                return new Round("用户请求评价商品。", null, UserIntentEnum.REVIEW_PROPOSAL, List.of(), false);
            } else if (UserIntentEnum.QUERY_ORDER.getKey().equals(message.getBizType())) {
                type = UserIntentEnum.QUERY_ORDER;
            }
            List<String> ids = type == UserIntentEnum.CHAT ? List.of() : cardIds(message.getBizData());
            // 封装为 Round 问答结构对象
            boolean waitingForProductTarget = type == UserIntentEnum.CHAT
                    && (PENDING_PRODUCT_TARGET.equals(message.getBizData())
                    || (RequirementExtractor.PRODUCT_TARGET_QUESTION.equals(message.getAssistantMessage())
                    && RequirementExtractor.refersToSameProduct(message.getUserMessage())));

            return new Round(message.getUserMessage(), message.getAssistantMessage(), type, ids, waitingForProductTarget);
        }

        /**
         * 从历史消息的 bizData 读取 ID 列表，过滤空值、重复值及过长的条目。
         */
        private static List<String> cardIds(String data) {
            if (data == null || data.isBlank()) {
                return List.of();
            }
            try {
                List<String> saved = JsonUtils.convertJsonArray2List(data, String.class);
                return saved == null ? List.of() : saved.stream()
                        .filter(id -> id != null && !id.isBlank() && id.length() <= 64)
                        .distinct().limit(CARD_REFERENCE_LIMIT).toList();
            } catch (BusinessException ignored) {
                // 部分旧卡片没有可解析的 ID，按无可引用对象处理。
                return List.of();
            }
        }
    }

    /**
     * 模型对话历史结构
     * @param modelMessages 模型对话消息列表
     * @param previousShopping 上一轮导购信息
     * @param pendingTargetQuestion 等待的目标问题
     */
    public record History(List<Message> modelMessages, ShoppingTurn previousShopping, String pendingTargetQuestion) {}

    /**
     * 只能继续引用同一会话中刚返回且仍在售的商品。
     */
    public record ShoppingTurn(String question, List<String> productIds) {}
}
