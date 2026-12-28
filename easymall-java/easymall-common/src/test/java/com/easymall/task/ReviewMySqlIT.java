package com.easymall.task;

import com.easymall.action.*;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.*;
import com.easymall.mcp.McpActionCall;
import com.easymall.service.Impl.OrderCommentServiceImpl;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;

import static com.easymall.action.AiActionStatus.*;
import static org.assertj.core.api.Assertions.*;

/** 固定使用 13306 的隔离 MySQL 与合成订单。远程分支走真实处理器和审计校验，仅替换 HTTP 传输。 */
@EnabledIfSystemProperty(named = "order.mysql.integration", matches = "true")
class ReviewMySqlIT {
    private CheckoutMySqlFixture f;
    private JdbcTemplate db;
    private OrderInfoMapper<OrderInfo, OrderInfoQuery> orders;
    private AiActionMapper actions;
    private DataSourceTransactionManager manager;
    private LocalReviewExecutor local;
    private String owner, order;
    private ActionSnapshot.Item line;
    private final List<McpActionCall.Operation> calls = Collections.synchronizedList(new ArrayList<>());

    /** 首次运行按正式顺序建动作表并追加修订号，保留历史动作供复查。 */
    @BeforeEach @SuppressWarnings("unchecked")
    void open() throws Exception {
        f = new CheckoutMySqlFixture();
        db = f.db.jdbc;
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("easymall_test");
        var path = f.db.envFile.getParent().getParent().getParent().resolve("easymall-java/db/migration");
        try (var conn = f.db.dataSource.getConnection()) {
            for (var step : List.of("V20261223_01__ai_action_request.sql", "V20261228_01__ai_review_revision.sql")) {
                var column = step.startsWith("V20261223") ? "action_id" : "review_revision";
                if (db.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                        + "AND table_name='ai_action_request' AND column_name=?", Integer.class, column) == 0) {
                    ScriptUtils.executeSqlScript(conn, new FileSystemResource(path.resolve(step)));
                }
            }
        }
        manager = new DataSourceTransactionManager(f.db.dataSource);
        actions = f.session.getMapper(AiActionMapper.class);
        orders = f.session.getMapper(OrderInfoMapper.class);
        comments = new OrderCommentServiceImpl();
        ReflectionTestUtils.setField(comments, "orderInfoMapper", orders);
        ReflectionTestUtils.setField(comments, "orderCommentMapper", f.session.getMapper(OrderCommentMapper.class));
        ReflectionTestUtils.setField(comments, "orderItemMapper", f.items);
        local = new LocalReviewExecutor(orders, actions, comments, manager);
        // 合成用户取十位以符合商城评论入口限制，第二件商品刻意与第一件不同。
        owner = "R" + f.suffix.substring(0, 9);
        order = f.service.postOrder(f.user, f.order(1)).getOrderId();
        db.update("UPDATE order_info SET user_id=? WHERE order_id=?", owner, order);
        assertThat(orders.reviewLines(owner, order, null, null)).isEmpty();
        db.update("UPDATE order_info SET order_status=3 WHERE order_id=?", order);
        db.update("INSERT INTO order_item(order_id,order_item_id,product_id,product_name,property_value_id_hash,property_info,buy_count,item_amount,order_item_status) "
                + "VALUES(?,?,?,'合成鱼竿','second','3.6米',1,18.16,1)", order, order + "_2", f.suffix);
        assertThat(orders.reviewLines(owner, order, null, null)).hasSize(2);
        line = orders.reviewLines(owner, null, null, "鱼竿").getFirst();
        assertThat(orders.reviewLines(f.user, order, line.orderItemId(), null)).isEmpty();
    }

    @AfterEach void close() { if (f != null) f.close(); }

    private OrderCommentServiceImpl comments;

    /** B05、B06、B08：按状态逐个检查，在同一主单内排除已退款明细但保留正常明细。 */
    @Test void eligibleLinesOnly() {
        for (int state : List.of(0, 1, 2, 4)) {
            db.update("UPDATE order_info SET order_status=? WHERE order_id=?", state, order);
            assertThat(orders.reviewLines(owner, order, null, null)).isEmpty();
        }
        db.update("UPDATE order_info SET order_status=3 WHERE order_id=?", order);
        db.update("UPDATE order_item SET order_item_status=0 WHERE order_item_id=?", line.orderItemId());
        assertThat(orders.reviewLines(owner, order, null, null)).hasSize(1);
        assertThat(orders.reviewLines(owner, null, line.orderItemId(), null)).isEmpty();
        assertThat(orders.reviewLines(owner, "NO999", null, null)).isEmpty();
    }

    /** E02、E03、E04、G01、G02：重新创建服务后只读恢复，另一身份和其他消息不能替换旧卡。 */
    @Test void restoreAndIsolateCards() {
        var service = workflow(false, false);
        var first = propose(service);
        var second = propose(service);
        var restored = workflow(false, false);
        assertThat(restored.get(owner, first.actionId())).isEqualTo(service.get(owner, first.actionId()));
        assertThat(actions.latestReview(f.user, first.messageId())).isNull();
        assertThatThrownBy(() -> restored.get(f.user, first.actionId())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> restored.cancel(f.user, first.actionId())).isInstanceOf(BusinessException.class);
        for (var user : List.of(owner, f.user)) {
            assertThatThrownBy(() -> restored.reviseReview(user, second.conversationId(), second.messageId(),
                    line.orderItemId(), LocalReviewExecutor.snapshot(line, "略硬", 4), first.actionId()))
                    .isInstanceOf(BusinessException.class);
        }
        assertThat(restored.cancel(owner, first.actionId()).status()).isEqualTo(CANCELLED);
        assertThat(restored.get(owner, second.actionId()).status()).isEqualTo(PENDING_CONFIRMATION);
        assertThat(restored.cancel(owner, second.actionId()).status()).isEqualTo(CANCELLED);
        assertThat(count()).isZero();
    }

    /** F04：订单页先发表后，旧 AI 卡不应冒领成功或覆盖原文。 */
    @Test void ordinaryReviewWins() {
        var service = workflow(true, false);
        var first = propose(service);
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(tx ->
                comments.postComment(owner, order, "来自订单页", null, 3));
        assertThat(service.confirm(owner, first.actionId()).status()).isEqualTo(FAILED);
        assertThat(calls).isEmpty();
        assertThat(db.queryForMap("SELECT star,comment_content FROM order_comment WHERE order_id=?", order))
                .containsEntry("star", 3).containsEntry("comment_content", "来自订单页");
    }

    /** 模拟服务端已提交但响应在传输中丢失，便于断言查证时没有重复写入。 */
    private AiActionService workflow(boolean remote, boolean loseReply) {
        var handler = new McpActionHandler(actions, local);
        ActionExecutor executor = remote ? McpActionExecutor.review(orders, (action, call) -> {
            calls.add(call.operation());
            var reply = handler.handle(call, call.authorize(action));
            if (loseReply && !call.operation().lookup()) throw new IllegalStateException("模拟回执丢失");
            return reply;
        }) : local;
        return new AiActionService(actions, manager, List.of(executor), Duration.ofMinutes(5));
    }

    private AiActionRequest propose(AiActionService workflow) {
        var chat = UUID.randomUUID().toString();
        db.update("INSERT INTO agent_message(user_id,conversation_id,send_time,user_message) VALUES(?,?,NOW(),'评价')", owner, chat);
        int message = db.queryForObject("SELECT message_id FROM agent_message WHERE conversation_id=?", Integer.class, chat);
        workflow.create(owner, chat, message, AiActionType.PRODUCT_REVIEW, line.orderItemId(),
                LocalReviewExecutor.snapshot(line, "竿子很轻", 5));
        return actions.latestReview(owner, message);
    }

    /** 确认前数据库必须无评价，编辑后原卡无法发表，最终只保存第二件商品和新版本原文。 */
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void editAndPublish(boolean remote) {
        var service = workflow(remote, false);
        var first = propose(service);
        assertThatThrownBy(() -> service.confirm(f.user, first.actionId())).isInstanceOf(BusinessException.class);
        var revised = service.reviseReview(owner, first.conversationId(), first.messageId(), line.orderItemId(),
                LocalReviewExecutor.snapshot(line, "手感不错，略硬。", 4), first.actionId());
        assertThat(revised.actionId()).isNotEqualTo(first.actionId());
        assertThat(actions.latestReview(owner, first.messageId()).actionId()).isEqualTo(revised.actionId());
        assertThat(service.confirm(owner, first.actionId()).status()).isEqualTo(CANCELLED);
        assertThat(count()).isZero();
        assertThat(service.confirm(owner, revised.actionId()).status()).isEqualTo(SUCCEEDED);
        assertThat(service.confirm(owner, revised.actionId()).status()).isEqualTo(SUCCEEDED);
        assertThat(count()).isOne();
        assertThat(db.queryForMap("SELECT product_id,property_info,comment_content,star FROM order_comment WHERE order_id=?", order))
                .containsEntry("product_id", f.suffix).containsEntry("property_info", "3.6米")
                .containsEntry("comment_content", "手感不错，略硬。").containsEntry("star", 4);
        assertThat(orders.reviewLines(owner, order, null, null)).isEmpty();
    }

    private int count() {
        return db.queryForObject("SELECT COUNT(*) FROM order_comment WHERE order_id=?", Integer.class, order);
    }

    /** 不同消息可以各自生成提案，但即使两个确认同时到达也只能有一个成功。 */
    @Test void competingCards() throws Exception {
        var service = workflow(false, false);
        var first = propose(service);
        var second = propose(service);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> service.confirm(owner, first.actionId()).status());
            var b = pool.submit(() -> service.confirm(owner, second.actionId()).status());
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(SUCCEEDED, FAILED);
        }
        assertThat(count()).isOne();
    }

    /** B07：两笔真实的合成主单分别属于甲乙，先验证各自能查到，再双向交叉查询。 */
    @Test void bothOwnersAreIsolated() {
        var other = f.service.postOrder(f.user, f.order(1)).getOrderId();
        db.update("UPDATE order_info SET order_status=3 WHERE order_id=?", other);
        var otherLine = orders.reviewLines(f.user, other, null, null).getFirst();
        assertThat(orders.reviewLines(owner, other, null, null)).isEmpty();
        assertThat(orders.reviewLines(owner, null, otherLine.orderItemId(), null)).isEmpty();
        assertThat(orders.reviewLines(f.user, order, null, null)).isEmpty();
        assertThat(orders.reviewLines(f.user, null, line.orderItemId(), null)).isEmpty();
    }

    /** 已过期或规格、金额已变化的确认请求不得写入。 */
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void expiredAndStale(boolean price) {
        var service = workflow(true, false);
        var first = propose(service);
        db.update("UPDATE ai_action_request SET expires_at=UTC_TIMESTAMP(6) WHERE action_id=?", first.actionId());
        assertThat(service.confirm(owner, first.actionId()).status()).isEqualTo(EXPIRED);
        var next = propose(service);
        if (price) db.update("UPDATE order_item SET item_amount=item_amount+1 WHERE order_item_id=?", line.orderItemId());
        else db.update("UPDATE order_item SET property_value_id_hash='changed' WHERE order_item_id=?", line.orderItemId());
        assertThat(service.confirm(owner, next.actionId()).status()).isEqualTo(FAILED);
        assertThat(count()).isZero();
        assertThat(calls).isEmpty();
    }

    /** 被放弃的提案、被篡改的正文都不能写入评价。直接修改测试快照但保留旧摘要，模拟不一致数据。 */
    @Test void cancelledAndTampered() {
        var service = workflow(true, false);
        var cancelled = propose(service);
        assertThat(service.cancel(owner, cancelled.actionId()).status()).isEqualTo(CANCELLED);
        assertThat(service.confirm(owner, cancelled.actionId()).status()).isEqualTo(CANCELLED);
        var changed = propose(service);
        db.update("UPDATE ai_action_request SET parameters_snapshot=REPLACE(parameters_snapshot,'竿子很轻','未经确认') WHERE action_id=?",
                changed.actionId());
        assertThat(service.confirm(owner, changed.actionId()).status()).isEqualTo(FAILED);
        assertThat(calls).isEmpty();
        assertThat(count()).isZero();
    }

    /** 模拟评论落库时业务拒绝，验证动作结果绑定也回滚，不能让只读查证错误地报告成功。 */
    @Test void bindingRollsBackOnRejection() {
        var rejected = org.mockito.Mockito.mock(com.easymall.service.OrderCommentService.class);
        org.mockito.Mockito.doThrow(new BusinessException("模拟首评被拒绝")).when(rejected)
                .postItemComment(owner, order, line.orderItemId(), "竿子很轻", 5);
        local = new LocalReviewExecutor(orders, actions, rejected, manager);
        var service = workflow(false, false);
        var action = propose(service);
        assertThat(service.confirm(owner, action.actionId()).status()).isEqualTo(FAILED);
        assertThat(actions.latestReview(owner, action.messageId()).businessResultId()).isNull();
        assertThat(count()).isZero();
    }

    /** 重新构造执行服务模拟重启，只查已提交的动作绑定，不以普通订单页产生的评价推断成功。 */
    @Test void recover() {
        var service = workflow(true, true);
        var action = propose(service);
        assertThat(service.confirm(owner, action.actionId()).status()).isEqualTo(UNKNOWN);
        db.update("UPDATE ai_action_request SET next_check_at=UTC_TIMESTAMP(6) WHERE action_id=?", action.actionId());
        workflow(true, false).recoverDue();
        assertThat(service.get(owner, action.actionId()).status()).isEqualTo(SUCCEEDED);
        assertThat(calls).containsExactly(McpActionCall.Operation.REVIEW, McpActionCall.Operation.REVIEW_LOOKUP);
        assertThat(count()).isOne();
    }
}
