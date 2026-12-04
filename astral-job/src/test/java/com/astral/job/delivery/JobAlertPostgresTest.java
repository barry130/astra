package com.astral.job.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobAlertBucketMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobAlertPostgresTest {
    @Test
    void firstFailureIsImmediateAndRestartEmitsOneSuppressedSummary() {
        try (Fixture f = new Fixture()) {
            JobOutbox first = f.failure();
            assertFalse(f.suppressed(first));
            assertTrue(f.suppressed(f.failure()));
            assertTrue(f.suppressed(f.failure()));
            assertEquals(2, f.scalar("SELECT suppressed_count FROM job_alert_bucket"));
            assertEquals(0, f.restart().closeDue(100));
            f.expire();
            assertEquals(1, f.restart().closeDue(100));
            assertEquals(0, f.restart().closeDue(100));
            assertEquals(1, f.summaryCount());
            String body = f.jdbc.queryForObject(
                    "SELECT payload_json FROM job_outbox WHERE aggregate_type='JOB_ALERT_BUCKET'", String.class);
            var payload = f.json.readTree(body);
            assertEquals(2, payload.path("suppressedCount").asInt());
            assertEquals("FAILED", payload.path("result").asString());
            assertEquals("NETWORK", payload.path("reason").asString());
            assertFalse(payload.has("notificationSuppressed"));
            assertFalse(payload.has("dependencyRecipients"));
            assertEquals(3, f.scalar("SELECT COUNT(*) FROM job_outbox WHERE aggregate_type='JOB_EXECUTION'"));
        }
    }

    @Test
    void competingNodesCloseTheSameBucketOnlyOnce() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newFixedThreadPool(2)) {
            f.failure();
            f.failure();
            f.expire();
            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> one = workers.submit(() -> {
                start.await();
                return f.restart().closeDue(100);
            });
            Future<Integer> two = workers.submit(() -> {
                start.await();
                return f.restart().closeDue(100);
            });
            start.countDown();
            assertEquals(1, one.get(10, TimeUnit.SECONDS) + two.get(10, TimeUnit.SECONDS));
            assertEquals(1, f.summaryCount());
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket WHERE state='CLOSED'"));
        }
    }

    @Test
    void concurrentTerminalTransactionsShareTheDefinitionParentAndLoseNoFailures() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newFixedThreadPool(4)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<JobOutbox>> results = new ArrayList<>();
            for (int i = 0; i < 12; i++)
                results.add(workers.submit(() -> {
                    start.await();
                    return f.failure();
                }));
            start.countDown();
            int suppressed = 0;
            for (Future<JobOutbox> future : results) if (f.suppressed(future.get(10, TimeUnit.SECONDS))) suppressed++;
            assertEquals(11, suppressed);
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket"));
            assertEquals(11, f.scalar("SELECT suppressed_count FROM job_alert_bucket"));
            assertEquals(12, f.scalar("SELECT COUNT(*) FROM job_outbox"));
        }
    }

    @Test
    void failedSummaryInsertRollsBackClosureAndCanRecoverAfterRestart() {
        try (Fixture f = new Fixture()) {
            f.failure();
            f.failure();
            f.expire();
            f.jdbc.execute("""
                    ALTER TABLE job_outbox ADD CONSTRAINT fixture_summary_failure
                    CHECK (aggregate_type <> 'JOB_ALERT_BUCKET')
                    """);
            assertEquals(0, f.restart().closeDue(100));
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket WHERE state='OPEN'"));
            assertEquals(0, f.summaryCount());
            f.jdbc.execute("ALTER TABLE job_outbox DROP CONSTRAINT fixture_summary_failure");
            assertEquals(1, f.restart().closeDue(100));
            assertEquals(1, f.summaryCount());
        }
    }

    @Test
    void aMalformedOriginalCannotStarveAnIndependentDueBucket() {
        try (Fixture f = new Fixture()) {
            JobOutbox damaged = f.failure();
            f.failure();
            LocalDate today = LocalDate.of(2026, 11, 20);
            f.record(null, "EXECUTION_FAILED", "REMOTE_SERVICE", 1, 1, today, 1800);
            f.record(null, "EXECUTION_FAILED", "REMOTE_SERVICE", 1, 1, today, 1800);
            f.jdbc.update("UPDATE job_outbox SET payload_json='not-json' WHERE event_id=?", damaged.getEventId());
            f.expire();
            assertEquals(0, f.restart().closeDue(1));
            assertEquals(1, f.restart().closeDue(1));
            assertEquals(1, f.summaryCount());
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket WHERE state='OPEN'"));
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket WHERE state='CLOSED'"));
        }
    }

    @Test
    void failedOriginalEventInsertRollsBackTheSuppressedCount() {
        try (Fixture f = new Fixture()) {
            JobOutbox first = f.failure();
            assertThrows(
                    DataIntegrityViolationException.class,
                    () -> f.record(
                            first.getEventId(), "EXECUTION_FAILED", "NETWORK", 1, 1, LocalDate.of(2026, 11, 20), 1800));
            assertEquals(0, f.scalar("SELECT suppressed_count FROM job_alert_bucket"));
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_outbox"));
        }
    }

    @Test
    void reasonBusinessDateAndFrozenPolicyVersionsAreIndependentAndUnknownIsNeverSuppressed() {
        try (Fixture f = new Fixture()) {
            LocalDate today = LocalDate.of(2026, 11, 20);
            f.failure();
            assertFalse(f.suppressed(f.record(null, "EXECUTION_FAILED", "PARSE", 1, 1, today, 1800)));
            assertFalse(f.suppressed(f.record(null, "EXECUTION_FAILED", "NETWORK", 2, 1, today, 1800)));
            assertFalse(f.suppressed(f.record(null, "EXECUTION_FAILED", "NETWORK", 1, 2, today, 1800)));
            assertFalse(f.suppressed(f.record(null, "EXECUTION_FAILED", "NETWORK", 1, 1, today.plusDays(1), 1800)));
            assertFalse(f.suppressed(f.record(null, "EXECUTION_FAILED", "NETWORK", 1, 1, today, 0)));
            assertFalse(f.suppressed(f.record(null, "EXECUTION_UNKNOWN", "NETWORK", 1, 1, today, 1800)));
            assertFalse(f.suppressed(f.record(null, "checkinAuthorizationRequired", "NETWORK", 1, 1, today, 1800)));
            assertEquals(5, f.scalar("SELECT COUNT(*) FROM job_alert_bucket"));
            f.expire();
            assertEquals(5, f.restart().closeDue(100));
            assertEquals(0, f.summaryCount());
        }
    }

    @Test
    void aFailureAfterExpiryClosesThePriorWindowAndStartsANewImmediateWindow() {
        try (Fixture f = new Fixture()) {
            f.failure();
            f.failure();
            f.expire();
            assertFalse(f.suppressed(f.failure()));
            assertEquals(1, f.summaryCount());
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket WHERE state='OPEN'"));
            assertEquals(1, f.scalar("SELECT COUNT(*) FROM job_alert_bucket WHERE state='CLOSED'"));
            assertTrue(f.suppressed(f.failure()));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_alert_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JobAlertBucketMapper buckets;
        private final JobOutboxMapper outboxes;
        private final DataSourceTransactionManager manager;
        private final JsonMapper json = JsonMapper.builder().build();
        private final AtomicLong executions = new AtomicLong(200);

        Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            new ResourceDatabasePopulator(new FileSystemResource(java.nio.file.Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261119001__job_checkin_tables.sql")))
                    .execute(source);
            jdbc.update("""
                    INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,create_time,update_time)
                    VALUES(100,'alert-test','Alert test','system','TEST',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            var config = new MybatisConfiguration();
            config.setEnvironment(new Environment("alerts", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            AtomicLong ids = new AtomicLong(1_000_000);
            GlobalConfigUtils.setGlobalConfig(
                    config,
                    new GlobalConfig()
                            .setDbConfig(new GlobalConfig.DbConfig())
                            .setMetaObjectHandler(new MetaObjectHandler() {
                                @Override
                                public void insertFill(MetaObject row) {
                                    LocalDateTime now = now();
                                    if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                    if (row.hasSetter("createTime")) row.setValue("createTime", now);
                                    if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                                }

                                @Override
                                public void updateFill(MetaObject row) {}
                            }));
            config.addMapper(JobAlertBucketMapper.class);
            config.addMapper(JobOutboxMapper.class);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            buckets = session.getMapper(JobAlertBucketMapper.class);
            outboxes = session.getMapper(JobOutboxMapper.class);
            manager = new DataSourceTransactionManager(source);
        }

        JobAlertService restart() {
            return new JobAlertService(jdbc, buckets, outboxes, json, manager);
        }

        JobOutbox failure() {
            return record(null, "EXECUTION_FAILED", "NETWORK", 1, 1, LocalDate.of(2026, 11, 20), 1800);
        }

        JobOutbox record(
                String eventId,
                String type,
                String reason,
                int definitionVersion,
                int settingsVersion,
                LocalDate date,
                int window) {
            return new TransactionTemplate(manager).execute(status -> {
                JobExecution execution = new JobExecution();
                execution.setId(executions.incrementAndGet());
                execution.setDefinitionId(100L);
                execution.setDefinitionVersion(definitionVersion);
                execution.setBusinessDate(date);
                execution.setSnapshotJson(json.writeValueAsString(Map.of(
                        "policy",
                        Map.of("notification", Map.of("windowSeconds", window), "settingsVersion", settingsVersion))));
                JobOutbox event = new JobOutbox();
                event.setEventId(eventId == null ? UUID.randomUUID().toString() : eventId);
                event.setAggregateType("JOB_EXECUTION");
                event.setAggregateId(execution.getId());
                event.setEventType(type);
                event.setOccurredAt(now());
                event.setState("PENDING");
                event.setNextAttemptAt(now());
                event.setAttemptCount(0);
                event.setVersion(1);
                Map<String, Object> payload = new LinkedHashMap<>(Map.of(
                        "executionId",
                        execution.getId(),
                        "definitionId",
                        100L,
                        "outcome",
                        "FAILED",
                        "reasonCode",
                        reason,
                        "dependencyRecipients",
                        List.of(Map.of("triggerId", 1, "subscriptionVersion", 1))));
                restart().recordFailure(execution, event, payload);
                event.setPayloadJson(json.writeValueAsString(payload));
                outboxes.insert(event);
                return event;
            });
        }

        boolean suppressed(JobOutbox event) {
            return json.readTree(event.getPayloadJson())
                    .path("notificationSuppressed")
                    .asBoolean(false);
        }

        int scalar(String sql) {
            return jdbc.queryForObject(sql, Integer.class);
        }

        int summaryCount() {
            return scalar("SELECT COUNT(*) FROM job_outbox WHERE aggregate_type='JOB_ALERT_BUCKET'");
        }

        void expire() {
            jdbc.update("""
                    UPDATE job_alert_bucket
                    SET emit_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE state='OPEN'
                    """);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
