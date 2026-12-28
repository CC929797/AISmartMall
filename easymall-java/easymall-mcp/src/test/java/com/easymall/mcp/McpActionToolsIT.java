package com.easymall.mcp;

import com.easymall.action.*;
import com.easymall.config.McpServiceAuthenticationFilter;
import com.easymall.entity.enums.OrderStatusEnum;
import com.easymall.entity.po.OrderInfo;
import com.easymall.entity.po.OrderItem;
import com.easymall.entity.query.OrderInfoQuery;
import com.easymall.mappers.AiActionMapper;
import com.easymall.mappers.OrderInfoMapper;
import com.easymall.service.McpReadService;
import com.easymall.service.OrderInfoService;
import com.easymall.service.OrderCommentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.WebFluxStreamableServerTransportProvider;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import com.easymall.mappers.RefundRequestMapper;
import com.easymall.refund.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.mcp.server.autoconfigure.McpServerStreamableHttpWebFluxAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerObjectMapperAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.http.server.HttpServer;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static com.easymall.action.AiActionStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * 使用真实动作表结构、Mapper、Redis、两个 JVM 和 Spring AI 的 Streamable HTTP 服务。
 * 替换订单数据及两种业务服务，避免触发外部支付。真实业务事务由 LocalCancellationMySqlIT 和 RefundMySqlIT 验证。
 */
@EnabledIfSystemProperty(named = "ai.mcp.business.integration", matches = "true")
class McpActionToolsIT {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final String token = UUID.randomUUID().toString();
    private final OrderInfoService service = mock(OrderInfoService.class);
    @SuppressWarnings("unchecked")
    private final OrderInfoMapper<OrderInfo, OrderInfoQuery> orders = mock(OrderInfoMapper.class);

    private final RefundService refunds = mock(RefundService.class);
    private final RefundRequestMapper requests = mock(RefundRequestMapper.class);

    // 这里验证真实 HTTP、票据与工具调度。评价写入的真实事务由 ReviewMySqlIT 单独覆盖。
    private final OrderCommentService comments = mock(OrderCommentService.class);

    /** 四类写操作丢失回执后只能使用各自的查证票。 */
    @ParameterizedTest @EnumSource(AiActionType.class)
    void committedActionIsLookedUpAfterServerRestart(AiActionType type, @TempDir Path dir) throws Exception {
        boolean refund = type == AiActionType.REFUND;
        boolean receipt = type == AiActionType.CONFIRM_RECEIPT;
        boolean review = type == AiActionType.PRODUCT_REVIEW;
        var address = new RedisStandaloneConfiguration("127.0.0.1", 16379);
        address.setDatabase(13);
        var factory = new LettuceConnectionFactory(address);
        factory.afterPropertiesSet();
        try (var ds = McpReadToolsIT.isolatedDatabase()) {
            // 同一物理连接的临时表遮蔽原表。只给本次测试创建一条消息，恢复扫描不能看到历史动作。
            var db = new JdbcTemplate(ds);
            assertThat(db.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("easymall_test");
            // MySQL 的 LIKE 源表与目标表不能同名，先取不同临时名，再通过 ALTER 让临时表遮蔽原表。
            for (String table : List.of("ai_action_request", "ai_action_audit", "agent_message")) {
                db.execute("CREATE TEMPORARY TABLE probe_" + table + " LIKE " + table);
                db.execute("ALTER TABLE probe_" + table + " RENAME TO " + table);
            }
            String chat = UUID.randomUUID().toString();
            db.update("INSERT INTO agent_message(message_id,user_id,conversation_id,send_time,user_message) VALUES(1,'virtualA',?,NOW(),?)",
                    chat, review ? "评价" : receipt ? "确认收货" : refund ? "我要退款" : "取消");
            var sql = new SqlSessionFactoryBean();
            sql.setDataSource(ds);
            sql.setMapperLocations(new ClassPathResource("com/easymall/mappers/AiActionMapper.xml"),
                    new ClassPathResource("com/easymall/mappers/RefundRequestMapper.xml"),
                    new ClassPathResource("com/easymall/mappers/OrderInfoMapper.xml"));
            var session = new SqlSessionTemplate(Objects.requireNonNull(sql.getObject()));
            var mapper = session.getMapper(AiActionMapper.class);
            var order = pendingOrder();
            when(orders.cancellationGroup("P1", false)).thenReturn(List.of(order));
            when(service.cancelConfirmed(any(), any())).thenAnswer(invocation -> {
                // 以真实条件更新留下业务绑定，模拟订单模块已提交。禁止测试通过直接设置动作终态。
                AiActionRequest current = invocation.getArgument(0);
                assertThat(session.getMapper(OrderInfoMapper.class).bindCancellation(current)).isOne();
                order.setOrderStatus(OrderStatusEnum.CANCELLED.getStatus());
                return OrderStatusEnum.CANCELLED;
            });
            // 模拟业务已经受理，但业务编号仍通过生产 Mapper 有条件地写入实际动作表。
            var line = new RefundLine("A1", "A1_1", "合成商品", "规格一", 1, BigDecimal.TEN, "a".repeat(64));
            when(requests.refundableLines("virtualA", null, line.orderItemId(), false)).thenReturn(List.of(line));
            when(refunds.applyConfirmed(any(), any())).thenAnswer(invocation -> {
                AiActionRequest current = invocation.getArgument(0);
                assertThat(session.getMapper(RefundRequestMapper.class).bindAction(current, "R1")).isOne();
                var row = new RefundRequest("R1", current.ownerId(), current.businessRequestId(), line.orderId(),
                        line.orderItemId(), "P1", "alipay_pc", "R1", line.amount(), RefundStatus.SUCCESS, 0);
                when(requests.findByRequest(current.ownerId(), current.businessRequestId())).thenReturn(row);
                return row.view();
            });
            // 此处替换订单服务，收货绑定仍由执行器在真实临时表的事务中写入，恢复不能再次调用 confirmOrder。
            var manager = new DataSourceTransactionManager(ds);
            var lines = List.of(new ActionSnapshot.Item("A1", "A1_1", "测试商品", "规格一", 1, BigDecimal.TEN, "a".repeat(64)));
            when(orders.receiptLines("virtualA", "A1")).thenReturn(lines);
            when(orders.selectOrderForUpdate("A1")).thenReturn(order);
            when(orders.reviewLines("virtualA", "A1", "A1_1", null)).thenReturn(lines);
            var calls = new ArrayList<McpActionCall.Operation>();
            McpActionExecutor.Client client = (action, call) -> {
                calls.add(call.operation());
                try {
                    json.writeValue(dir.resolve("action.json").toFile(), action);
                    runServer(dir, mapper, new StringRedisTemplate(factory), call.operation(), manager);
                    var reply = json.readValue(dir.resolve(call.operation() + ".json").toFile(), McpActionCall.Reply.class);
                    assertThat(reply).isEqualTo(new McpActionCall.Reply(action.actionId(), action.businessRequestId(),
                            call.operation(), SUCCEEDED));
                    if (call.operation().lookup()) return reply;
                } catch (Exception error) {
                    throw new AssertionError("跨进程调用失败", error);
                }
                // 明确在取得有效响应后注入丢包，让工作流无法保存第一次结果。
                throw new IllegalStateException("模拟已提交但回执丢失");
            };
            var executor = review ? McpActionExecutor.review(orders, client)
                    : receipt ? McpActionExecutor.receipt(orders, client)
                    : refund ? McpActionExecutor.refund(requests, client) : new McpActionExecutor(orders, client);
            var actions = new AiActionService(mapper, manager, List.of(executor), Duration.ofMinutes(5));
            var snapshot = review ? LocalReviewExecutor.snapshot(lines.getFirst(), "手感不错", 4)
                    : receipt ? LocalReceiptExecutor.snapshot(lines)
                    : refund ? line.snapshot() : LocalCancellationExecutor.snapshot("virtualA", "P1", List.of(order));
            var target = receipt ? "A1" : (refund || review) ? line.orderItemId() : "P1";
            var id = actions.create("virtualA", chat, 1, executor.type(), target, snapshot).actionId();
            assertThat(actions.confirm("virtualA", id).status()).isEqualTo(UNKNOWN);
            assertThat(actions.confirm("virtualA", id).status()).isEqualTo(UNKNOWN);
            // 服务端和 Web 工作流均重新创建，只允许通过新会话和查证票取得原结果。
            db.update("UPDATE ai_action_request SET next_check_at=UTC_TIMESTAMP(6) WHERE action_id=?", id);
            var restarted = new AiActionService(mapper, manager, List.of(executor), Duration.ofMinutes(5));
            restarted.recoverDue();
            assertThat(restarted.get("virtualA", id).status()).isEqualTo(SUCCEEDED);
            if (review) {
                // 丢包、重复点击、重启查证后，原文与星级只交给业务服务一次。
                assertThat(calls).containsExactly(McpActionCall.Operation.REVIEW, McpActionCall.Operation.REVIEW_LOOKUP);
                verify(comments).postItemComment("virtualA", "A1", "A1_1", "手感不错", 4);
                verifyNoInteractions(service, refunds);
            } else if (receipt) {
                assertThat(calls).containsExactly(McpActionCall.Operation.RECEIPT, McpActionCall.Operation.RECEIPT_LOOKUP);
                verify(service).confirmOrder("virtualA", "A1");
                verifyNoInteractions(refunds);
            } else if (refund) {
                assertThat(calls).containsExactly(McpActionCall.Operation.REFUND, McpActionCall.Operation.REFUND_LOOKUP);
                verify(refunds).applyConfirmed(any(), eq(snapshot));
                verifyNoInteractions(service);
            } else {
                assertThat(calls).containsExactly(McpActionCall.Operation.CANCEL, McpActionCall.Operation.LOOKUP);
                verify(service).cancelConfirmed(any(), eq(snapshot));
                verifyNoInteractions(refunds);
            }
        } finally {
            factory.destroy();
        }
    }

    /** 每次启动独立的 Spring 上下文和 HTTP 监听，关闭后不保留旧 SDK 会话。 */
    private void runServer(Path dir, AiActionMapper mapper, StringRedisTemplate redis, McpActionCall.Operation op,
                           DataSourceTransactionManager manager) {
        boolean review = op.type() == AiActionType.PRODUCT_REVIEW;
        boolean receipt = op.type() == AiActionType.CONFIRM_RECEIPT;
        boolean refund = receipt || op.type() == AiActionType.REFUND;
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(McpServerObjectMapperAutoConfiguration.class,
                        McpServerStreamableHttpWebFluxAutoConfiguration.class, McpServerAutoConfiguration.class))
                .withUserConfiguration(McpTransportConfiguration.class, McpReadTools.class)
                .withBean(StringRedisTemplate.class, () -> redis)
                .withBean(AiActionMapper.class, () -> mapper)
                .withBean(DataSourceTransactionManager.class, () -> manager)
                .withBean(OrderInfoMapper.class, () -> orders)
                .withBean(OrderInfoService.class, () -> service)
                .withBean(OrderCommentService.class, () -> comments)
                .withBean(RefundService.class, () -> refunds)
                .withBean(RefundRequestMapper.class, () -> requests)
                .withBean(McpReadService.class, () -> mock(McpReadService.class))
                .withPropertyValues("spring.ai.mcp.server.enabled=true", "spring.ai.mcp.server.type=SYNC",
                        "spring.ai.mcp.server.protocol=STREAMABLE", "spring.ai.mcp.server.streamable-http.mcp-endpoint=/mcp",
                        "ai.action.enabled=true", "ai.action.cancel-order-enabled=true", "ai.action.executor=mcp",
                        "ai.action.refund-enabled=" + refund, "ai.action.confirm-receipt-enabled=" + receipt,
                        "ai.action.review-enabled=" + review)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(McpActionTools.class);
                    var tools = context.getBean(McpSyncServer.class).listTools();
                    var writes = new ArrayList<>(List.of(McpActionCall.Operation.CANCEL.tool()));
                    if (refund) writes.add(McpActionCall.Operation.REFUND.tool());
                    if (receipt) writes.add(McpActionCall.Operation.RECEIPT.tool());
                    if (review) writes.add(McpActionCall.Operation.REVIEW.tool());
                    assertThat(tools).hasSize(3 + writes.size() * 2);
                    assertThat(tools.stream().filter(tool -> !tool.annotations().readOnlyHint()).map(tool -> tool.name()))
                            .containsExactlyInAnyOrderElementsOf(writes);
                    var transport = context.getBean(WebFluxStreamableServerTransportProvider.class);
                    var handler = WebHttpHandlerBuilder.webHandler(RouterFunctions.toWebHandler(transport.getRouterFunction()))
                            .filter(new McpServiceAuthenticationFilter(token), context.getBean(McpToolAuthorizationFilter.class))
                            .build();
                    var listener = HttpServer.create().host("127.0.0.1").port(0)
                            .handle(new ReactorHttpHandlerAdapter(handler)).bindNow(Duration.ofSeconds(10));
                    try {
                        McpTicketRedisIT.runWebProcess(dir, listener.port(), token, "action-" + op);
                    } finally {
                        listener.disposeNow(Duration.ofSeconds(10));
                    }
                });
    }

    /** 快照校验与正式订单使用相同的单价、数量、到期时间和支付组规则。 */
    private OrderInfo pendingOrder() {
        var item = new OrderItem();
        item.setOrderItemId("I1");
        item.setItemAmount(BigDecimal.TEN);
        item.setBuyCount(1);
        var order = new OrderInfo();
        order.setOrderId("A1");
        order.setUserId("virtualA");
        order.setPayOrderId("P1");
        order.setAmount(BigDecimal.TEN);
        order.setOrderStatus(OrderStatusEnum.WAIT_PAYMENT.getStatus());
        order.setPaymentExpiresAt(new Date(System.currentTimeMillis() + 300000));
        order.setOrderItemList(List.of(item));
        return order;
    }
}
