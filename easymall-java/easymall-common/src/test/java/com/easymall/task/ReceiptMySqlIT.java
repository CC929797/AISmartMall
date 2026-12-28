package com.easymall.task;

import com.easymall.action.*;
import com.easymall.entity.dto.PayOrderNotifyDTO;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.mcp.McpActionCall;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;

import static com.easymall.action.AiActionStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 仅在隔离 MySQL 运行。合成支付后模拟发货，走真实收货事务、订单 Mapper 和销量更新。
 * 本类的远程分支替换传输，独立 HTTP、Redis 票据和服务重启由 McpActionToolsIT 验证。
 */
@EnabledIfSystemProperty(named = "order.mysql.integration", matches = "true")
class ReceiptMySqlIT {
    private CheckoutMySqlFixture f;
    private JdbcTemplate db;
    private AiActionMapper actions;
    private OrderInfoMapper<OrderInfo, OrderInfoQuery> orders;
    private DataSourceTransactionManager manager;
    private String id;
    private final List<McpActionCall.Operation> calls = new ArrayList<>();

    @BeforeEach @SuppressWarnings("unchecked")
    void open() throws Exception {
        f = new CheckoutMySqlFixture();
        db = f.db.jdbc;
        assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("easymall_test");
        manager = new DataSourceTransactionManager(f.db.dataSource);
        actions = f.session.getMapper(AiActionMapper.class);
        orders = f.session.getMapper(OrderInfoMapper.class);
        var order = f.service.postOrder(f.user, f.order(2));
        var notify = new PayOrderNotifyDTO(order.getPayOrderId(), "RECEIPT" + f.suffix);
        notify.setAmount(order.getAmount());
        f.service.payOrderSuccess(notify);
        id = order.getOrderId();
        assertThat(orders.receiptLines(f.user, null)).isEmpty();
        db.update("UPDATE order_info SET order_status=2 WHERE order_id=?", id);
        db.update("UPDATE order_logistics_info SET logistics_status=1 WHERE order_id=?", id);
    }

    @AfterEach void close() {
        if (f != null) f.close();
    }

    /** 业务真正提交后才模拟丢失回复，恢复时记录每个工具名以排除再次调用写工具。 */
    private AiActionService workflow(boolean remote, Runnable beforeWrite, boolean loseReply) {
        var local = new LocalReceiptExecutor(orders, actions, f.service, manager);
        var server = new McpActionHandler(actions, local);
        ActionExecutor executor = remote ? McpActionExecutor.receipt(orders, (action, call) -> {
            calls.add(call.operation());
            if (!call.operation().lookup()) beforeWrite.run();
            var reply = server.handle(call, call.authorize(action));
            if (loseReply && !call.operation().lookup()) throw new IllegalStateException("模拟回执丢失");
            return reply;
        }) : local;
        return new AiActionService(actions, manager, List.of(executor), Duration.ofMinutes(5));
    }

    /** 每张提案有独立用户消息，避免重用一个消息掩盖两张卡争用同一主单的问题。 */
    private String proposal(AiActionService service) {
        var chat = UUID.randomUUID().toString();
        db.update("INSERT INTO agent_message(user_id,conversation_id,send_time,user_message) VALUES(?,?,NOW(),'确认收货')", f.user, chat);
        int message = db.queryForObject("SELECT message_id FROM agent_message WHERE conversation_id=?", Integer.class, chat);
        var snapshot = LocalReceiptExecutor.snapshot(orders.receiptLines(f.user, id));
        var view = service.create(f.user, chat, message, AiActionType.CONFIRM_RECEIPT, id, snapshot);
        assertThat(view.status()).isEqualTo(PENDING_CONFIRMATION);
        assertThat(view.snapshot()).isEqualTo(snapshot);
        return view.actionId();
    }

    private int sales() {
        return db.queryForObject("SELECT total_sale FROM product_info WHERE product_id=?", Integer.class, f.product);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void onlyOwnerMayConfirmAndDoubleClickCountsSalesOnce(boolean remote) throws Exception {
        var service = workflow(remote, () -> {}, false);
        assertThat(orders.receiptLines("OTHER", id)).isEmpty();
        assertThat(orders.receiptLines(f.user, "OTHER")).isEmpty();
        String action = proposal(service);
        assertThatThrownBy(() -> service.confirm("OTHER", action)).isInstanceOf(BusinessException.class);
        assertThat(sales()).isZero();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> service.confirm(f.user, action));
            var second = pool.submit(() -> service.confirm(f.user, action));
            assertThat(first.get().status()).isIn(EXECUTING, SUCCEEDED);
            assertThat(second.get().status()).isIn(EXECUTING, SUCCEEDED);
        }
        assertThat(service.confirm(f.user, action).status()).isEqualTo(SUCCEEDED);
        assertThat(actions.lock(f.user, action).businessResultId()).isEqualTo(id);
        assertThat(orders.selectByOrderId(id).getOrderStatus()).isEqualTo(3);
        assertThat(orders.receiptLines(f.user, null)).isEmpty();
        assertThat(sales()).isEqualTo(2);
        verifyNoInteractionsWithRefundChannel();
    }

    private void verifyNoInteractionsWithRefundChannel() {
        verify(f.payment, never()).refund(anyString(), anyString(), any());
    }

    /** 放弃与过期都不能产生业务绑定。直接调整隔离库截止时间，不影响开发配置的五分钟有效期。 */
    @Test void cancelledAndExpiredCardsLeaveOrderOpen() {
        var service = workflow(true, () -> fail("不能调用写工具"), false);
        String cancelled = proposal(service);
        service.cancel(f.user, cancelled);
        assertThat(service.confirm(f.user, cancelled).status()).isEqualTo(CANCELLED);
        String expired = proposal(service);
        db.update("UPDATE ai_action_request SET expires_at=UTC_TIMESTAMP(6) WHERE action_id=?", expired);
        assertThat(service.confirm(f.user, expired).status()).isEqualTo(EXPIRED);
        assertThat(actions.lock(f.user, expired).businessResultId()).isNull();
        assertThat(orders.receiptLines(f.user, id)).hasSize(1);
        assertThat(calls).isEmpty();
        assertThat(sales()).isZero();
    }

    /** 两张不同卡都可能已通过 Web 预检。最终只允许一张提交订单变化、业务绑定和销量。 */
    @Test void twoDifferentProposalsCannotBothCompleteTheSameOrder() throws Exception {
        var service = workflow(false, () -> {}, false);
        String a = proposal(service);
        String b = proposal(service);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> service.confirm(f.user, a));
            var second = pool.submit(() -> service.confirm(f.user, b));
            assertThat(List.of(first.get().status(), second.get().status())).containsExactlyInAnyOrder(SUCCEEDED, FAILED);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_action_request WHERE target_id=? AND business_result_id=?",
                Integer.class, id, id)).isOne();
        assertThat(sales()).isEqualTo(2);
    }

    /** 在原服务完成销量更新之后模拟同步登记失败，检查动作绑定是否真的与订单在一个事务中。 */
    @Test void businessRejectionRollsBackBindingAndSalesTogether() {
        var sync = mock(com.easymall.sync.SearchSyncService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.service, "searchSyncService", sync);
        doThrow(new BusinessException("模拟提交前拒绝")).when(sync).salesChanged(f.product);
        var service = workflow(false, () -> {}, false);
        String action = proposal(service);
        assertThat(service.confirm(f.user, action).status()).isEqualTo(FAILED);
        verify(sync).salesChanged(f.product);
        assertThat(actions.lock(f.user, action).businessResultId()).isNull();
        assertThat(orders.selectByOrderId(id).getOrderStatus()).isEqualTo(2);
        assertThat(sales()).isZero();
    }

    @Test void otherConfirmationDoesNotBelongToTheOldCard() {
        var service = workflow(true, () -> {}, false);
        String action = proposal(service);
        f.db.transaction.executeWithoutResult(tx -> f.service.confirmOrder(f.user, id));
        assertThat(service.confirm(f.user, action).status()).isEqualTo(FAILED);
        assertThat(actions.lock(f.user, action).businessResultId()).isNull();
        assertThat(calls).isEmpty();
        assertThat(sales()).isEqualTo(2);
    }

    @Test void receiptRequiresShipmentAndExcludesRefundedLines() {
        db.update("UPDATE order_info SET order_status=7 WHERE order_id=?", id);
        db.update("UPDATE order_logistics_info SET logistics_status=0 WHERE order_id=?", id);
        assertThat(orders.receiptLines(f.user, null)).isEmpty();
        db.update("UPDATE order_logistics_info SET logistics_status=2 WHERE order_id=?", id);
        // 克隆一行作为另一规格，在处理中应阻止整单收货，退款完成后只显示仍在履约的行。
        db.update("INSERT INTO order_item(order_id,order_item_id,product_id,product_name,property_value_id_hash,property_info,buy_count,item_amount,order_item_status) "
                + "SELECT order_id,?,product_id,product_name,property_value_id_hash,property_info,1,item_amount,2 FROM order_item WHERE order_id=?", id+"_2", id);
        assertThat(orders.receiptLines(f.user, null)).isEmpty();
        db.update("UPDATE order_item SET order_item_status=0 WHERE order_item_id=?", id+"_2");
        assertThat(orders.receiptLines(f.user, null)).extracting(ActionSnapshot.Item::orderItemId).containsExactly(id+"_1");
        var service = workflow(false, () -> {}, false);
        assertThat(service.confirm(f.user, proposal(service)).status()).isEqualTo(SUCCEEDED);
        assertThat(sales()).isEqualTo(2);
    }

    @Test void changeAfterWebConfirmationInvalidatesTheSnapshot() {
        var service = workflow(true, () -> db.update("UPDATE order_item SET item_amount=item_amount+1 WHERE order_id=?", id), false);
        String action = proposal(service);
        assertThat(service.confirm(f.user, action).status()).isEqualTo(FAILED);
        assertThat(actions.lock(f.user, action).businessResultId()).isNull();
        assertThat(sales()).isZero();
    }

    @Test void committedReceiptCanOnlyBeLookedUpAfterLostReply() {
        var service = workflow(true, () -> {}, true);
        String action = proposal(service);
        assertThat(service.confirm(f.user, action).status()).isEqualTo(UNKNOWN);
        db.update("UPDATE ai_action_request SET next_check_at=UTC_TIMESTAMP(6) WHERE action_id=?", action);
        var restarted = workflow(true, () -> fail("不得重发收货"), false);
        restarted.recoverDue();
        assertThat(restarted.get(f.user, action).status()).isEqualTo(SUCCEEDED);
        assertThat(calls).containsExactly(McpActionCall.Operation.RECEIPT, McpActionCall.Operation.RECEIPT_LOOKUP);
        assertThat(sales()).isEqualTo(2);
    }
}
