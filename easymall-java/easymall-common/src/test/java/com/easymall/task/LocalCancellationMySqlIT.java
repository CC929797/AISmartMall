package com.easymall.task;

import com.easymall.action.*;
import com.easymall.entity.dto.PayInfoDTO;
import com.easymall.entity.dto.PayOrderNotifyDTO;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.order.PaymentCloseResult;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static com.easymall.action.AiActionStatus.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实隔离库下单、预占库存、关单、落审计。只替换外部支付渠道和缓存，不使用用户的开发订单。 */
@EnabledIfSystemProperty(named="order.mysql.integration", matches="true")
@Timeout(40)
class LocalCancellationMySqlIT {
    private CheckoutMySqlFixture f;
    private OrderInfoMapper<OrderInfo, OrderInfoQuery> orders;
    private AiActionService actions;
    private PayInfoDTO pay;

    @BeforeEach @SuppressWarnings("unchecked")
    void open() throws Exception {
        f = new CheckoutMySqlFixture();
        if (f.db.jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema=database() AND table_name='ai_action_request'",Integer.class)==0) {
            var sql = f.db.envFile.getParent().getParent().getParent()
                    .resolve("easymall-java/db/migration/V20261223_01__ai_action_request.sql");
            try (var conn = f.db.dataSource.getConnection()) {
                ScriptUtils.executeSqlScript(conn,new FileSystemResource(sql));
            }
        }
        orders = f.session.getMapper(OrderInfoMapper.class);
        actions = new AiActionService(f.session.getMapper(AiActionMapper.class),new DataSourceTransactionManager(f.db.dataSource),
                List.of(new LocalCancellationExecutor(orders,f.service)),Duration.ofMinutes(5));
        // 两个商品产生两个主单，实际使用同一个支付单。第一件购买两份，防止小计重复乘数量。
        String product = "P9"+f.suffix, property = "V9"+f.suffix;
        f.addProduct(product,property,5);
        var request = f.order(2);
        request.setOrderList(List.of(CheckoutMySqlFixture.item(f.product,f.property,2),
                CheckoutMySqlFixture.item(product,property,1)));
        pay = f.service.postOrder(f.user,request);
    }

    @AfterEach void close() { if (f != null) f.close(); }

    /** 模拟聊天已受理，生成整组不可变快照。 */
    private String prepare() {
        var candidates = orders.cancelCandidates(f.user,null);
        assertThat(candidates).hasSize(2);
        assertThat(orders.cancelCandidates("other",candidates.getFirst().getOrderId())).isEmpty();
        assertThat(orders.cancelCandidates(f.user,candidates.getFirst().getOrderId())).hasSize(1);
        String conversation = UUID.randomUUID().toString();
        f.db.jdbc.update("INSERT INTO agent_message(user_id,conversation_id,send_time,user_message) VALUES(?,?,NOW(),'帮我取消订单')", f.user,conversation);
        int message = f.db.jdbc.queryForObject("SELECT message_id FROM agent_message WHERE conversation_id=?", Integer.class,conversation);
        var snapshot = LocalCancellationExecutor.snapshot(f.user,pay.getPayOrderId(),orders.cancellationGroup(pay.getPayOrderId(),false));
        assertThat(snapshot.items()).hasSize(2);
        assertThat(snapshot.items().stream().mapToInt(ActionSnapshot.Item::quantity).sum()).isEqualTo(3);
        var view = actions.create(f.user,conversation,message,AiActionType.CANCEL_ORDER,pay.getPayOrderId(),snapshot);
        assertThat(view.status()).isEqualTo(PENDING_CONFIRMATION);
        assertThat(f.stock()).isEqualTo(3);
        verify(f.payment,never()).closeOrder(anyString());
        return view.actionId();
    }

    @Test void duplicateConfirmRestoresInventoryOnce() throws Exception {
        String id = prepare();
        when(f.payment.closeOrder(pay.getPayOrderId())).thenReturn(PaymentCloseResult.CLOSED);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var gate = new CyclicBarrier(6);
            var results = java.util.stream.IntStream.range(0,6).mapToObj(n -> pool.submit(() -> {
                gate.await();
                return actions.confirm(f.user,id).status();
            })).toList();
            for (var future:results) assertThat(future.get()).isIn(EXECUTING,SUCCEEDED);
        }
        assertThat(actions.confirm(f.user,id).status()).isEqualTo(SUCCEEDED);
        assertThat(orders.cancellationGroup(pay.getPayOrderId(),false)).extracting(OrderInfo::getOrderStatus).containsExactly(4,4);
        verify(f.payment,times(1)).closeOrder(pay.getPayOrderId());
        assertThat(f.stock()).isEqualTo(5);
        assertThat(f.eventCount("ORDER_CANCELLED",pay.getPayOrderId())).isOne();
    }

    @Test void paymentWinsBeforeConfirmation() {
        String id = prepare();
        var paid = new PayOrderNotifyDTO(pay.getPayOrderId(),"TEST_PAID");
        paid.setAmount(pay.getAmount());
        f.service.payOrderSuccess(paid);
        assertThat(actions.confirm(f.user,id).status()).isEqualTo(FAILED);
        assertThat(f.stock()).isEqualTo(3);
        verify(f.payment,never()).closeOrder(anyString());
    }

    @Test void expiredOrdersAreNotSelectable() {
        // 让列表查询与最终快照都面对过期业务数据，确保不会靠延长动作有效期绕过付款截止点。
        f.db.jdbc.update("UPDATE order_info SET payment_expires_at=? WHERE pay_order_id=?",
                new java.util.Date(System.currentTimeMillis()-1000), pay.getPayOrderId());
        assertThat(orders.cancelCandidates(f.user,null)).isEmpty();
        assertThat(LocalCancellationExecutor.snapshot(f.user,pay.getPayOrderId(),
                orders.cancellationGroup(pay.getPayOrderId(),false))).isNull();
    }

    @Test void changedPaymentGroupInvalidatesCard() {
        String id = prepare();
        // 只在合成数据上模拟主订单改组，验证用户看到的范围不能在确认后缩水。
        f.db.jdbc.update("UPDATE order_info SET pay_order_id=? WHERE order_id=?", f.suffix, f.orderId(pay.getPayOrderId()));
        assertThat(actions.confirm(f.user,id).status()).isEqualTo(FAILED);
        verify(f.payment,never()).closeOrder(anyString());
    }

    @Test void paymentAfterPrecheckStillBlockedByOrderLock() {
        // 刻意分开两个时刻：提案允许校验已通过，真正进入关单事务前支付回调刚好到账。
        String id = prepare();
        var executor = new LocalCancellationExecutor(orders,f.service);
        var snapshot = actions.get(f.user,id).snapshot();
        assertThat(executor.allowed(f.user,pay.getPayOrderId(),snapshot)).isTrue();
        f.db.jdbc.update("UPDATE ai_action_request SET status='EXECUTING',version=1 WHERE action_id=?",id);
        var action = f.session.getMapper(AiActionMapper.class).lock(f.user,id);
        var paid = new PayOrderNotifyDTO(pay.getPayOrderId(),"RACE_PAID");
        paid.setAmount(pay.getAmount());
        f.service.payOrderSuccess(paid);
        assertThat(executor.execute(action,snapshot).status()).isEqualTo(FAILED);
        assertThat(orders.cancellationGroup(pay.getPayOrderId(),false)).extracting(OrderInfo::getOrderStatus).containsExactly(1,1);
        assertThat(f.stock()).isEqualTo(3);
        verify(f.payment,never()).closeOrder(anyString());
    }

    @Test void timeoutRecoveredWithoutReissuingAction() {
        String id = prepare();
        when(f.payment.closeOrder(pay.getPayOrderId())).thenReturn(PaymentCloseResult.UNKNOWN, PaymentCloseResult.CLOSED);
        assertThat(actions.confirm(f.user,id).status()).isEqualTo(UNKNOWN);
        assertThat(actions.confirm(f.user,id).status()).isEqualTo(UNKNOWN);
        assertThat(f.stock()).isEqualTo(3);
        verify(f.payment,times(1)).closeOrder(pay.getPayOrderId());
        // 由原业务服务推进同一笔取消。动作恢复任务只能查证，不能第二次创建关单业务。
        // 将本轮合成支付组排到隔离库积压队列最前面，验证真正的定时扫描入口。
        f.db.jdbc.update("UPDATE order_info SET payment_close_check_at='2001-01-01 00:00:00' WHERE pay_order_id=?",pay.getPayOrderId());
        f.service.reconcilePaymentClosures();
        f.db.jdbc.update("UPDATE ai_action_request SET next_check_at=UTC_TIMESTAMP(6) WHERE action_id=?",id);
        actions.recoverDue();
        assertThat(actions.get(f.user,id).status()).isEqualTo(SUCCEEDED);
        assertThat(f.stock()).isEqualTo(5);
        verify(f.payment,times(2)).closeOrder(pay.getPayOrderId());
    }
}
