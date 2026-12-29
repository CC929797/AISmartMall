package com.easymall.task;

import com.easymall.action.*;
import com.easymall.exception.BusinessException;
import com.easymall.mappers.AiActionMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.easymall.action.AiActionStatus.*;
import static org.assertj.core.api.Assertions.*;

/** 真实 MySQL、MyBatis 和独立事务，仅业务执行器为替身。沿用固定隔离库，不读写商城订单。 */
@EnabledIfSystemProperty(named = "task.mysql.integration", matches = "true")
@Timeout(40)
class AiActionMySqlIT {
    private TaskMySqlFixture db;
    private AiActionService service;
    private AiActionMapper mapper;
    private final String owner = "T" + UUID.randomUUID().toString().substring(0, 12);
    private final String conversation = UUID.randomUUID().toString();
    private int message;
    private final String trace = UUID.randomUUID().toString();
    private final Probe probe = new Probe();
    private final ActionSnapshot snapshot = new ActionSnapshot("v1", List.of(
            new ActionSnapshot.Item("A1", "A1_1", "测试鱼竿", "3.6米", 1, new BigDecimal("18.16"))),
            "CNY", null, null, null);

    /** 模拟业务已受理但响应丢失。按原请求号查证时返回确定结果，不调用支付渠道。 */
    private static class Probe implements ActionExecutor {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean allowed = true;
        volatile boolean timeout;
        volatile boolean interrupted;
        volatile String accepted;
        public AiActionType type() { return AiActionType.CANCEL_ORDER; }
        public String toolName() { return "TEST_ONLY"; }
        public boolean allowed(String user, String target, ActionSnapshot data) { return allowed; }
        public Outcome execute(AiActionRequest a, ActionSnapshot data) {
            // 仅在测试中模拟进程突然中止，不走普通调用异常的处理分支。
            if (interrupted) throw new SimulatedStop();
            calls.incrementAndGet();
            accepted = a.businessRequestId();
            if (timeout) throw new IllegalStateException("模拟响应丢失");
            return new Outcome(SUCCEEDED, "B1");
        }
        public Outcome lookup(AiActionRequest a) {
            return a.businessRequestId().equals(accepted) ? new Outcome(SUCCEEDED, "B1") : new Outcome(UNKNOWN, null);
        }
    }

    private static final class SimulatedStop extends Error {}

    @BeforeEach void open() throws Exception {
        db = new TaskMySqlFixture();
        // 仅首次在隔离库执行交付的原始迁移，重复运行保留审计证据。
        if (db.jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema=database() AND table_name='ai_action_request'", Integer.class) == 0) {
            var sql = db.envFile.getParent().getParent().getParent()
                    .resolve("easymall-java/db/migration/V20261223_01__ai_action_request.sql");
            try (var conn = db.dataSource.getConnection()) {
                ScriptUtils.executeSqlScript(conn, new FileSystemResource(sql));
            }
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(db.dataSource);
        factory.setMapperLocations(new ClassPathResource("com/easymall/mappers/AiActionMapper.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(AiActionMapper.class);
        service = workflow();
        db.jdbc.update("INSERT INTO agent_message(user_id,conversation_id,trace_id,send_time,user_message) VALUES(?,?,?,NOW(),'动作流程测试')", owner, conversation, trace);
        message = db.jdbc.queryForObject("SELECT message_id FROM agent_message WHERE conversation_id=?", Integer.class, conversation);
    }

    private AiActionService workflow() {
        return new AiActionService(mapper, new DataSourceTransactionManager(db.dataSource), List.of(probe), Duration.ofMinutes(5));
    }

    @AfterEach void close() {
        if (db != null) db.close();
    }

    private String proposal() {
        return service.create(owner, conversation, message, probe.type(), "A1", snapshot).actionId();
    }

    @Test void traceLookupIsBoundToTheOriginalMessageOwner() {
        assertThat(mapper.traceId(owner, message)).isEqualTo(trace);
        assertThat(mapper.traceId("other", message)).isNull();
    }

    @Test void retriesAndOtherUsersCannotReplaceOrExecuteProposal() {
        String id = proposal();
        assertThat(proposal()).isEqualTo(id);
        assertThatThrownBy(() -> service.create(owner, conversation, message, probe.type(), "A2", snapshot))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.create("other", conversation, message, probe.type(), "A1", snapshot))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.get("other", id)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.cancel("other", id)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.confirm("other", id)).isInstanceOf(BusinessException.class);
        assertThat(service.get(owner, id).snapshot()).isEqualTo(snapshot);
        assertThat(service.cancel(owner, id).status()).isEqualTo(CANCELLED);
        assertThat(service.confirm(owner, id).status()).isEqualTo(CANCELLED);
        assertThat(probe.calls.get()).isZero();
    }

    @Test void expiredCardCannotExecuteEvenBeforeSchedulerRuns() {
        String id = proposal();
        db.jdbc.update("UPDATE ai_action_request SET expires_at=UTC_TIMESTAMP(6) WHERE action_id=?", id);
        assertThat(service.confirm(owner, id).status()).isEqualTo(EXPIRED);
        assertThat(probe.calls.get()).isZero();
    }

    @Test void changedFactsInvalidateOriginalCard() {
        String id = proposal();
        probe.allowed = false;
        assertThat(service.confirm(owner, id).status()).isEqualTo(FAILED);
        assertThat(probe.calls.get()).isZero();
    }

    @Test void changedAmountIsNotDisplayedOrExecuted() {
        String id = proposal();
        db.jdbc.update("UPDATE ai_action_request SET parameters_snapshot=REPLACE(parameters_snapshot,'18.16','99.99') WHERE action_id=?", id);
        assertThat(service.get(owner, id).snapshot()).isNull();
        assertThat(service.confirm(owner, id).status()).isEqualTo(FAILED);
        assertThat(probe.calls.get()).isZero();
    }

    /** 八个独立线程同时请求，失败的竞争者只能看到执行中或已完成的结果。 */
    @Test void concurrentConfirmOnlyExecutesOnce() throws Exception {
        String id = proposal();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var gate = new CyclicBarrier(8);
            var results = java.util.stream.IntStream.range(0,8).mapToObj(i -> pool.submit(() -> {
                gate.await();
                return service.confirm(owner, id).status();
            })).toList();
            for (var future : results) assertThat(future.get()).isIn(EXECUTING, SUCCEEDED);
        }
        assertThat(service.confirm(owner, id).status()).isEqualTo(SUCCEEDED);
        assertThat(probe.calls.get()).isOne();
        assertThat(db.jdbc.queryForList("SELECT to_status FROM ai_action_audit WHERE action_id=? ORDER BY version",
                String.class, id)).containsExactly("PENDING_CONFIRMATION", "EXECUTING", "SUCCEEDED");
    }

    @Test void cancelAndConfirmHaveOneWinner() throws Exception {
        String id = proposal();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CyclicBarrier(2);
            var yes = pool.submit(() -> { gate.await(); return service.confirm(owner, id); });
            var no = pool.submit(() -> { gate.await(); return service.cancel(owner, id); });
            yes.get();
            no.get();
        }
        var end = service.get(owner, id).status();
        assertThat(end).isIn(CANCELLED, SUCCEEDED);
        assertThat(probe.calls.get()).isEqualTo(end == CANCELLED ? 0 : 1);
    }

    @Test void responseLostThenRecoveredByOriginalRequest() {
        String id = proposal();
        probe.timeout = true;
        assertThat(service.confirm(owner, id).status()).isEqualTo(UNKNOWN);
        assertThat(service.confirm(owner, id).status()).isEqualTo(UNKNOWN);
        db.jdbc.update("UPDATE ai_action_request SET next_check_at=UTC_TIMESTAMP(6) WHERE action_id=?", id);
        // 新建服务对象模拟工作流实例更换，执行器保留模拟业务台账。
        workflow().recoverDue();
        assertThat(service.get(owner, id).status()).isEqualTo(SUCCEEDED);
        assertThat(probe.calls.get()).isOne();
    }

    @Test void crashAfterClaimNeverTriggersBlindExecution() {
        String id = proposal();
        // 构造进程在领取执行权后立即退出的持久化现场：尚无任何业务侧受理证据。
        probe.interrupted = true;
        assertThatThrownBy(() -> service.confirm(owner, id)).isInstanceOf(SimulatedStop.class);
        assertThat(service.get(owner, id).status()).isEqualTo(EXECUTING);
        db.jdbc.update("UPDATE ai_action_request SET next_check_at=UTC_TIMESTAMP(6) WHERE action_id=?", id);
        workflow().recoverDue();
        assertThat(service.confirm(owner, id).status()).isEqualTo(UNKNOWN);
        assertThat(probe.calls.get()).isZero();
        // 保留原请求号及待查证状态，避免下一轮测试误认它为已完成的真实业务。
        assertThat(db.jdbc.queryForObject("SELECT next_check_at > UTC_TIMESTAMP(6) FROM ai_action_request WHERE action_id=?",
                Boolean.class, id)).isTrue();
    }

    @Test void auditFailureRollsBackClaimBeforeAnyBusinessCall() {
        String id = proposal();
        // 用同版本的合成审计制造唯一键冲突，检验审计与执行权是同一事务。
        db.jdbc.update("UPDATE ai_action_audit SET version=1 WHERE action_id=?", id);
        assertThatThrownBy(() -> service.confirm(owner, id)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(service.get(owner, id).status()).isEqualTo(PENDING_CONFIRMATION);
        assertThat(probe.calls.get()).isZero();
        db.jdbc.update("UPDATE ai_action_audit SET version=0 WHERE action_id=?", id);
        service.cancel(owner, id);
    }

    @Test void allNewTablesAndColumnsHaveComments() {
        // 在实际迁移后的元数据中核对两个表及每个字段，避免仅检查 SQL 文本。
        String filter = " WHERE table_schema=DATABASE() AND table_name IN ('ai_action_request','ai_action_audit')";
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM information_schema.tables" + filter
                + " AND table_comment<>''", Integer.class)).isEqualTo(2);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM information_schema.columns" + filter
                + " AND column_comment=''", Integer.class)).isZero();
    }
}
