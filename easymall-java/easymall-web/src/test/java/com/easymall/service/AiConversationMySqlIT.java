package com.easymall.service;

import com.easymall.commonent.RedisComponent;
import com.easymall.component.ChatComponent;
import com.easymall.component.shopping.ShoppingRequirement;
import com.easymall.component.shopping.ShoppingSessionState;
import com.easymall.configuration.AiExecutionProperties;
import com.easymall.entity.enums.AgentMessageStatusEnum;
import com.easymall.entity.po.AgentMessage;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AgentMessageMapper;
import com.easymall.mappers.AiConversationMapper;
import com.easymall.service.Impl.AgentMessageServiceImpl;
import com.easymall.websocket.message.MessageHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 使用隔离 MySQL 验证真实事务下的迁移、会话归属、幂等受理和占用回收。 */
@EnabledIfSystemProperty(named = "ai.mysql.integration", matches = "true")
class AiConversationMySqlIT {
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @Test
    void migratesHistoryAndSerializesAcceptanceAndSlotRelease() throws Exception {
        Path env = Path.of(System.getProperty("ai.mysql.env-file", "")).toAbsolutePath().normalize();
        if (!env.toString().replace('\\', '/').endsWith("/runtime/phase0/baseline.env")) {
            throw new IllegalArgumentException("Expected the isolated baseline configuration");
        }
        String password = Files.readAllLines(env, StandardCharsets.UTF_8).stream()
                .filter(line -> line.startsWith("BASELINE_DB_PASSWORD="))
                .map(line -> line.substring("BASELINE_DB_PASSWORD=".length()).strip()).findFirst().orElseThrow();
        var dataSource = new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:13306/easymall_test?connectTimeout=2000&socketTimeout=10000",
                "baseline", password);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("easymall_test");

        Path migrations = env.getParent().getParent().getParent().resolve("easymall-java/db/migration");
        String legacyOwner = owner();
        boolean needsMigration = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'ai_conversation'
                """, Integer.class) == 0;
        // 首次运行时放入尚未归入会话的样本，再执行迁移，便于核对旧记录是否保留。
        if (needsMigration) {
            if (jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = DATABASE() AND table_name = 'agent_message' AND column_name = 'trace_id'
                    """, Integer.class) == 0) {
                apply(dataSource, migrations.resolve("V20261124_01__agent_message_execution.sql"));
            }
            jdbc.update("""
                    INSERT INTO agent_message(user_id, user_message, assistant_message, status, send_time)
                    VALUES (?, '旧问题', '旧回答', 2, NOW()), (?, '未完成的旧问题', NULL, 1, NOW())
                    """, legacyOwner, legacyOwner);
            int countBefore = jdbc.queryForObject("SELECT COUNT(*) FROM agent_message", Integer.class);
            apply(dataSource, migrations.resolve("V20261125_01__ai_conversation.sql"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_message", Integer.class)).isEqualTo(countBefore);
        }
        if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'agent_message'
                  AND index_name = 'idx_agent_message_execution_deadline'
                """, Integer.class) == 0) {
            apply(dataSource, migrations.resolve("V20261129_01__ai_execution_recovery_index.sql"));
        }
        // 只在确认的隔离测试库应用步骤 20 脚本。之后用真正的 Mapper 校验 JSON 往返及终态并发边界。
        if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'ai_conversation' AND column_name = 'shopping_state'
                """, Integer.class) == 0) {
            apply(dataSource, migrations.resolve("V20261210_01__ai_shopping_session_state.sql"));
        }

        try (var context = start(dataSource)) {
            AiConversationService service = context.getBean(AiConversationService.class);
            if (needsMigration) {
                assertThat(service.list(legacyOwner)).singleElement().satisfies(conversation ->
                        assertThat(conversation.getTitle()).isEqualTo("历史会话"));
                assertThat(service.history(legacyOwner, null, 1, null).getList())
                        .extracting(AgentMessage::getStatus).containsExactly(4, 2);
                assertThat(service.history(legacyOwner, null, 1, null).getList().getLast().getAssistantMessage())
                        .isEqualTo("旧回答");
            }
            String compatibilityOwner = owner();
            assertThat(service.history(compatibilityOwner, null, 1, null).getList()).isEmpty();
            AgentMessage legacySend = service.accept(compatibilityOwner, null, null, "旧版来信", TIMEOUT).message();
            assertThat(service.history(compatibilityOwner, null, 1, null).getList())
                    .extracting(AgentMessage::getMessageId).containsExactly(legacySend.getMessageId());
            assertThat(service.cancel(compatibilityOwner, null, legacySend.getMessageId()).cancelled()).isTrue();

            String owner = owner();
            String foreign = owner();
            String a = service.create(owner, "会话 A").getConversationId();
            String b = service.create(owner, "会话 B").getConversationId();
            String key = UUID.randomUUID().toString();

            // 等两个线程都就绪后同时提交相同请求，检查它们是否得到同一消息 ID 和唯一的执行权。
            var ready = new CountDownLatch(2);
            Callable<AiConversationService.Acceptance> submit = () -> {
                ready.countDown();
                ready.await();
                return service.accept(owner, a, key, "同一次发送", TIMEOUT);
            };
            AgentMessage first;
            try (var pool = Executors.newFixedThreadPool(2)) {
                var left = pool.submit(submit);
                var right = pool.submit(submit);
                var results = List.of(left.get(), right.get());
                assertThat(results).extracting(AiConversationService.Acceptance::startExecution)
                        .containsExactlyInAnyOrder(true, false);
                first = results.getFirst().message();
                assertThat(results.getLast().message().getMessageId()).isEqualTo(first.getMessageId());
            }
            assertThatThrownBy(() -> service.accept(owner, a, key, "不同正文", TIMEOUT))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.accept(owner, a, UUID.randomUUID().toString(), "繁忙", TIMEOUT))
                    .isInstanceOf(BusinessException.class);
            assertThat(service.accept(owner, b, key, "允许相同 ID 用于另一会话", TIMEOUT).startExecution()).isTrue();
            assertThat(service.history(owner, a, 1, null).getList())
                    .extracting(AgentMessage::getMessageId).containsExactly(first.getMessageId());

            assertThat(service.list(foreign)).isEmpty();
            assertThatThrownBy(() -> service.history(foreign, a, 1, null)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.archive(foreign, a)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.accept(foreign, a, key, "跨用户", TIMEOUT)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.read(foreign, first.getMessageId())).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.cancel(foreign, a, first.getMessageId())).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.cancel(owner, b, first.getMessageId())).isInstanceOf(BusinessException.class);
            assertThat(service.cancel(owner, a, first.getMessageId()).cancelled()).isTrue();

            // 用即时过期的截止时间模拟进程中断后的遗留占用，再验证迟到的结果无法清掉新消息。
            AgentMessage expired = service.accept(owner, a, UUID.randomUUID().toString(),
                    "模拟进程中断", Duration.ZERO).message();
            AgentMessage latest = service.accept(owner, a, UUID.randomUUID().toString(), "恢复后发送", TIMEOUT).message();
            assertThat(service.read(owner, expired.getMessageId()).getStatus()).isEqualTo(4);
            assertThat(service.finish(first, AgentMessageStatusEnum.COMPLETE, null, "迟到回答", null, null)).isFalse();
            assertThat(service.list(owner)).filteredOn(conversation -> a.equals(conversation.getConversationId()))
                    .singleElement().satisfies(conversation -> assertThat(conversation.getActiveMessageId())
                            .isEqualTo(latest.getMessageId()));
            var requirement = ShoppingRequirement.forCategory("女装");
            var state = new ShoppingSessionState(ShoppingSessionState.VERSION,
                    ShoppingSessionState.Query.of(requirement, null, "女装"),
                    new ShoppingSessionState.CandidateList(latest.getMessageId(),
                            List.of(new ShoppingSessionState.SkuReference("CLOTH", "M"),
                                    new ShoppingSessionState.SkuReference("CLOTH", "XL"))), null, null);
            assertThat(service.loadShoppingState(latest)).isNull();
            assertThat(service.finish(latest, AgentMessageStatusEnum.COMPLETE, "product_search", "[]", null, null, state)).isTrue();
            assertThat(service.read(owner, latest.getMessageId()).getCompletedAt()).isNotNull();
            AgentMessage followUp = service.accept(owner, a, UUID.randomUUID().toString(), "第二款", TIMEOUT).message();
            assertThat(service.loadShoppingState(followUp)).isEqualTo(state);
            var selected = state.select(state.latest().positions().getLast());
            assertThat(service.finish(latest, AgentMessageStatusEnum.COMPLETE, "product_search", "[]", null, null, selected)).isFalse();
            assertThat(service.loadShoppingState(followUp)).isEqualTo(state);
            assertThat(service.finish(followUp, AgentMessageStatusEnum.FAILED, null, "故障", null, "TEST_FAILURE", selected)).isTrue();
            AgentMessage later = service.accept(owner, a, UUID.randomUUID().toString(), "第二款", TIMEOUT).message();
            assertThat(service.loadShoppingState(later)).isEqualTo(state);
            assertThat(service.cancel(owner, a, later.getMessageId()).cancelled()).isTrue();
            // 换一个会话的真实活动消息，即使用户相同，也读不到会话 A 的购物状态。
            String isolated = service.create(owner, "独立导购").getConversationId();
            AgentMessage other = service.accept(owner, isolated, UUID.randomUUID().toString(), "第二款", TIMEOUT).message();
            assertThat(service.loadShoppingState(other)).isNull();
            service.archive(owner, a);
            assertThat(service.history(owner, a, 1, null).getList()).hasSize(5);
            assertThatThrownBy(() -> service.accept(owner, a, UUID.randomUUID().toString(), "归档后发送", TIMEOUT))
                    .isInstanceOf(BusinessException.class);

            // 单独准备一个会话，先验证满载时的受理事务，再验证重启后的超期恢复。
            String recovery = service.create(owner, "模拟重启恢复").getConversationId();
            assertThatThrownBy(() -> service.accept(owner, recovery, UUID.randomUUID().toString(), "容量已满", TIMEOUT,
                    () -> { throw new BusinessException("购物助手暂时繁忙"); })).isInstanceOf(BusinessException.class);
            assertThat(service.history(owner, recovery, 1, null).getList()).isEmpty();
            String recoverKey = UUID.randomUUID().toString();
            AgentMessage waiting = service.accept(owner, recovery, recoverKey, "超期前已受理", Duration.ZERO).message();
            assertThat(service.isExecutionActive(waiting)).isTrue();
            // 直接触发恢复任务，前置校验通过 JDBC 读取，避免 GET 或历史查询触发被动回收。
            assertThat(jdbc.queryForObject("SELECT status FROM agent_message WHERE message_id = ?", Integer.class,
                    waiting.getMessageId())).isEqualTo(1);
            var limits = new AiExecutionProperties();
            var transport = mock(MessageHandler.class);
            // 使用空注册表模拟重启，数据库中的消息和截止时间仍可供恢复任务读取。
            var recoveryJob = new AiExecutionService(service, mock(ChatComponent.class), mock(RedisComponent.class),
                    transport, new AiTaskRegistry(limits), limits);
            recoveryJob.recoverExpiredMessages();
            recoveryJob.recoverExpiredMessages();
            assertThat(service.isExecutionActive(waiting)).isFalse();
            AgentMessage recovered = service.read(owner, waiting.getMessageId());
            assertThat(recovered.getStatus()).isEqualTo(4);
            assertThat(recovered.getErrorCode()).isEqualTo("EXECUTION_TIMEOUT");
            assertThat(service.list(owner)).filteredOn(conversation -> recovery.equals(conversation.getConversationId()))
                    .singleElement().satisfies(conversation -> assertThat(conversation.getActiveMessageId()).isNull());
            verify(transport).sendMessage(argThat(event -> waiting.getMessageId().equals(event.getMessageId())
                    && event.getStatus() == 4));
            assertThat(service.accept(owner, recovery, recoverKey, "超期前已受理", TIMEOUT,
                    () -> { throw new AssertionError("重复请求不应重新申请容量"); }).startExecution()).isFalse();
        }
    }

    private static AnnotationConfigApplicationContext start(DriverManagerDataSource dataSource) throws Exception {
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("com/easymall/mappers/AiConversationMapper.xml"),
                new ClassPathResource("com/easymall/mappers/AgentMessageMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        var context = new AnnotationConfigApplicationContext();
        context.register(TxConfig.class, AiConversationService.class, AgentMessageServiceImpl.class);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
        context.registerBean("agentMessageMapper", AgentMessageMapper.class, () -> session.getMapper(AgentMessageMapper.class));
        context.registerBean(AiConversationMapper.class, () -> session.getMapper(AiConversationMapper.class));
        context.refresh();
        return context;
    }

    private static void apply(DriverManagerDataSource dataSource, Path migration) throws Exception {
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new EncodedResource(new FileSystemResource(migration), StandardCharsets.UTF_8));
        }
    }

    private static String owner() {
        return "AI14" + UUID.randomUUID().toString().substring(0, 6);
    }

    @Configuration
    @EnableTransactionManagement
    static class TxConfig {}
}
