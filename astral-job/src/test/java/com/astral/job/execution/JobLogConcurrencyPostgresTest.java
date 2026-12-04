package com.astral.job.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobRunLogMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Real PostgreSQL transactions and inserts; the sole timing seam pauses between admission snapshot and SQL. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
class JobLogConcurrencyPostgresTest {
    @Test
    void twoIndividuallyFastInsertsOverTheBatchBudgetRollbackBothLogsAndSequences() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // Warm actual Mapper metadata and database paths before measuring the SQL batch budget.
            fixture.buffer.offer(fixture.lease, false, "WARM_DETAIL", "INFO", Map.of());
            fixture.buffer.flush();
            assertEquals(1L, fixture.countLogs("WARM_DETAIL"));
            fixture.jdbc.update("DELETE FROM job_run_log WHERE execution_id=1");
            fixture.jdbc.update("UPDATE job_execution SET next_log_seq=0,log_last_committed_at=NULL WHERE id=1");
            fixture.jdbc.execute("""
                    CREATE FUNCTION delay_budget_details() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.event_code='BUDGET_FIRST' THEN PERFORM pg_sleep(0.4);
                        ELSIF NEW.event_code='BUDGET_SECOND' THEN PERFORM pg_sleep(0.3);
                        END IF;
                        RETURN NEW;
                    END $$
                    """);
            fixture.jdbc.execute(
                    "CREATE TRIGGER delay_budget_details BEFORE INSERT ON job_run_log FOR EACH ROW EXECUTE FUNCTION delay_budget_details()");
            try {
                fixture.buffer.offer(fixture.lease, false, "BUDGET_FIRST", "INFO", Map.of("position", 1));
                fixture.buffer.offer(fixture.lease, false, "BUDGET_SECOND", "INFO", Map.of("position", 2));
                fixture.buffer.flush();
                assertEquals(
                        0L,
                        fixture.jdbc.queryForObject(
                                "SELECT COUNT(*) FROM job_run_log WHERE execution_id=1", Long.class),
                        "An over-budget final INSERT must roll back the entire batch");
                assertEquals(
                        0L,
                        fixture.jdbc.queryForObject("SELECT next_log_seq FROM job_execution WHERE id=1", Long.class),
                        "Cursor allocation must roll back with both INSERTs");
                assertThrows(TransientDataAccessResourceException.class, fixture.buffer::ensureAvailable);
            } finally {
                fixture.jdbc.execute("DROP TRIGGER delay_budget_details ON job_run_log");
            }
            fixture.buffer.flush();
            fixture.buffer.ensureAvailable();
            assertEquals(1L, fixture.countLogs("BUDGET_FIRST"));
            assertEquals(1L, fixture.countLogs("BUDGET_SECOND"));
            assertEquals(
                    2L, fixture.jdbc.queryForObject("SELECT next_log_seq FROM job_execution WHERE id=1", Long.class));
        }
    }

    @Test
    void terminalSnapshotSealsAdmissionAndFlushesAlreadyAcceptedDetailBeforeClosed() throws Exception {
        try (Fixture fixture = new Fixture();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.buffer.offer(fixture.lease, false, "ACCEPTED_BEFORE_SEAL", "INFO", Map.of());
            CountDownLatch snapshotTaken = new CountDownLatch(1), allowPersist = new CountDownLatch(1);
            AtomicBoolean first = new AtomicBoolean(true);
            fixture.buffer.beforePersist = () -> {
                if (first.compareAndSet(true, false)) {
                    snapshotTaken.countDown();
                    await(allowPersist);
                }
            };
            fixture.transaction.executeWithoutResult(status -> {
                fixture.jdbc.update(
                        "UPDATE job_execution SET state='SUCCEEDED',finished_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=1");
                fixture.jdbc.update(
                        "UPDATE job_attempt SET state='SUCCEEDED',finished_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=2");
            });
            fixture.buffer.terminal(1);
            // A second real PG connection owns the row while the flusher has selected its closing snapshot.
            // Release the row before letting SQL start; no lock-timeout sleep drives the interleaving.
            try (Connection locker = fixture.source.getConnection()) {
                locker.setAutoCommit(false);
                try (Statement statement = locker.createStatement()) {
                    statement
                            .executeQuery("SELECT id FROM job_execution WHERE id=1 FOR UPDATE")
                            .close();
                }
                var flush = workers.submit(fixture.buffer::flush);
                try {
                    assertTrue(
                            snapshotTaken.await(3, TimeUnit.SECONDS),
                            "The real flusher must reach its pre-SQL snapshot seam");
                    assertThrows(
                            RejectedExecutionException.class,
                            () -> fixture.buffer.offer(fixture.lease, false, "LATE_AFTER_SEAL", "INFO", Map.of()),
                            "After the final snapshot seals admission, a producer must receive an explicit rejection");
                } finally {
                    locker.commit();
                    allowPersist.countDown();
                    flush.get(3, TimeUnit.SECONDS);
                }
            } finally {
                fixture.buffer.beforePersist = () -> {};
                allowPersist.countDown();
            }
            fixture.buffer.flush();
            assertEquals(1L, fixture.countLogs("ACCEPTED_BEFORE_SEAL"));
            assertEquals(0L, fixture.countLogs("LATE_AFTER_SEAL"));
            assertEquals(
                    0L, fixture.countLogs("LOG_GAP"), "A valid pre-seal entry must not become a manufactured loss");
            assertEquals(
                    "CLOSED",
                    fixture.jdbc.queryForObject("SELECT log_state FROM job_execution WHERE id=1", String.class));
        }
    }

    @Test
    void successfulSynchronousFallbackMustCommitBeforeTerminalAdmissionCanSeal() throws Exception {
        try (Fixture fixture = new Fixture(1);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.buffer.offer(fixture.lease, false, "QUEUED_BEFORE_FALLBACK", "INFO", Map.of());
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            fixture.buffer.beforePersist = () -> {
                if (Thread.currentThread().getName().equals("successful-log-fallback")) {
                    entered.countDown();
                    await(release);
                }
            };
            var fallback = workers.submit(() -> {
                Thread.currentThread().setName("successful-log-fallback");
                fixture.buffer.offer(fixture.lease, false, "SYNC_WARNING_SUCCESS", "WARN", Map.of());
            });
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                fixture.markTerminal();
                fixture.buffer.terminal(1);
                fixture.buffer.flush();
                assertEquals("OPEN", fixture.logState(), "In-flight synchronous persistence must block final closure");
                assertEquals(1L, fixture.countLogs("QUEUED_BEFORE_FALLBACK"));
                assertEquals(0L, fixture.countLogs("SYNC_WARNING_SUCCESS"));
            } finally {
                release.countDown();
                fallback.get(3, TimeUnit.SECONDS);
                fixture.buffer.beforePersist = () -> {};
            }
            fixture.buffer.flush();
            assertEquals(1L, fixture.countLogs("SYNC_WARNING_SUCCESS"));
            assertEquals(0L, fixture.countLogs("LOG_GAP"));
            assertEquals("CLOSED", fixture.logState());
            assertThrows(
                    RejectedExecutionException.class,
                    () -> fixture.buffer.offer(fixture.lease, false, "AFTER_SUCCESS_CLOSE", "INFO", Map.of()));
        }
    }

    @Test
    void failingSynchronousFallbackMustPublishLossBeforeTerminalAdmissionCanSeal() throws Exception {
        try (Fixture fixture = new Fixture(1);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.jdbc.execute(
                    "CREATE FUNCTION reject_fallback_warning() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.event_code='SYNC_WARNING_FAILURE' THEN RAISE EXCEPTION 'fixture warning rejected'; END IF; RETURN NEW; END $$");
            fixture.jdbc.execute(
                    "CREATE TRIGGER reject_fallback_warning BEFORE INSERT ON job_run_log FOR EACH ROW EXECUTE FUNCTION reject_fallback_warning()");
            fixture.buffer.offer(fixture.lease, false, "QUEUED_BEFORE_FAILURE", "INFO", Map.of());
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            fixture.buffer.beforePersist = () -> {
                if (Thread.currentThread().getName().equals("failing-log-fallback")) {
                    entered.countDown();
                    await(release);
                }
            };
            var fallback = workers.submit(() -> {
                Thread.currentThread().setName("failing-log-fallback");
                assertThrows(
                        org.springframework.dao.DataAccessException.class,
                        () -> fixture.buffer.offer(fixture.lease, false, "SYNC_WARNING_FAILURE", "WARN", Map.of()));
            });
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                fixture.markTerminal();
                fixture.buffer.terminal(1);
                fixture.buffer.flush();
                assertEquals(
                        "OPEN",
                        fixture.logState(),
                        "Closure must wait while the warning outcome and loss accounting are unresolved");
                assertEquals(0L, fixture.countLogs("LOG_DROPPED"));
            } finally {
                release.countDown();
                fallback.get(3, TimeUnit.SECONDS);
                fixture.buffer.beforePersist = () -> {};
                fixture.jdbc.execute("DROP TRIGGER reject_fallback_warning ON job_run_log");
            }
            assertThrows(TransientDataAccessResourceException.class, fixture.buffer::ensureAvailable);
            fixture.buffer.flush();
            fixture.buffer.ensureAvailable();
            assertEquals(1L, fixture.countLogs("QUEUED_BEFORE_FAILURE"));
            assertEquals(0L, fixture.countLogs("SYNC_WARNING_FAILURE"));
            assertEquals(1L, fixture.countLogs("LOG_DROPPED"));
            assertEquals(
                    1,
                    JsonMapper.builder()
                            .build()
                            .readTree(fixture.jdbc.queryForObject(
                                    "SELECT detail_json FROM job_run_log WHERE execution_id=1 AND event_code='LOG_DROPPED'",
                                    String.class))
                            .path("droppedCount")
                            .asInt());
            assertEquals(
                    "INCOMPLETE",
                    fixture.logState(),
                    "The failed warning must remain evidenced when closure completes");
            assertThrows(
                    RejectedExecutionException.class,
                    () -> fixture.buffer.offer(fixture.lease, false, "AFTER_LOSS_CLOSE", "INFO", Map.of()));
        }
    }

    @Test
    void failedClosingTransactionKeepsAdmissionSealedThroughoutItsRetry() throws Exception {
        try (Fixture fixture = new Fixture();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.buffer.offer(fixture.lease, false, "DETAIL_BEFORE_CLOSE_FAILURE", "INFO", Map.of());
            fixture.jdbc.execute(
                    "CREATE FUNCTION reject_log_close() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.log_state='CLOSED' AND OLD.log_state<>'CLOSED' THEN RAISE EXCEPTION 'fixture closing rejected'; END IF; RETURN NEW; END $$");
            fixture.jdbc.execute(
                    "CREATE TRIGGER reject_log_close BEFORE UPDATE ON job_execution FOR EACH ROW EXECUTE FUNCTION reject_log_close()");
            fixture.markTerminal();
            fixture.buffer.terminal(1);
            fixture.buffer.flush();
            assertEquals("OPEN", fixture.logState());
            assertEquals(
                    0L,
                    fixture.countLogs("DETAIL_BEFORE_CLOSE_FAILURE"),
                    "The first closing transaction must roll back its detail INSERT too");
            assertEquals(
                    0L, fixture.jdbc.queryForObject("SELECT next_log_seq FROM job_execution WHERE id=1", Long.class));
            assertThrows(
                    RejectedExecutionException.class,
                    () -> fixture.buffer.offer(fixture.lease, false, "BETWEEN_CLOSE_RETRIES", "INFO", Map.of()));
            CountDownLatch retryEntered = new CountDownLatch(1), releaseRetry = new CountDownLatch(1);
            fixture.buffer.beforePersist = () -> {
                if (Thread.currentThread().getName().equals("retry-log-close")) {
                    retryEntered.countDown();
                    await(releaseRetry);
                }
            };
            var retry = workers.submit(() -> {
                Thread.currentThread().setName("retry-log-close");
                fixture.buffer.flush();
            });
            try {
                assertTrue(retryEntered.await(3, TimeUnit.SECONDS));
                assertThrows(
                        RejectedExecutionException.class,
                        () -> fixture.buffer.offer(fixture.lease, false, "DURING_CLOSE_RETRY", "WARN", Map.of()));
                fixture.jdbc.execute("DROP TRIGGER reject_log_close ON job_execution");
            } finally {
                releaseRetry.countDown();
                retry.get(3, TimeUnit.SECONDS);
                fixture.buffer.beforePersist = () -> {};
            }
            fixture.buffer.ensureAvailable();
            assertEquals("CLOSED", fixture.logState());
            assertEquals(1L, fixture.countLogs("DETAIL_BEFORE_CLOSE_FAILURE"));
            assertEquals(0L, fixture.countLogs("LOG_GAP"));
            assertThrows(
                    RejectedExecutionException.class,
                    () -> fixture.buffer.offer(fixture.lease, false, "AFTER_CLOSE_RETRY", "INFO", Map.of()));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS))
                throw new IllegalStateException("Log concurrency fixture barrier expired");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "log_concurrency_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin;
        final DriverManagerDataSource source;
        final JdbcTemplate jdbc;
        final TransactionTemplate transaction;
        final JobLogBuffer buffer;
        final JobExecutionKernel.Lease lease = new JobExecutionKernel.Lease(
                1, 2, "log-concurrency-node", 1, Instant.now().plusSeconds(60));

        Fixture() throws Exception {
            this(32);
        }

        Fixture(int capacity) throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            Path migration = Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration",
                    "V20261119001__job_checkin_tables.sql");
            try (Connection connection = source.getConnection();
                    Statement sql = connection.createStatement()) {
                sql.execute(Files.readString(migration));
            }
            var manager = new DataSourceTransactionManager(source);
            transaction = new TransactionTemplate(manager);
            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.setEnvironment(
                    new Environment("log-concurrency", new SpringManagedTransactionFactory(), source));
            AtomicLong ids = new AtomicLong(100);
            var global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject meta) {
                    if (meta.hasSetter("id") && meta.getValue("id") == null) meta.setValue("id", ids.incrementAndGet());
                    if (meta.hasSetter("createTime") && meta.getValue("createTime") == null)
                        meta.setValue("createTime", now());
                    if (meta.hasSetter("updateTime") && meta.getValue("updateTime") == null)
                        meta.setValue("updateTime", now());
                }

                @Override
                public void updateFill(MetaObject meta) {}
            });
            GlobalConfigUtils.setGlobalConfig(configuration, global);
            configuration.addMapper(JobRunLogMapper.class);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
            buffer = new JobLogBuffer(
                    jdbc,
                    manager,
                    session.getMapper(JobRunLogMapper.class),
                    JsonMapper.builder().build(),
                    capacity,
                    mock(ScheduledExecutorService.class));
            LocalDateTime now = now();
            jdbc.update(
                    "INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,deadline_at,state,definition_version,owner_id,owner_epoch,lease_until,create_time,update_time) VALUES(1,3,'log-concurrency','MANUAL','MANUAL',?,?,?,'RUNNING',1,'log-concurrency-node',1,?,?,?)",
                    now,
                    now,
                    now.plusMinutes(1),
                    now.plusMinutes(1),
                    now,
                    now);
            jdbc.update(
                    "INSERT INTO job_attempt(id,execution_id,attempt_no,kind,owner_id,owner_epoch,state,create_time,update_time) VALUES(2,1,1,'EXECUTE','log-concurrency-node',1,'RUNNING',?,?)",
                    now,
                    now);
        }

        void markTerminal() {
            transaction.executeWithoutResult(status -> {
                jdbc.update(
                        "UPDATE job_execution SET state='SUCCEEDED',finished_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=1");
                jdbc.update(
                        "UPDATE job_attempt SET state='SUCCEEDED',finished_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=2");
            });
        }

        String logState() {
            return jdbc.queryForObject("SELECT log_state FROM job_execution WHERE id=1", String.class);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        long countLogs(String event) {
            return jdbc.queryForObject(
                    "SELECT COUNT(*) FROM job_run_log WHERE execution_id=1 AND event_code=?", Long.class, event);
        }

        @Override
        public void close() {
            try {
                buffer.beforePersist = () -> {};
                buffer.close();
            } finally {
                admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
            }
        }
    }
}
