package com.astral.job.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobResource;
import com.astral.dao.mapper.JobAlertBucketMapper;
import com.astral.dao.mapper.JobAttemptMapper;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobCircuitMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDedupMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobPermitMapper;
import com.astral.dao.mapper.JobResourceMapper;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobResult;
import com.astral.job.audit.JobAuditService;
import com.astral.job.circuit.JobCircuitService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.delivery.JobAlertService;
import com.astral.job.schedule.JobScheduleService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobExecutionKernelPostgresTest {
    @Test
    void transientDatabaseFailureRetriesOnlyBeforeAnUnconfirmedEffect() {
        for (boolean sent : List.of(false, true)) {
            try (Fixture fixture = new Fixture(new FixtureHandler() {
                @Override
                public JobResult execute(JobContext context) {
                    if (sent) {
                        var effect = context.prepareEffect(
                                "submit", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of(), ignored -> {});
                        context.markEffectSent(effect, () -> {});
                    }
                    context.reportStopped();
                    throw new org.springframework.dao.TransientDataAccessResourceException("fixture database busy");
                }
            })) {
                long definition = fixture.addDefinition("transient-" + sent);
                var receipt = fixture.kernel.enqueue(
                        definition, new JobExecutionKernel.ManualRequest("transient", 1, null, null, null));
                var lease = fixture.kernel.claim("transient-worker").orElseThrow();
                JobResult result = fixture.kernel.execute(lease);
                assertEquals(sent ? JobResult.Outcome.UNKNOWN : JobResult.Outcome.RETRYABLE_FAILURE, result.outcome());
                assertEquals(sent ? "EFFECT_UNKNOWN" : "DATABASE_BUSY", result.reasonCode());
                assertEquals(
                        sent ? "UNKNOWN" : "RETRY_WAIT",
                        fixture.jdbc.queryForObject(
                                "SELECT state FROM job_execution WHERE id=?",
                                String.class,
                                Long.parseLong(receipt.executionId())));
                assertEquals(
                        sent ? 0 : 1,
                        fixture.jdbc.queryForObject(
                                "SELECT retry_count FROM job_execution WHERE id=?",
                                Integer.class,
                                Long.parseLong(receipt.executionId())));
            }
        }
    }

    @Test
    void stepLogsDoNotWaitForTheExecutionRowAndCloseWithSanitizedBoundedDetails() throws Exception {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("asynchronous-log");
            f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("log-request", 1, null, null, null));
            var lease = f.kernel.claim("log-worker").orElseThrow();
            var context = f.kernel.contextFor(lease);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var pool = Executors.newSingleThreadExecutor()) {
                var locker = pool.submit(() -> f.transaction.executeWithoutResult(status -> {
                    f.jdbc.queryForObject(
                            "SELECT id FROM job_execution WHERE id=? FOR UPDATE", Long.class, lease.executionId());
                    locked.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }));
                try {
                    assertTrue(locked.await(5, TimeUnit.SECONDS));
                    context.log(
                            "STEP_PROGRESS",
                            "INFO",
                            Map.of("authorization", "secret-value-never-store", "progress", "ready"));
                    context.log(
                            "LARGE_DETAIL",
                            "DEBUG",
                            Map.of("note", "文".repeat(20_000), "cookie", "private-cookie-never-store"));
                } finally {
                    release.countDown();
                    locker.get(10, TimeUnit.SECONDS);
                }
            }
            context.reportStopped();
            f.kernel.complete(lease, successful());
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .untilAsserted(() -> {
                        assertEquals(
                                "CLOSED",
                                f.jdbc.queryForObject(
                                        "SELECT log_state FROM job_execution WHERE id=?",
                                        String.class,
                                        lease.executionId()));
                        assertEquals(
                                2L,
                                f.jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND phase='STEP'",
                                        Long.class,
                                        lease.executionId()));
                    });
            var details = f.jdbc.queryForList(
                    "SELECT detail_json FROM job_run_log WHERE execution_id=? AND phase='STEP'",
                    String.class,
                    lease.executionId());
            assertTrue(details.stream()
                    .allMatch(text -> text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 16_384));
            assertTrue(details.stream()
                    .noneMatch(text ->
                            text.contains("secret-value-never-store") || text.contains("private-cookie-never-store")));
            assertTrue(details.stream().anyMatch(text -> text.contains("truncated")));
            assertEquals(
                    1L,
                    f.jdbc.queryForObject(
                            "SELECT MIN(sequence_no) FROM job_run_log WHERE execution_id=?",
                            Long.class,
                            lease.executionId()));
            assertEquals(
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=?", Long.class, lease.executionId()),
                    f.jdbc.queryForObject(
                            "SELECT MAX(sequence_no) FROM job_run_log WHERE execution_id=?",
                            Long.class,
                            lease.executionId()));
        }
    }

    @Test
    void maintenanceMarksOverdueOpenTerminalLogsIncompleteWithoutInventingDropCounts() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("unfinished-log");
            var receipt = f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("lost-flush", 1, null, null, null));
            long execution = Long.parseLong(receipt.executionId());
            f.jdbc.update(
                    "UPDATE job_execution SET state='SUCCEEDED',finished_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '3 seconds',log_state='OPEN' WHERE id=?",
                    execution);
            f.kernel.maintain(100);
            assertEquals(
                    "INCOMPLETE",
                    f.jdbc.queryForObject("SELECT log_state FROM job_execution WHERE id=?", String.class, execution));
            assertNotNull(f.jdbc.queryForObject(
                    "SELECT log_closed_at FROM job_execution WHERE id=?", LocalDateTime.class, execution));
            assertTrue(f.jdbc.queryForObject(
                            "SELECT detail_json FROM job_run_log WHERE execution_id=? AND event_code='LOG_GAP'",
                            String.class,
                            execution)
                    .contains("unknown"));
            var page = f.adminService.logs(execution, 0);
            Map<?, ?> missing = (Map<?, ?>) ((List<?>) page.get("incompleteRanges")).getFirst();
            assertEquals("unknown", missing.get("droppedCount"));
            assertTrue(missing.containsKey("from"));
            assertNotNull(missing.get("to"));
            assertEquals("INCOMPLETE", page.get("logState"));
        }
    }

    @Test
    void aRejectedLogBatchRollsBackSequencesAndStopsNewEffectsUntilTheBatchCommits() {
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(metrics);
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("log-rollback");
            f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("log-rollback-request", 1, null, null, null));
            var lease = f.kernel.claim("log-rollback-node").orElseThrow();
            var context = f.kernel.contextFor(lease);
            long before = f.jdbc.queryForObject(
                    "SELECT next_log_seq FROM job_execution WHERE id=?", Long.class, lease.executionId());
            f.jdbc.execute("""
                    CREATE FUNCTION fail_log_batch() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.event_code='SECOND_DETAIL' THEN
                            RAISE EXCEPTION 'fixture rejected log batch';
                        END IF;
                        RETURN NEW;
                    END $$
                    """);
            f.jdbc.execute(
                    "CREATE TRIGGER fail_log_batch BEFORE INSERT ON job_run_log FOR EACH ROW EXECUTE FUNCTION fail_log_batch()");
            context.log("FIRST_DETAIL", "INFO", Map.of("step", 1));
            context.log("SECOND_DETAIL", "INFO", Map.of("step", 2));
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .untilAsserted(() -> {
                        assertNotNull(
                                metrics.find("astral.job.logs.flush.failure").counter());
                        assertTrue(metrics.get("astral.job.logs.flush.failure")
                                        .counter()
                                        .count()
                                > 0);
                    });
            assertEquals(
                    before,
                    f.jdbc.queryForObject(
                            "SELECT next_log_seq FROM job_execution WHERE id=?", Long.class, lease.executionId()));
            assertEquals(
                    0L,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND phase='STEP'",
                            Long.class,
                            lease.executionId()));
            assertThrows(
                    org.springframework.dao.TransientDataAccessResourceException.class,
                    () -> context.prepareEffect(
                            "blocked-side-effect", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of()));
            f.jdbc.execute("DROP TRIGGER fail_log_batch ON job_run_log");
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .untilAsserted(() -> {
                        assertEquals(
                                2L,
                                f.jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND phase='STEP'",
                                        Long.class,
                                        lease.executionId()));
                    });
            assertEquals(
                    before + 2,
                    f.jdbc.queryForObject(
                            "SELECT next_log_seq FROM job_execution WHERE id=?", Long.class, lease.executionId()));
            var effect = context.prepareEffect(
                    "recovered-side-effect", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of());
            context.confirmEffect(effect, JobContext.EffectOutcome.CONFIRMED_FAILURE, Map.of("notSent", true));
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(metrics);
            metrics.close();
        }
    }

    @Test
    void staleQueuedEpochCannotAppendDetailsAndNormalClosurePreservesItsGap() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("stale-log");
            f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("stale-log-request", 1, null, null, null));
            var lease = f.kernel.claim("stale-log-node").orElseThrow();
            var context = f.kernel.contextFor(lease);
            f.transaction.executeWithoutResult(status -> {
                f.jdbc.queryForObject(
                        "SELECT id FROM job_execution WHERE id=? FOR UPDATE", Long.class, lease.executionId());
                context.log("STALE_DETAIL", "INFO", Map.of("note", "discarded"));
                f.jdbc.update("UPDATE job_execution SET owner_epoch=owner_epoch+? WHERE id=?", 1, lease.executionId());
                f.jdbc.update("UPDATE job_attempt SET owner_epoch=owner_epoch+? WHERE id=?", 1, lease.attemptId());
            });
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .untilAsserted(() -> {
                        assertEquals(
                                "INCOMPLETE",
                                f.jdbc.queryForObject(
                                        "SELECT log_state FROM job_execution WHERE id=?",
                                        String.class,
                                        lease.executionId()));
                        assertEquals(
                                0L,
                                f.jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='STALE_DETAIL'",
                                        Long.class,
                                        lease.executionId()));
                        assertEquals(
                                1L,
                                f.jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='LOG_GAP'",
                                        Long.class,
                                        lease.executionId()));
                    });
            var current = new JobExecutionKernel.Lease(
                    lease.executionId(), lease.attemptId(), lease.ownerId(), lease.epoch() + 1, lease.deadline());
            f.kernel.complete(current, successful());
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .untilAsserted(() -> {
                        assertNotNull(f.jdbc.queryForObject(
                                "SELECT log_closed_at FROM job_execution WHERE id=?",
                                LocalDateTime.class,
                                lease.executionId()));
                    });
            assertEquals(
                    "INCOMPLETE",
                    f.jdbc.queryForObject(
                            "SELECT log_state FROM job_execution WHERE id=?", String.class, lease.executionId()));
        }
    }

    @Test
    void logRetentionUsesTheFrozenExecutionPolicyForCriticalAndAsyncEntries() throws Exception {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("frozen-log-retention");
            f.jdbc.update(
                    "UPDATE job_definition SET policy_json=? WHERE id=?",
                    "{\"retention\":{\"executionDays\":10,\"logDays\":1}}",
                    definition);
            f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("frozen-log-retention", 1, null, null, null));
            var lease = f.kernel.claim("retention-log-owner").orElseThrow();
            f.jdbc.update(
                    "UPDATE job_definition SET policy_json=? WHERE id=?",
                    "{\"retention\":{\"executionDays\":7,\"logDays\":7}}",
                    definition);
            f.kernel.contextFor(lease).log("ASYNC_RETENTION", "INFO", Map.of("safe", true));
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .untilAsserted(() -> assertEquals(1L, f.jdbc.queryForObject("""
                                    SELECT COUNT(*) FROM job_run_log
                                    WHERE execution_id=? AND event_code='ASYNC_RETENTION'
                                    """, Long.class, lease.executionId())));
            assertEquals(0L, f.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_run_log
                            WHERE execution_id=?
                              AND expires_at IS DISTINCT FROM occurred_at+INTERVAL '1 day'
                            """, Long.class, lease.executionId()));
        }
    }

    @Test
    void logGapRangesFollowTheCommittedPageBeyondFiveHundredEntries() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("log-ranges-pages");
            long id = Long.parseLong(f.kernel
                    .enqueue(definition, new JobExecutionKernel.ManualRequest("log-ranges-pages", 1, null, null, null))
                    .executionId());
            long cursor = f.jdbc.queryForObject("SELECT next_log_seq FROM job_execution WHERE id=?", Long.class, id);
            f.jdbc.update("""
                    INSERT INTO job_run_log(
                        id,execution_id,sequence_no,occurred_at,phase,level,event_code,detail_json,
                        create_time,update_time)
                    SELECT 9000000+series,?,?+series,CURRENT_TIMESTAMP,'RECOVERY','WARN',
                           CASE WHEN series=501 THEN 'LOG_GAP' ELSE 'LOG_DROPPED' END,
                           CASE WHEN series=501 THEN '{"lostCount":"unknown"}'
                                ELSE '{"droppedCount":1}' END,
                           CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
                    FROM generate_series(1,501) series
                    """, id, cursor);
            f.jdbc.update(
                    "UPDATE job_execution SET next_log_seq=next_log_seq+501,log_state='INCOMPLETE' WHERE id=?", id);
            var first = f.adminService.logs(id, cursor);
            assertEquals(500, ((List<?>) first.get("records")).size());
            assertEquals(Boolean.TRUE, first.get("hasMore"));
            var second = f.adminService.logs(id, ((Number) first.get("nextSequence")).longValue());
            assertEquals(1, ((List<?>) second.get("incompleteRanges")).size());
            assertEquals(
                    "unknown", ((Map<?, ?>) ((List<?>) second.get("incompleteRanges")).getFirst()).get("droppedCount"));
            assertEquals(Boolean.FALSE, second.get("hasMore"));
        }
    }

    @Test
    void shutdownDrainsMoreThanOneBatchAndRejectsLateProducerCalls() {
        try (Fixture f = new Fixture();
                JobLogBuffer buffer = new JobLogBuffer(
                        f.jdbc,
                        f.transaction.getTransactionManager(),
                        f.runLogs,
                        JsonMapper.builder().build(),
                        300,
                        org.mockito.Mockito.mock(java.util.concurrent.ScheduledExecutorService.class))) {
            long definition = f.addDefinition("log-shutdown");
            f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("log-shutdown-request", 1, null, null, null));
            var lease = f.kernel.claim("log-shutdown-node").orElseThrow();
            for (int index = 0; index < 201; index++) {
                buffer.offer(lease, false, "SHUTDOWN_DETAIL", "INFO", Map.of("index", index));
            }
            buffer.close();
            assertEquals(
                    201L,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='SHUTDOWN_DETAIL'",
                            Long.class,
                            lease.executionId()));
            assertThrows(
                    java.util.concurrent.RejectedExecutionException.class,
                    () -> buffer.offer(lease, false, "AFTER_STOP", "INFO", Map.of()));
            assertThrows(org.springframework.dao.TransientDataAccessResourceException.class, buffer::ensureAvailable);
        }
    }

    @Test
    void fullLogQueueDropsDebugBeforeUsefulProgressAndPersistsExactLoss() {
        try (Fixture f = new Fixture();
                JobLogBuffer buffer = new JobLogBuffer(
                        f.jdbc,
                        f.transaction.getTransactionManager(),
                        f.runLogs,
                        JsonMapper.builder().build(),
                        2,
                        org.mockito.Mockito.mock(java.util.concurrent.ScheduledExecutorService.class))) {
            long definition = f.addDefinition("log-priority");
            f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("log-priority-request", 1, null, null, null));
            var lease = f.kernel.claim("log-priority-node").orElseThrow();
            buffer.offer(lease, false, "USEFUL_FIRST", "INFO", Map.of());
            buffer.offer(lease, false, "DISCARD_DEBUG", "DEBUG", Map.of());
            buffer.offer(lease, false, "USEFUL_LAST", "INFO", Map.of());
            buffer.flush();
            assertEquals(
                    1L,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='USEFUL_LAST'",
                            Long.class,
                            lease.executionId()));
            assertEquals(
                    0L,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='DISCARD_DEBUG'",
                            Long.class,
                            lease.executionId()));
            assertEquals(
                    1,
                    JsonMapper.builder()
                            .build()
                            .readTree(f.jdbc.queryForObject(
                                    "SELECT detail_json FROM job_run_log WHERE execution_id=? AND event_code='LOG_DROPPED'",
                                    String.class,
                                    lease.executionId()))
                            .path("droppedCount")
                            .asInt());
            var page = f.adminService.logs(lease.executionId(), 0);
            Map<?, ?> loss = (Map<?, ?>) ((List<?>) page.get("incompleteRanges")).getFirst();
            assertEquals(1L, ((Number) loss.get("droppedCount")).longValue());
            assertEquals(Long.toString(lease.attemptId()), loss.get("attemptId"));
            assertNotNull(loss.get("from"));
            assertNotNull(loss.get("to"));
            assertEquals(
                    "INCOMPLETE",
                    f.jdbc.queryForObject(
                            "SELECT log_state FROM job_execution WHERE id=?", String.class, lease.executionId()));
        }
    }

    @Test
    void synchronousWarningFailurePausesEffectsAndRecordsLossBeforeRecovery() {
        try (Fixture f = new Fixture();
                JobLogBuffer buffer = new JobLogBuffer(
                        f.jdbc,
                        f.transaction.getTransactionManager(),
                        f.runLogs,
                        JsonMapper.builder().build(),
                        1,
                        org.mockito.Mockito.mock(java.util.concurrent.ScheduledExecutorService.class))) {
            long definition = f.addDefinition("log-warning-failure");
            f.kernel.enqueue(
                    definition,
                    new JobExecutionKernel.ManualRequest("log-warning-failure-request", 1, null, null, null));
            var lease = f.kernel.claim("log-warning-node").orElseThrow();
            buffer.offer(lease, false, "QUEUED_DETAIL", "INFO", Map.of());
            f.jdbc.execute(
                    "CREATE FUNCTION reject_warning() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.event_code='IMPORTANT_WARNING' THEN RAISE EXCEPTION 'warning fixture'; END IF; RETURN NEW; END $$");
            f.jdbc.execute(
                    "CREATE TRIGGER reject_warning BEFORE INSERT ON job_run_log FOR EACH ROW EXECUTE FUNCTION reject_warning()");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () -> buffer.offer(lease, false, "IMPORTANT_WARNING", "WARN", Map.of()));
            assertThrows(org.springframework.dao.TransientDataAccessResourceException.class, buffer::ensureAvailable);
            f.jdbc.execute("DROP TRIGGER reject_warning ON job_run_log");
            buffer.flush();
            buffer.ensureAvailable();
            assertEquals(
                    1L,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='LOG_DROPPED'",
                            Long.class,
                            lease.executionId()));
            assertEquals(
                    "INCOMPLETE",
                    f.jdbc.queryForObject(
                            "SELECT log_state FROM job_execution WHERE id=?", String.class, lease.executionId()));
        }
    }

    @Test
    void committedExecutionPublishesBoundedOperationalMetricsWithoutIdentityTags() {
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (Fixture f = new Fixture()) {
            io.micrometer.core.instrument.Metrics.addRegistry(metrics);
            try {
                long id = f.addDefinition("metrics-sensitive-account");
                f.transaction.executeWithoutResult(status -> {
                    f.kernel.enqueue(id, new JobExecutionKernel.ManualRequest("rolled-back", 1, null, null, null));
                    status.setRollbackOnly();
                });
                assertTrue(f.kernel.claim("rollback-node").isEmpty());
                f.kernel.enqueue(id, new JobExecutionKernel.ManualRequest("metric-request", 1, null, null, null));
                assertEquals(
                        JobResult.Outcome.SUCCESS,
                        f.kernel.runOnce("metric-node").orElseThrow().outcome());
                var transaction =
                        metrics.find("astral.job.database.transaction").timer();
                assertNotNull(transaction, "Completed database transactions must be observable");
                assertTrue(transaction.count() > 0);
                assertTrue(transaction.totalTime(TimeUnit.NANOSECONDS) > 0);
                assertEquals(
                        1,
                        metrics.get("astral.job.execution.materialized")
                                .counter()
                                .count());
                assertEquals(
                        1, metrics.get("astral.job.execution.started").counter().count());
                assertEquals(
                        1,
                        metrics.get("astral.job.execution.completed")
                                .tag("state", "SUCCEEDED")
                                .counter()
                                .count());
                assertEquals(1, metrics.get("astral.job.dispatch.delay").timer().count());
                assertEquals(1, metrics.get("astral.job.queue.wait").timer().count());
                assertTrue(
                        metrics.getMeters().stream()
                                .flatMap(meter -> meter.getId().getTags().stream())
                                .allMatch(tag -> Set.of("handlerType", "state", "outcome", "family", "quantile", "phi")
                                        .contains(tag.getKey())),
                        () -> "Unexpected metric identity: "
                                + metrics.getMeters().stream()
                                        .map(meter -> meter.getId().toString())
                                        .toList());
            } finally {
                io.micrometer.core.instrument.Metrics.removeRegistry(metrics);
                metrics.close();
            }
        }
    }

    @Test
    void backgroundMetricsExposeQueueDrainAndPendingDeliveryFromPostgres() {
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (Fixture f = new Fixture()) {
            long id = f.addDefinition("metrics-queue");
            f.kernel.enqueue(id, new JobExecutionKernel.ManualRequest("queue-request", 1, null, null, null));
            var sampler = new com.astral.job.metrics.JobQueueMetrics(f.jdbc, metrics);
            try {
                sampler.onApplicationEvent(null);
                org.awaitility.Awaitility.await()
                        .atMost(java.time.Duration.ofSeconds(5))
                        .untilAsserted(() -> {
                            assertEquals(
                                    1,
                                    metrics.get("astral.job.queue.size")
                                            .tag("state", "READY")
                                            .gauge()
                                            .value());
                            assertEquals(
                                    0,
                                    metrics.get("astral.job.outbox.size")
                                            .tag("state", "PENDING")
                                            .gauge()
                                            .value());
                            assertTrue(metrics.get("astral.job.queue.oldest.seconds")
                                            .gauge()
                                            .value()
                                    >= 0);
                        });
                assertEquals(
                        JobResult.Outcome.SUCCESS,
                        f.kernel.runOnce("metrics-queue-node").orElseThrow().outcome());
                org.awaitility.Awaitility.await()
                        .atMost(java.time.Duration.ofSeconds(7))
                        .untilAsserted(() -> {
                            assertEquals(
                                    0,
                                    metrics.get("astral.job.queue.size")
                                            .tag("state", "READY")
                                            .gauge()
                                            .value());
                            assertEquals(
                                    1,
                                    metrics.get("astral.job.outbox.size")
                                            .tag("state", "PENDING")
                                            .gauge()
                                            .value());
                        });
            } finally {
                sampler.destroy();
                metrics.close();
            }
        }
    }

    @Test
    void checksPriorHashBeforeVersionAndProtectsActiveGenerationsPastTheirDeadline() {
        try (Fixture f = new Fixture()) {
            long id = f.addDefinition("read");
            var request = new JobExecutionKernel.ManualRequest("client-1", 1, Map.of("value", 5), null, "first");
            var receipt = f.kernel.enqueue(id, request);
            assertEquals(ExecutionState.READY, receipt.state());
            assertFalse(receipt.duplicateRequest());
            f.jdbc.update("UPDATE job_definition SET version = 2 WHERE id = ?", id);
            assertEquals(receipt.executionId(), f.kernel.enqueue(id, request).executionId());
            var changed = new JobExecutionKernel.ManualRequest("client-1", 1, Map.of("value", 6), null, "first");
            assertEquals(
                    "JOB_REQUEST_ID_CONFLICT",
                    assertThrows(BusinessException.class, () -> f.kernel.enqueue(id, changed))
                            .getErrorCode());
            f.jdbc.update(
                    "UPDATE job_dedup SET window_expires_at = '2000-01-01' WHERE execution_id = ?",
                    Long.parseLong(receipt.executionId()));
            assertTrue(f.kernel.enqueue(id, request).dedupProtected());
            assertEquals(
                    "JOB_REQUEST_ID_ACTIVE",
                    assertThrows(BusinessException.class, () -> f.kernel.enqueue(id, changed))
                            .getErrorCode());

            var lease = f.kernel.claim("worker-1").orElseThrow();
            assertEquals(receipt.executionId(), Long.toString(lease.executionId()));
            f.kernel.complete(lease, successful());
            var next = f.kernel.enqueue(
                    id, new JobExecutionKernel.ManualRequest("client-1", 2, Map.of("value", 6), null, null));
            assertFalse(next.executionId().equals(receipt.executionId()));
            assertFalse(next.executionKey().equals(receipt.executionKey()));
        }
    }

    @Test
    void twoNodesAcceptOneManualIdentityAndClaimItOnlyOnce() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            long id = f.addDefinition("parallel-callers");
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var request = new JobExecutionKernel.ManualRequest("same-intent", 1, Map.of("value", 5), null, null);
            var first = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.kernel.enqueue(id, request);
            });
            var second = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.kernel.enqueue(id, request);
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(
                    first.get(10, TimeUnit.SECONDS).executionId(),
                    second.get(10, TimeUnit.SECONDS).executionId());
            var claimReady = new CountDownLatch(2);
            var claimStart = new CountDownLatch(1);
            var nodeA = workers.submit(() -> {
                claimReady.countDown();
                assertTrue(claimStart.await(5, TimeUnit.SECONDS));
                return f.kernel.claim("node-a");
            });
            var nodeB = workers.submit(() -> {
                claimReady.countDown();
                assertTrue(claimStart.await(5, TimeUnit.SECONDS));
                return f.kernel.claim("node-b");
            });
            assertTrue(claimReady.await(5, TimeUnit.SECONDS));
            claimStart.countDown();
            var a = nodeA.get(10, TimeUnit.SECONDS);
            var b = nodeB.get(10, TimeUnit.SECONDS);
            assertEquals(1, (a.isPresent() ? 1 : 0) + (b.isPresent() ? 1 : 0));
            f.kernel.complete(a.orElseGet(b::orElseThrow), successful());
            assertTrue(f.kernel.claim("node-c").isEmpty());
        }
    }

    @Test
    void lockedDefinitionDoesNotBlockAnIndependentReadyExecution() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            long hot = f.addDefinition("busy-definition");
            long cold = f.addDefinition("independent-definition");
            var hotReceipt = f.kernel.enqueue(hot, new JobExecutionKernel.ManualRequest("hot", 1, null, null, null));
            var coldReceipt = f.kernel.enqueue(cold, new JobExecutionKernel.ManualRequest("cold", 1, null, null, null));
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var holder = workers.submit(() -> f.transaction.executeWithoutResult(status -> {
                f.jdbc.queryForObject("SELECT id FROM job_definition WHERE id=? FOR UPDATE", Long.class, hot);
                locked.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Fixture parent lock interrupted", interrupted);
                }
            }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                var claimed = f.kernel.claim("independent-node").orElseThrow();
                assertEquals(coldReceipt.executionId(), Long.toString(claimed.executionId()));
                assertEquals(
                        0,
                        f.jdbc.queryForObject(
                                "SELECT COUNT(*) FROM job_attempt WHERE execution_id=?",
                                Integer.class,
                                Long.parseLong(hotReceipt.executionId())));
                f.kernel.complete(claimed, successful());
            } finally {
                release.countDown();
            }
            holder.get(5, TimeUnit.SECONDS);
            var delayed = f.kernel.claim("retry-node").orElseThrow();
            assertEquals(hotReceipt.executionId(), Long.toString(delayed.executionId()));
            f.kernel.complete(delayed, successful());
        }
    }

    @Test
    void staleEpochAndExpiredLeaseRejectHeartbeatAndCompletion() {
        try (Fixture f = new Fixture()) {
            long id = f.addDefinition("fenced");
            f.kernel.enqueue(id, new JobExecutionKernel.ManualRequest("fence", 1, null, null, null));
            var lease = f.kernel.claim("owner").orElseThrow();
            var stale = new JobExecutionKernel.Lease(
                    lease.executionId(), lease.attemptId(), lease.ownerId(), lease.epoch() + 1, lease.deadline());
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.kernel.heartbeat(stale))
                            .getErrorCode());
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.kernel.complete(stale, successful()))
                            .getErrorCode());
            f.jdbc.update("UPDATE job_execution SET lease_until = '2000-01-01' WHERE id = ?", lease.executionId());
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.kernel.heartbeat(lease))
                            .getErrorCode());
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.kernel.complete(lease, successful()))
                            .getErrorCode());
            assertTrue(f.kernel.claim("new-owner").isEmpty());
        }
    }

    @Test
    void preparedEffectAndDomainCallbackRollBackTogether() {
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> context.prepareEffect(
                                "submit",
                                JobContext.EffectKind.NON_IDEMPOTENT_WRITE,
                                Map.of("operation", "submission"),
                                handle -> {
                                    throw new IllegalArgumentException("fixture rollback");
                                }));
                assertTrue(context.pendingEffects().isEmpty());
                return successful();
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long id = f.addDefinition("atomic-effects");
            var request = new JobExecutionKernel.ManualRequest("atomic", 1, null, null, null);
            f.kernel.enqueue(id, request);
            f.kernel.runOnce("atomic-worker").orElseThrow();
            assertEquals(ExecutionState.SUCCEEDED, f.kernel.enqueue(id, request).state());
        }
    }

    @Test
    void unconfirmedEffectOverridesHandlerSuccessAndRetainsRecoverableJournal() {
        var captured = new java.util.concurrent.atomic.AtomicReference<JobContext>();
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                captured.set(context);
                var effect = context.prepareEffect(
                        "submit", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of("target", "fixture"));
                context.markEffectSent(effect, () -> {});
                return successful();
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long id = f.addDefinition("unknown-effects");
            var request = new JobExecutionKernel.ManualRequest("unknown", 1, null, null, null);
            f.kernel.enqueue(id, request);
            f.kernel.runOnce("effect-worker").orElseThrow();
            assertEquals(ExecutionState.UNKNOWN, f.kernel.enqueue(id, request).state());
            assertEquals(1, captured.get().pendingEffects().size());
            assertTrue(f.kernel.claim("replacement").isEmpty());
        }
    }

    @Test
    void sharedResourceInsertFillsIdsAndDoesNotOverwriteExistingLimits() {
        try (Fixture f = new Fixture()) {
            JobResource original = resource("fixture:shared");
            assertEquals(1, f.resources.insertIfAbsent(original));
            assertTrue(original.getId() > 1_000_000);
            assertTrue(original.getCreateTime() != null);
            var conflicting = resource("fixture:shared");
            conflicting.setMaxConcurrent(99);
            assertEquals(0, f.resources.insertIfAbsent(conflicting));
            assertEquals(1, f.resources.selectById(original.getId()).getMaxConcurrent());
        }
    }

    @Test
    void manualOverridesCannotRemoveFrozenResourceAndUnknownRetainsItsIsolation() {
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                var effect = context.prepareEffect("submit", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of());
                context.markEffectSent(effect, () -> {});
                return new JobResult(JobResult.Outcome.UNKNOWN, "EFFECT_UNKNOWN", null, null, Map.of(), Map.of());
            }
        };
        try (Fixture f = new Fixture(handler, List.of(resourceOwner()))) {
            f.resources.insertIfAbsent(resource("fixture:shared"));
            long first = f.addDefinition("first-shared");
            long second = f.addDefinition("second-shared");
            var one = new JobExecutionKernel.ManualRequest("one", 1, null, Map.of("resourceKeys", List.of()), null);
            var two = new JobExecutionKernel.ManualRequest("two", 1, null, Map.of("resourceKeys", List.of()), null);
            f.kernel.enqueue(first, one);
            f.kernel.runOnce("first-node").orElseThrow();
            f.kernel.enqueue(second, two);
            assertTrue(f.kernel.claim("second-node").isEmpty());
            assertEquals(ExecutionState.UNKNOWN, f.kernel.enqueue(first, one).state());
            assertEquals(ExecutionState.BLOCKED, f.kernel.enqueue(second, two).state());
            f.kernel.maintain(100);
            assertTrue(f.kernel.claim("third-node").isEmpty());
        }
    }

    @Test
    void maintenanceRevokesLostOwnerAndDoesNotPretendLeaseExpiryProvesPhysicalStop() {
        try (Fixture f = new Fixture()) {
            long id = f.addDefinition("lost-worker");
            var request = new JobExecutionKernel.ManualRequest("lost", 1, null, null, null);
            f.kernel.enqueue(id, request);
            var lease = f.kernel.claim("old-node").orElseThrow();
            f.jdbc.update("UPDATE job_execution SET lease_until='2000-01-01' WHERE id=?", lease.executionId());
            assertEquals(1, f.kernel.maintain(100));
            assertEquals(ExecutionState.UNKNOWN, f.kernel.enqueue(id, request).state());
            assertThrows(BusinessException.class, () -> f.kernel.heartbeat(lease));
            assertThrows(BusinessException.class, () -> f.kernel.complete(lease, successful()));
            assertTrue(f.kernel.claim("next-node").isEmpty());
        }
    }

    @Test
    void everyReadRequestConsumesSharedBudgetAndTheNextExecutionWaits() {
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                context.beforeRead();
                assertThrows(RuntimeException.class, context::beforeRead);
                return successful();
            }
        };
        try (Fixture f = new Fixture(handler, List.of(resourceOwner()))) {
            JobResource budget = resource("fixture:shared");
            budget.setRateCapacity(1);
            budget.setRatePerMinute(1);
            budget.setTokens(java.math.BigDecimal.ONE);
            budget.setRefilledAt(LocalDateTime.of(2000, 1, 1, 0, 0));
            f.resources.insertIfAbsent(budget);
            long id = f.addDefinition("request-budget");
            var first = new JobExecutionKernel.ManualRequest("read-one", 1, null, null, null);
            f.kernel.enqueue(id, first);
            f.kernel.runOnce("reader").orElseThrow();
            assertEquals(ExecutionState.SUCCEEDED, f.kernel.enqueue(id, first).state());
            f.kernel.enqueue(id, new JobExecutionKernel.ManualRequest("read-two", 1, null, null, null));
            assertTrue(f.kernel.claim("other-reader").isEmpty());
        }
    }

    private static JobResource resource(String key) {
        JobResource resource = new JobResource();
        resource.setResourceKey(key);
        resource.setKind("ACCOUNT");
        resource.setEnabled(true);
        resource.setMaxConcurrent(1);
        return resource;
    }

    private static JobOwnerPolicy resourceOwner() {
        return new JobOwnerPolicy() {
            @Override
            public String namespace() {
                return "system";
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void authorize(String action, long definitionId) {}

            @Override
            public void validateParameters(Map<String, Object> parameters) {}

            @Override
            public void checkBeforeExternalAction(JobContext context) {}

            @Override
            public Snapshot freeze(SnapshotRequest request) {
                return new Snapshot(Map.of("resourceKeys", List.of("fixture:shared")), null, null, null);
            }
        };
    }

    @Test
    void settingsCasAndAuditRollBackTogetherAndRejectFractionalRanges() {
        try (Fixture f = new Fixture()) {
            assertEquals(1, f.settings.current().version());
            assertThrows(
                    IllegalStateException.class,
                    () -> f.transaction.executeWithoutResult(tx -> {
                        f.settings.save(1, JobPolicyRules.defaults(), 42);
                        throw new IllegalStateException("fixture rollback");
                    }));
            assertEquals(1, f.settings.current().version());
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
            assertEquals(2, f.settings.save(1, JobPolicyRules.defaults(), 42).version());
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
            assertEquals(
                    "JOB_VERSION_CONFLICT",
                    assertThrows(BusinessException.class, () -> f.settings.save(1, JobPolicyRules.defaults(), 42))
                            .getErrorCode());
            var invalid = new java.util.LinkedHashMap<>(JobPolicyRules.defaults());
            var engine = new java.util.LinkedHashMap<>(JobPolicyRules.object(invalid.get("engine")));
            engine.put("leaseSeconds", 30);
            engine.put("heartbeatSeconds", 11);
            invalid.put("engine", engine);
            assertThrows(IllegalArgumentException.class, () -> f.settings.save(2, invalid, 42));
            assertEquals(2, f.settings.current().version());
        }
    }

    @Test
    void ownedDraftAndMetadataAuditJoinCallerTransactionAndPatchCanClearDescription() {
        try (Fixture f = new Fixture()) {
            assertThrows(
                    IllegalStateException.class,
                    () -> f.transaction.executeWithoutResult(tx -> {
                        f.definitionService.createOwnedDraft(
                                "system", "rolled-back", "Rolled back", "FIXTURE", Map.of(), 42);
                        throw new IllegalStateException("fixture rollback");
                    }));
            assertEquals(0, f.definitionService.page(1, 20, null, null, null).total());
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
            var created = f.definitionService.create(
                    Map.of("jobCode", "saved", "name", "Saved", "handlerType", "FIXTURE", "description", "clear later"),
                    42);
            long id = Long.parseLong(created.get("id").toString());
            var patch = new java.util.LinkedHashMap<String, Object>();
            patch.put("expectedVersion", 1);
            patch.put("description", null);
            var saved = f.definitionService.save(id, patch, false, 42);
            assertEquals(2, saved.get("version"));
            assertEquals(null, saved.get("description"));
            assertEquals("Saved", saved.get("name"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.definitionService.save(id, Map.of("expectedVersion", 2, "name", ""), false, 42));
            assertEquals(2, f.definitionService.get(id).get("version"));
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
        }
    }

    @Test
    void semanticHashIgnoresNestedObjectOrderAndRetainedReceiptSurvivesDetailRemoval() {
        try (Fixture f = new Fixture()) {
            long id = f.addDefinition("retained-hash");
            var nested = new java.util.LinkedHashMap<String, Object>();
            nested.put("b", 2);
            nested.put("a", Map.of("value", 1));
            var first = new JobExecutionKernel.ManualRequest("stable", 1, Map.of("object", nested), null, null);
            var receipt = f.kernel.enqueue(id, first);
            var reversed = new java.util.LinkedHashMap<String, Object>();
            reversed.put("a", Map.of("value", 1.0));
            reversed.put("b", 2L);
            assertEquals(
                    receipt.executionId(),
                    f.kernel
                            .enqueue(
                                    id,
                                    new JobExecutionKernel.ManualRequest(
                                            "stable", 1, Map.of("object", reversed), null, "different reason"))
                            .executionId());
            f.kernel.runOnce("retained-owner").orElseThrow();
            f.jdbc.update("UPDATE job_dedup SET execution_id=NULL WHERE execution_ref=?", receipt.executionId());
            var retained = f.kernel.enqueue(id, first);
            assertFalse(retained.detailsRetained());
            assertEquals(receipt.executionId(), retained.executionId());
            assertEquals(ExecutionState.SUCCEEDED, retained.state());
        }
    }

    @Test
    void reconciliationCanOnlyQueryExistingEffectsAndNeedsEveryEffectConfirmed() {
        var observed = new java.util.concurrent.atomic.AtomicReference<JobContext>();
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                var effect = context.prepareEffect(
                        "submit", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of("operationRef", "one"));
                context.markEffectSent(effect, () -> {});
                return new JobResult(JobResult.Outcome.UNKNOWN, "UNCERTAIN", null, null, Map.of(), Map.of());
            }

            @Override
            public JobResult reconcile(JobContext context) {
                observed.set(context);
                assertTrue(context.reconciliation());
                assertThrows(
                        IllegalStateException.class,
                        () -> context.prepareEffect("again", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of()));
                var effect = context.pendingEffects().getFirst();
                assertThrows(IllegalStateException.class, () -> context.markEffectSent(effect.handle(), () -> {}));
                context.beforeRead();
                context.confirmEffect(
                        effect.handle(), JobContext.EffectOutcome.CONFIRMED_SUCCESS, Map.of("verified", true));
                return successful();
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long id = f.addDefinition("query-only");
            var request = new JobExecutionKernel.ManualRequest("query", 1, null, null, null);
            var receipt = f.kernel.enqueue(id, request);
            f.kernel.runOnce("execute-node").orElseThrow();
            f.jdbc.update(
                    "UPDATE job_execution SET next_reconcile_at='2000-01-01' WHERE id=?",
                    Long.parseLong(receipt.executionId()));
            var lease = f.kernel
                    .claimReconcile(Long.parseLong(receipt.executionId()), "query-node")
                    .orElseThrow();
            var stale = new JobExecutionKernel.Lease(
                    lease.executionId(), lease.attemptId(), lease.ownerId(), lease.epoch() + 1, lease.deadline());
            assertThrows(BusinessException.class, () -> f.kernel.runReconcile(stale));
            f.kernel.runReconcile(lease);
            assertEquals(ExecutionState.SUCCEEDED, f.kernel.enqueue(id, request).state());
            assertThrows(BusinessException.class, observed.get()::checkActive);
        }
    }

    @Test
    void oldWorkerCanReportStopAfterEpochLossButCannotPersistBusinessResults() {
        var prior = new java.util.concurrent.atomic.AtomicReference<JobContext>();
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                prior.set(context);
                return successful();
            }

            @Override
            public JobResult reconcile(JobContext context) {
                context.beforeRead();
                return successful();
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long id = f.addDefinition("proof");
            var request = new JobExecutionKernel.ManualRequest("proof", 1, null, null, null);
            var receipt = f.kernel.enqueue(id, request);
            var lease = f.kernel.claim("lost-node").orElseThrow();
            // Capture the immutable capability without releasing the worker's lease yet.
            var executionContext = f.kernel.contextFor(lease);
            f.kernel.abandon(lease);
            assertEquals(ExecutionState.UNKNOWN, f.kernel.enqueue(id, request).state());
            f.jdbc.update("UPDATE job_execution SET next_reconcile_at='2000-01-01' WHERE id=?", lease.executionId());
            assertEquals(1, f.kernel.reconcileDue("query-before-proof", 100));
            assertEquals(ExecutionState.UNKNOWN, f.kernel.enqueue(id, request).state());
            executionContext.reportStopped();
            assertThrows(BusinessException.class, executionContext::checkActive);
            assertThrows(BusinessException.class, () -> f.kernel.complete(lease, successful()));
            assertEquals(1, f.kernel.reconcileDue("query-after-proof", 100));
            assertEquals(ExecutionState.SUCCEEDED, f.kernel.enqueue(id, request).state());
        }
    }

    @Test
    void cancelCommandRetriesUseOriginalReceiptAndDifferentSemanticsConflict() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("cancel-command");
            var receipt = f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("cancel-execution", 1, null, null, null));
            long id = Long.parseLong(receipt.executionId());
            int version = ((Number) f.adminService.get(id).get("version")).intValue();
            var command =
                    new JobExecutionAdminService.Command("cancel-intent", version, "cancel password=fixture-secret");
            var cancelled = f.adminService.cancel(id, command, 42);
            assertEquals("CANCELLED", cancelled.get("state"));
            assertEquals(cancelled, f.adminService.cancel(id, command, 42));
            assertEquals(
                    "JOB_REQUEST_ID_CONFLICT",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.cancel(
                                            id,
                                            new JobExecutionAdminService.Command(
                                                    "cancel-intent", version + 1, "cancel"),
                                            42))
                            .getErrorCode());
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
            assertThrows(BusinessException.class, () -> f.adminService.cancel(id, command, 43));
            assertThrows(
                    BusinessException.class,
                    () -> f.adminService.cancel(
                            id,
                            new JobExecutionAdminService.Command("cancel-intent", version, "different intent"),
                            42));
            assertEquals(
                    1,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM job_outbox WHERE aggregate_id=?", Integer.class, id));
            String audit = f.jdbc.queryForObject(
                    "SELECT change_summary_json FROM job_audit_event WHERE target_ref=?",
                    String.class,
                    Long.toString(id));
            assertTrue(audit.contains("reason"));
            assertFalse(audit.contains("fixture-secret"));
            assertFalse(f.adminService.get(id).containsKey("snapshotJson"));
            assertFalse(f.adminService.get(id).containsKey("parameters"));
            assertTrue(f.adminService.logs(id, 0).containsKey("nextSequence"));
        }
    }

    @Test
    void resolutionNeedsStoredStopProofAndEvidenceAndDoesNotReleaseEarly() {
        var context = new java.util.concurrent.atomic.AtomicReference<JobContext>();
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext c) {
                context.set(c);
                var effect = c.prepareEffect("submit", JobContext.EffectKind.NON_IDEMPOTENT_WRITE, Map.of());
                c.markEffectSent(effect, () -> {});
                return new JobResult(JobResult.Outcome.UNKNOWN, "UNKNOWN", null, null, Map.of(), Map.of());
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long definition = f.addDefinition("manual-resolution");
            var receipt = f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("resolve-exec", 1, null, null, null));
            long id = Long.parseLong(receipt.executionId());
            f.kernel.runOnce("resolve-owner").orElseThrow();
            var view = f.adminService.get(id);
            int version = ((Number) view.get("version")).intValue();
            var command = new JobExecutionAdminService.Command("resolve-intent", version, "verified remote receipt");
            assertEquals(
                    "JOB_STOP_PROOF_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.resolve(
                                            id,
                                            command,
                                            42,
                                            "CONFIRMED_SUCCESS",
                                            "arbitrary-text",
                                            List.of(
                                                    "remote:sha256:96b1ec724c421f63fdd8173dc6d6c6ade385459ed748694cb7d38d69ae3de2b4")))
                            .getErrorCode());
            assertEquals("UNKNOWN", f.adminService.get(id).get("state"));
            var resolved = f.adminService.resolve(
                    id,
                    command,
                    42,
                    "CONFIRMED_SUCCESS",
                    view.get("stopProof").toString(),
                    List.of("remote:sha256:96b1ec724c421f63fdd8173dc6d6c6ade385459ed748694cb7d38d69ae3de2b4"));
            assertEquals("SUCCEEDED", resolved.get("state"));
            assertTrue(context.get().pendingEffects().isEmpty());
            assertEquals(
                    resolved,
                    f.adminService.resolve(
                            id,
                            command,
                            42,
                            "CONFIRMED_SUCCESS",
                            view.get("stopProof").toString(),
                            List.of("remote:sha256:96b1ec724c421f63fdd8173dc6d6c6ade385459ed748694cb7d38d69ae3de2b4")));
        }
    }

    @Test
    void definitionArchiveRequiresPauseAndDrainedExecutions() {
        try (Fixture f = new Fixture()) {
            var created = f.definitionService.create(
                    Map.of("jobCode", "archive-drain", "name", "Archive", "handlerType", "FIXTURE"), 42);
            long definition = Long.parseLong(created.get("id").toString());
            f.definitionService.transitionOwned(definition, 1, "ENABLE", 42);
            var receipt = f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("archive-live", 2, null, null, null));
            assertEquals(
                    "JOB_ARCHIVE_REQUIRES_DRAIN",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.definitionService.transitionOwned(definition, 2, "ARCHIVE", 42))
                            .getErrorCode());
            f.definitionService.transitionOwned(definition, 2, "PAUSE", 42);
            assertEquals(
                    "JOB_ARCHIVE_REQUIRES_DRAIN",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.definitionService.transitionOwned(definition, 3, "ARCHIVE", 42))
                            .getErrorCode());
            long execution = Long.parseLong(receipt.executionId());
            int version = ((Number) f.adminService.get(execution).get("version")).intValue();
            f.adminService.cancel(
                    execution, new JobExecutionAdminService.Command("cancel-to-archive", version, "drain"), 42);
            assertEquals(
                    "ARCHIVED",
                    f.definitionService
                            .transitionOwned(definition, 3, "ARCHIVE", 42)
                            .getStatus());
        }
    }

    @Test
    void failedReconciliationRemainsUnknownAndMarksQueryAttemptFailed() {
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                return new JobResult(JobResult.Outcome.UNKNOWN, "UNCERTAIN", null, null, Map.of(), Map.of());
            }

            @Override
            public JobResult reconcile(JobContext context) {
                return new JobResult(
                        JobResult.Outcome.FINAL_FAILURE, "QUERY_REJECTED", "REMOTE", null, Map.of(), Map.of());
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long definition = f.addDefinition("query-failure");
            var receipt =
                    f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("failure", 1, null, null, null));
            long id = Long.parseLong(receipt.executionId());
            f.kernel.runOnce("failed-query-owner").orElseThrow();
            f.jdbc.update("UPDATE job_execution SET next_reconcile_at='2000-01-01' WHERE id=?", id);
            assertEquals(1, f.kernel.reconcileDue("query-node", 100));
            assertEquals("UNKNOWN", f.adminService.get(id).get("state"));
            var attempts = f.adminService.attempts(id);
            assertEquals("RECONCILE", attempts.getLast().get("kind"));
            assertEquals("FAILED", attempts.getLast().get("state"));
        }
    }

    @Test
    void queryDeadlineClosesManagedTransportAndLateResultCannotOverwrite() {
        var closed = new CountDownLatch(1);
        var handler = new FixtureHandler() {
            @Override
            public JobResult execute(JobContext context) {
                return new JobResult(JobResult.Outcome.UNKNOWN, "UNCERTAIN", null, null, Map.of(), Map.of());
            }

            @Override
            public JobResult reconcile(JobContext context) throws RuntimeException {
                try (var scope = context.manage(closed::countDown)) {
                    assertTrue(closed.await(5, TimeUnit.SECONDS));
                    return successful();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (Fixture f = new Fixture(handler)) {
            long definition = f.addDefinition("query-timeout");
            var receipt =
                    f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("timeout", 1, null, null, null));
            long id = Long.parseLong(receipt.executionId());
            f.kernel.runOnce("slow-query-owner").orElseThrow();
            f.jdbc.update("UPDATE job_execution SET next_reconcile_at='2000-01-01' WHERE id=?", id);
            var lease = f.kernel.claimReconcile(id, "slow-query-node").orElseThrow();
            var shortBudget = new JobExecutionKernel.Lease(
                    lease.executionId(),
                    lease.attemptId(),
                    lease.ownerId(),
                    lease.epoch(),
                    java.time.Instant.now().plusMillis(200));
            assertThrows(BusinessException.class, () -> f.kernel.runReconcile(shortBudget));
            assertEquals("UNKNOWN", f.adminService.get(id).get("state"));
            assertEquals("TIMED_OUT", f.adminService.attempts(id).getLast().get("state"));
        }
    }

    @Test
    void timedOutQueryCannotBeManuallyResolvedUntilItsTransportAndThreadHaveStopped() throws Exception {
        var closeEntered = new CountDownLatch(1);
        var closeAllowed = new CountDownLatch(1);
        var handlerAllowed = new CountDownLatch(1);
        var handler = new FixtureHandler() {
            @Override
            public Set<Capability> capabilities() {
                return Set.of(Capability.RECONCILABLE, Capability.HTTP);
            }

            @Override
            public JobResult execute(JobContext context) {
                return new JobResult(JobResult.Outcome.UNKNOWN, "UNCERTAIN", null, null, Map.of(), Map.of());
            }

            @Override
            public JobResult reconcile(JobContext context) {
                try (var managed = context.manage(() -> {
                    closeEntered.countDown();
                    if (!closeAllowed.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("fixture close wait");
                })) {
                    assertTrue(handlerAllowed.await(10, TimeUnit.SECONDS));
                    return successful();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        try (Fixture f = new Fixture(handler);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            f.resources.insertIfAbsent(resource("global:http"));
            f.resources.insertIfAbsent(resource("global:reconcile:http"));
            long definition = f.addDefinition("expired-query-resolution");
            var receipt = f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("query-isolation", 1, null, null, null));
            long id = Long.parseLong(receipt.executionId());
            f.kernel.runOnce("old-execute").orElseThrow();
            f.jdbc.update("UPDATE job_execution SET next_reconcile_at='2000-01-01' WHERE id=?", id);
            var lease = f.kernel.claimReconcile(id, "blocked-query-close").orElseThrow();
            var budget = new JobExecutionKernel.Lease(
                    lease.executionId(),
                    lease.attemptId(),
                    lease.ownerId(),
                    lease.epoch(),
                    java.time.Instant.now().plusMillis(200));
            var future =
                    workers.submit(() -> assertThrows(BusinessException.class, () -> f.kernel.runReconcile(budget)));
            try {
                assertTrue(closeEntered.await(5, TimeUnit.SECONDS));
                var current = f.adminService.get(id);
                var command = new JobExecutionAdminService.Command(
                        "unsafe-resolve", ((Number) current.get("version")).intValue(), "manual verified receipt");
                assertEquals(
                        "JOB_RECONCILE_BUSY",
                        assertThrows(
                                        BusinessException.class,
                                        () -> f.adminService.resolve(
                                                id,
                                                command,
                                                42,
                                                "CONFIRMED_SUCCESS",
                                                current.get("stopProof").toString(),
                                                List.of(
                                                        "remote:sha256:96b1ec724c421f63fdd8173dc6d6c6ade385459ed748694cb7d38d69ae3de2b4")))
                                .getErrorCode());
                assertEquals(
                        1,
                        f.jdbc.queryForObject(
                                "SELECT COUNT(*) FROM job_permit WHERE attempt_id=? AND state='QUARANTINED'",
                                Integer.class,
                                lease.attemptId()));
            } finally {
                closeAllowed.countDown();
                handlerAllowed.countDown();
            }
            future.get(10, TimeUnit.SECONDS);
            var stopped = f.adminService.get(id);
            var command = new JobExecutionAdminService.Command(
                    "safe-resolve", ((Number) stopped.get("version")).intValue(), "manual verified receipt");
            assertEquals(
                    "SUCCEEDED",
                    f.adminService
                            .resolve(
                                    id,
                                    command,
                                    42,
                                    "CONFIRMED_SUCCESS",
                                    stopped.get("stopProof").toString(),
                                    List.of(
                                            "remote:sha256:96b1ec724c421f63fdd8173dc6d6c6ade385459ed748694cb7d38d69ae3de2b4"))
                            .get("state"));
        }
    }

    @Test
    void concurrentPersistentOnceMaterializationCreatesOneInstanceAndRollsBackCursorTogether() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            long definition = f.addDefinition("durable-once");
            Map<String, Object> trigger = f.schedules.saveTrigger(
                    definition,
                    null,
                    Map.of(
                            "expectedDefinitionVersion",
                            1,
                            "name",
                            "Once",
                            "type",
                            "ONCE",
                            "timezone",
                            "UTC",
                            "status",
                            "ACTIVE",
                            "fireAt",
                            java.time.Instant.now().minusSeconds(1).toString()),
                    42);
            long id = Long.parseLong(trigger.get("id").toString());
            LocalDateTime cursor = f.schedules.requireTrigger(id).getNextFireAt();
            f.jdbc.execute(
                    "CREATE FUNCTION fixture_fail_cursor() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN IF NEW.last_materialized_at IS NOT NULL THEN RAISE EXCEPTION ''fixture_cursor_failure''; END IF; RETURN NEW; END'");
            f.jdbc.execute(
                    "CREATE TRIGGER fixture_fail_cursor BEFORE UPDATE ON job_trigger FOR EACH ROW EXECUTE FUNCTION fixture_fail_cursor()");
            assertThrows(RuntimeException.class, () -> f.kernel.materializeDue(100));
            assertEquals(cursor, f.schedules.requireTrigger(id).getNextFireAt());
            assertEquals(
                    0,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution WHERE trigger_id=?", Integer.class, id));
            assertEquals(
                    0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_dedup WHERE kind='SCHEDULE'", Integer.class));
            f.jdbc.execute("DROP TRIGGER fixture_fail_cursor ON job_trigger");
            var start = new CountDownLatch(1);
            var a = workers.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.kernel.materializeDue(100);
            });
            var b = workers.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.kernel.materializeDue(100);
            });
            start.countDown();
            assertEquals(1, a.get(10, TimeUnit.SECONDS) + b.get(10, TimeUnit.SECONDS));
            assertEquals(
                    1,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution WHERE trigger_id=?", Integer.class, id));
            assertEquals("COMPLETED", f.schedules.requireTrigger(id).getStatus());
            assertEquals(0, f.kernel.materializeDue(100));
            f.kernel.runOnce("once-worker").orElseThrow();
        }
    }

    @Test
    void fixedDelayOnlyAdvancesAfterActualTerminalAndManualRunsCannotMoveItsPointer() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("delay");
            var trigger = f.schedules.saveTrigger(
                    definition,
                    null,
                    Map.of(
                            "expectedDefinitionVersion",
                            1,
                            "name",
                            "Delay",
                            "type",
                            "FIXED_DELAY",
                            "intervalSeconds",
                            60,
                            "timezone",
                            "UTC",
                            "status",
                            "ACTIVE",
                            "anchorAt",
                            java.time.Instant.now().minusSeconds(1).toString()),
                    42);
            long id = Long.parseLong(trigger.get("id").toString());
            assertEquals(1, f.kernel.materializeDue(100));
            var pending = f.schedules.requireTrigger(id);
            assertTrue(pending.getDelayPending());
            assertEquals(null, pending.getNextFireAt());
            long execution = Long.parseLong(pending.getLastExecutionRef());
            f.kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest("manual-during-delay", 1, null, null, null));
            assertEquals(0, f.kernel.materializeDue(100));
            int version = ((Number) f.adminService.get(execution).get("version")).intValue();
            f.adminService.cancel(
                    execution, new JobExecutionAdminService.Command("cancel-period", version, "stop period"), 42);
            var next = f.schedules.requireTrigger(id);
            assertFalse(next.getDelayPending());
            assertTrue(next.getNextFireAt() != null);
            LocalDateTime finished = f.jdbc.queryForObject(
                    "SELECT finished_at FROM job_execution WHERE id=?", LocalDateTime.class, execution);
            assertEquals(finished.plusSeconds(60), next.getNextFireAt());
            LocalDateTime frozen = next.getNextFireAt();
            f.kernel.runOnce("manual-worker").orElseThrow();
            assertEquals(frozen, f.schedules.requireTrigger(id).getNextFireAt());
        }
    }

    @Test
    void calendarImportNeedsMatchingPreviewAndAllowOverridesExcludedWeekdays() {
        try (Fixture f = new Fixture()) {
            var calendar = f.schedules.saveCalendar(
                    null,
                    Map.of("name", "All blocked", "timezone", "UTC", "weekdayRule", List.of(1, 2, 3, 4, 5, 6, 7)),
                    42);
            long id = Long.parseLong(calendar.get("id").toString());
            LocalDateTime now = f.schedules.now();
            String today = now.toLocalDate().toString();
            assertFalse(f.schedules.allowed(id, now));
            var preview = f.schedules.previewDates(id, List.of(today), "ALLOW");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.schedules.importDates(id, 1, List.of(today), "ALLOW", "wrong", 42));
            f.schedules.importDates(
                    id, 1, List.of(today), "ALLOW", preview.get("contentHash").toString(), 42);
            assertTrue(f.schedules.allowed(id, now));
            assertEquals(2, f.schedules.requireCalendar(id).getVersion());
            assertThrows(
                    BusinessException.class,
                    () -> f.schedules.importDates(
                            id,
                            1,
                            List.of(today),
                            "ALLOW",
                            preview.get("contentHash").toString(),
                            42));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_calendar_date WHERE calendar_id=?", Integer.class, id));
        }
    }

    @Test
    void dependencyCycleIsRejectedIncludingPausedEdgesAndSubscriptionVersionsArePersistent() {
        try (Fixture f = new Fixture()) {
            long a = f.addDefinition("dag-a"), b = f.addDefinition("dag-b");
            var edge = f.schedules.saveTrigger(
                    b,
                    null,
                    Map.of(
                            "expectedDefinitionVersion",
                            1,
                            "name",
                            "A to B",
                            "type",
                            "DEPENDENCY",
                            "timezone",
                            "UTC",
                            "status",
                            "ACTIVE",
                            "upstreamDefinitionId",
                            Long.toString(a)),
                    42);
            long id = Long.parseLong(edge.get("id").toString());
            int version = ((Number) edge.get("version")).intValue();
            f.schedules.transitionTrigger(id, version, "PAUSE", 42);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.schedules.saveTrigger(
                            a,
                            null,
                            Map.of(
                                    "expectedDefinitionVersion",
                                    1,
                                    "name",
                                    "B to A",
                                    "type",
                                    "DEPENDENCY",
                                    "timezone",
                                    "UTC",
                                    "status",
                                    "ACTIVE",
                                    "upstreamDefinitionId",
                                    Long.toString(b)),
                            42));
            var paused = f.schedules.requireTrigger(id);
            f.schedules.transitionTrigger(id, paused.getVersion(), "RESUME", 42);
            assertEquals(
                    2,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_dependency_subscription WHERE trigger_id=?", Integer.class, id));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_dependency_subscription WHERE trigger_id=? AND effective_to IS NULL",
                            Integer.class,
                            id));
        }
    }

    @Test
    void fixedDelayCalendarExclusionSkipsDirectlyToNextAllowedLocalDay() {
        try (Fixture f = new Fixture()) {
            var calendar = f.schedules.saveCalendar(
                    null, Map.of("name", "Weekdays", "timezone", "UTC", "weekdayRule", List.of(6, 7)), 42);
            long calendarId = Long.parseLong(calendar.get("id").toString());
            long definition = f.addDefinition("weekend-delay");
            var trigger = f.schedules.saveTrigger(
                    definition,
                    null,
                    Map.of(
                            "expectedDefinitionVersion",
                            1,
                            "name",
                            "Minute delay",
                            "type",
                            "FIXED_DELAY",
                            "intervalSeconds",
                            60,
                            "timezone",
                            "UTC",
                            "status",
                            "ACTIVE",
                            "calendarId",
                            Long.toString(calendarId)),
                    42);
            var row =
                    f.schedules.requireTrigger(Long.parseLong(trigger.get("id").toString()));
            assertEquals(
                    LocalDateTime.of(2026, 11, 23, 0, 0),
                    f.schedules.legalNext(row, LocalDateTime.of(2026, 11, 21, 12, 0)));
        }
    }

    @Test
    void disabledCalendarKeepsDueCursorAndResumeAppliesOriginalMisfire() {
        try (Fixture f = new Fixture()) {
            var calendar = f.schedules.saveCalendar(
                    null, Map.of("name", "Paused calendar", "timezone", "UTC", "enabled", false), 42);
            long calendarId = Long.parseLong(calendar.get("id").toString()),
                    definition = f.addDefinition("calendar-resume");
            var trigger = f.schedules.saveTrigger(
                    definition,
                    null,
                    Map.of(
                            "expectedDefinitionVersion",
                            1,
                            "name",
                            "Due",
                            "type",
                            "CRON",
                            "expression",
                            "0 * * * * *",
                            "timezone",
                            "UTC",
                            "status",
                            "ACTIVE",
                            "calendarId",
                            Long.toString(calendarId),
                            "misfirePolicy",
                            "FIRE_ONCE"),
                    42);
            long triggerId = Long.parseLong(trigger.get("id").toString());
            LocalDateTime original =
                    f.schedules.now().minusMinutes(5).withSecond(0).withNano(0);
            f.jdbc.update("UPDATE job_trigger SET next_fire_at=? WHERE id=?", original, triggerId);
            assertEquals(0, f.kernel.materializeDue(100));
            assertEquals(original, f.schedules.requireTrigger(triggerId).getNextFireAt());
            f.schedules.saveCalendar(
                    calendarId,
                    Map.of("expectedVersion", 1, "name", "Paused calendar", "timezone", "UTC", "enabled", true),
                    42);
            assertEquals(original, f.schedules.requireTrigger(triggerId).getNextFireAt());
            assertTrue(f.kernel.materializeDue(100) > 0);
        }
    }

    @Test
    void calendarPreviewHashIsCanonicalAndBoundToCalendarIdentity() {
        try (Fixture f = new Fixture()) {
            long first = Long.parseLong(f.schedules
                    .saveCalendar(null, Map.of("name", "One", "timezone", "UTC"), 42)
                    .get("id")
                    .toString());
            long second = Long.parseLong(f.schedules
                    .saveCalendar(null, Map.of("name", "Two", "timezone", "UTC"), 42)
                    .get("id")
                    .toString());
            var before = f.schedules.previewDates(first, List.of("2026-12-02", "2026-12-01"), "ALLOW");
            var reordered = f.schedules.previewDates(first, List.of("2026-12-01", "2026-12-02"), "ALLOW");
            assertEquals(before.get("contentHash"), reordered.get("contentHash"));
            assertFalse(before.get("contentHash")
                    .equals(f.schedules
                            .previewDates(second, List.of("2026-12-01", "2026-12-02"), "ALLOW")
                            .get("contentHash")));
        }
    }

    @Test
    void fixedDelayResetAnchorRejectsLateOldPeriodTerminalPointerAdvance() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("reset-delay");
            var created = f.schedules.saveTrigger(
                    definition,
                    null,
                    Map.of(
                            "expectedDefinitionVersion",
                            1,
                            "name",
                            "Delay",
                            "type",
                            "FIXED_DELAY",
                            "intervalSeconds",
                            60,
                            "timezone",
                            "UTC",
                            "status",
                            "ACTIVE",
                            "anchorAt",
                            java.time.Instant.now().minusSeconds(1).toString()),
                    42);
            long id = Long.parseLong(created.get("id").toString());
            assertEquals(1, f.kernel.materializeDue(100));
            var old = f.schedules.requireTrigger(id);
            long oldExecution = Long.parseLong(old.getLastExecutionRef());
            f.schedules.transitionTrigger(id, old.getVersion(), "RESET_ANCHOR", 42);
            LocalDateTime reset = f.schedules.requireTrigger(id).getNextFireAt();
            int version = ((Number) f.adminService.get(oldExecution).get("version")).intValue();
            f.adminService.cancel(
                    oldExecution, new JobExecutionAdminService.Command("old-late-cancel", version, "late close"), 42);
            assertEquals(reset, f.schedules.requireTrigger(id).getNextFireAt());
            assertFalse(f.schedules.requireTrigger(id).getDelayPending());
        }
    }

    @Test
    void sourceRetryPreservesFrozenConfigurationAndReplaysBeforeLiveVersionChecks() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("source-retry");
            var original = f.kernel.enqueue(
                    definition,
                    new JobExecutionKernel.ManualRequest("original-intent", 1, Map.of("workflow", "old"), null, null));
            long source = Long.parseLong(original.executionId());
            f.adminService.cancel(source, new JobExecutionAdminService.Command("stop-source", 1, null), 42);
            int version = ((Number) f.adminService.get(source).get("version")).intValue();
            f.jdbc.update(
                    "UPDATE job_definition SET params_json=?,version=version+1 WHERE id=?",
                    JsonMapper.builder().build().writeValueAsString(Map.of("workflow", "new")),
                    definition);
            var command = new JobExecutionAdminService.Command("new-retry-intent", version, "retry original day");
            var child = f.adminService.retry(source, command, 42, "SOURCE");
            long childId = Long.parseLong(child.executionId());
            assertFalse(child.duplicateRequest());
            assertEquals(
                    source,
                    f.jdbc.queryForObject(
                            "SELECT retry_of_execution_id FROM job_execution WHERE id=?", Long.class, childId));
            assertEquals(
                    f.jdbc.queryForObject("SELECT snapshot_json FROM job_execution WHERE id=?", String.class, source),
                    f.jdbc.queryForObject("SELECT snapshot_json FROM job_execution WHERE id=?", String.class, childId));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT definition_version FROM job_execution WHERE id=?", Integer.class, childId));
            f.jdbc.update("UPDATE job_execution SET version=version+? WHERE id=?", 1, source);
            f.jdbc.update("UPDATE job_definition SET status='PAUSED',version=version+? WHERE id=?", 1, definition);
            var replay = f.adminService.retry(
                    source,
                    new JobExecutionAdminService.Command(
                            command.requestId(), version, "reason is not request identity"),
                    42,
                    "SOURCE");
            assertTrue(replay.duplicateRequest());
            assertEquals(child.executionId(), replay.executionId());
            assertEquals(
                    "JOB_REQUEST_ID_CONFLICT",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.retry(
                                            source,
                                            new JobExecutionAdminService.Command(
                                                    command.requestId(), version + 1, null),
                                            42,
                                            "SOURCE"))
                            .getErrorCode());
            assertEquals(
                    1,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event WHERE action='RERUN'", Integer.class));
        }
    }

    @Test
    void sourceRetryRejectsOriginalIdentityExpiredBusinessDayAndNonRetryableStates() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("retry-gates");
            long source = Long.parseLong(f.kernel
                    .enqueue(definition, new JobExecutionKernel.ManualRequest("original", 1, null, null, null))
                    .executionId());
            assertEquals(
                    "JOB_EXECUTION_NOT_RETRYABLE",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.retry(
                                            source,
                                            new JobExecutionAdminService.Command("ready-retry", 1, null),
                                            42,
                                            "SOURCE"))
                            .getErrorCode());
            f.adminService.cancel(source, new JobExecutionAdminService.Command("cancel", 1, null), 42);
            int version = ((Number) f.adminService.get(source).get("version")).intValue();
            assertEquals(
                    "NEW_REQUEST_ID_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.retry(
                                            source,
                                            new JobExecutionAdminService.Command("original", version, null),
                                            42,
                                            "SOURCE"))
                            .getErrorCode());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.adminService.retry(
                            source, new JobExecutionAdminService.Command("latest", version, null), 42, "LATEST"));
            f.jdbc.update(
                    "UPDATE job_execution SET business_date='2000-01-01',snapshot_json=(snapshot_json::jsonb || ?::jsonb)::text WHERE id=?",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of("businessRunBefore", "2000-01-02T00:00:00Z")),
                    source);
            assertEquals(
                    "EXECUTION_EXPIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.retry(
                                            source,
                                            new JobExecutionAdminService.Command("expired", version, null),
                                            42,
                                            "SOURCE"))
                            .getErrorCode());
            for (String state : List.of("UNKNOWN", "SUCCEEDED", "RUNNING")) {
                f.jdbc.update("UPDATE job_execution SET state=? WHERE id=?", state, source);
                assertEquals(
                        "JOB_EXECUTION_NOT_RETRYABLE",
                        assertThrows(
                                        BusinessException.class,
                                        () -> f.adminService.retry(
                                                source,
                                                new JobExecutionAdminService.Command("invalid-" + state, version, null),
                                                42,
                                                "SOURCE"))
                                .getErrorCode());
            }
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution", Integer.class));
        }
    }

    @Test
    void retryCreatesOneChildAcrossConnectionsAndAuditFailureRollsBackItsReceipt() throws Exception {
        try (Fixture f = new Fixture();
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            long definition = f.addDefinition("retry-concurrency");
            long source = Long.parseLong(f.kernel
                    .enqueue(definition, new JobExecutionKernel.ManualRequest("source", 1, null, null, null))
                    .executionId());
            f.adminService.cancel(source, new JobExecutionAdminService.Command("cancel", 1, null), 42);
            int version = ((Number) f.adminService.get(source).get("version")).intValue();
            var request = new JobExecutionAdminService.Command("shared-retry", version, null);
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var a = callers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.adminService.retry(source, request, 42, "SOURCE");
            });
            var b = callers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.adminService.retry(source, request, 42, "SOURCE");
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(
                    a.get(10, TimeUnit.SECONDS).executionId(),
                    b.get(10, TimeUnit.SECONDS).executionId());
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution", Integer.class));
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_dedup", Integer.class));
            assertEquals(
                    1,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event WHERE action='RERUN'", Integer.class));
            f.jdbc.execute(
                    "ALTER TABLE job_audit_event ADD CONSTRAINT reject_rerun CHECK(action <> 'RERUN') NOT VALID");
            assertThrows(
                    org.springframework.dao.DataIntegrityViolationException.class,
                    () -> f.adminService.retry(
                            source,
                            new JobExecutionAdminService.Command("rollback-retry", version, null),
                            42,
                            "SOURCE"));
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution", Integer.class));
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_dedup", Integer.class));
        }
    }

    @Test
    void retryRenewsExecutionTimeoutButNeverExtendsFrozenBusinessWindow() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("retry-deadline");
            long source = Long.parseLong(f.kernel
                    .enqueue(definition, new JobExecutionKernel.ManualRequest("source", 1, null, null, null))
                    .executionId());
            f.adminService.cancel(source, new JobExecutionAdminService.Command("cancel", 1, null), 42);
            int version = ((Number) f.adminService.get(source).get("version")).intValue();
            f.jdbc.update("UPDATE job_execution SET deadline_at='2000-01-01' WHERE id=?", source);
            var fresh = f.adminService.retry(
                    source, new JobExecutionAdminService.Command("new-timeout", version, null), 42, "SOURCE");
            assertEquals(
                    Boolean.TRUE,
                    f.jdbc.queryForObject(
                            "SELECT deadline_at > CURRENT_TIMESTAMP AT TIME ZONE 'UTC' FROM job_execution WHERE id=?",
                            Boolean.class,
                            Long.parseLong(fresh.executionId())));
            LocalDateTime end = f.jdbc.queryForObject(
                    "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC' + INTERVAL '5 minutes'", LocalDateTime.class);
            f.jdbc.update(
                    "UPDATE job_execution SET business_date=CURRENT_DATE,snapshot_json=(snapshot_json::jsonb || ?::jsonb)::text WHERE id=?",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of(
                                    "businessRunBefore",
                                    end.toInstant(java.time.ZoneOffset.UTC).toString())),
                    source);
            var bounded = f.adminService.retry(
                    source, new JobExecutionAdminService.Command("bounded-timeout", version, null), 42, "SOURCE");
            assertEquals(
                    end,
                    f.jdbc.queryForObject(
                            "SELECT deadline_at FROM job_execution WHERE id=?",
                            LocalDateTime.class,
                            Long.parseLong(bounded.executionId())));
        }
    }

    @Test
    void retrySharesManualIdentityProtectsLiveGenerationsAndRetainsTombstoneReceipts() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("retry-generations");
            long source = Long.parseLong(f.kernel
                    .enqueue(definition, new JobExecutionKernel.ManualRequest("original", 1, null, null, null))
                    .executionId());
            f.adminService.cancel(source, new JobExecutionAdminService.Command("cancel-source", 1, null), 42);
            int version = ((Number) f.adminService.get(source).get("version")).intValue();
            var command = new JobExecutionAdminService.Command("shared-identity", version, "rerun");
            var first = f.adminService.retry(source, command, 42, null);
            assertEquals(
                    "JOB_REQUEST_ID_CONFLICT",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.kernel.enqueue(
                                            definition,
                                            new JobExecutionKernel.ManualRequest(
                                                    command.requestId(), 1, null, null, null)))
                            .getErrorCode());
            f.jdbc.update(
                    "UPDATE job_dedup SET window_expires_at='2000-01-01' WHERE execution_ref=?", first.executionId());
            var protectedReceipt = f.adminService.retry(source, command, 42, "SOURCE");
            assertTrue(protectedReceipt.duplicateRequest());
            assertTrue(protectedReceipt.dedupProtected());
            assertEquals(first.executionId(), protectedReceipt.executionId());
            assertEquals(
                    "JOB_REQUEST_ID_ACTIVE",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.retry(
                                            source,
                                            new JobExecutionAdminService.Command(
                                                    command.requestId(), version + 1, null),
                                            42,
                                            "SOURCE"))
                            .getErrorCode());
            f.adminService.cancel(
                    Long.parseLong(first.executionId()),
                    new JobExecutionAdminService.Command("cancel-first", 1, null),
                    42);
            var next = f.adminService.retry(source, command, 42, "SOURCE");
            assertFalse(next.duplicateRequest());
            assertNotEquals(first.executionId(), next.executionId());
            assertNotEquals(first.dedupGeneration(), next.dedupGeneration());
            f.jdbc.update("UPDATE job_dedup SET execution_id=NULL WHERE execution_ref=?", next.executionId());
            var tombstone = f.adminService.retry(source, command, 42, "SOURCE");
            assertTrue(tombstone.duplicateRequest());
            assertFalse(tombstone.detailsRetained());
            assertEquals(next.executionId(), tombstone.executionId());
            f.jdbc.update("DELETE FROM job_dedup WHERE execution_ref=?", Long.toString(source));
            assertEquals(
                    "NEW_REQUEST_ID_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.adminService.retry(
                                            source,
                                            new JobExecutionAdminService.Command("original", version, null),
                                            42,
                                            "SOURCE"))
                            .getErrorCode());
        }
    }

    @Test
    void disabledResourceStopsNewRequestsButAllowsRecordingACompletedAttempt() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("disabled-after-request");
            f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("completed", 1, null, null, null));
            var lease = f.kernel.claim("live-node").orElseThrow();
            var context = f.kernel.contextFor(lease);
            context.beforeRead();
            assertTrue(f.jdbc.update("UPDATE job_resource SET enabled=false") > 0);
            assertThrows(com.astral.job.api.JobGateException.class, context::beforeRead);
            f.kernel.complete(lease, successful());
            assertEquals(
                    "SUCCEEDED",
                    f.jdbc.queryForObject(
                            "SELECT state FROM job_execution WHERE id=?", String.class, lease.executionId()));
        }
    }

    @Test
    void circuitOpensBlocksAndRecoversThroughAPersistentProbe() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("circuit-integration");
            f.jdbc.update(
                    "UPDATE job_definition SET policy_json=? WHERE id=?",
                    "{\"circuit\":{\"failureThreshold\":2,\"cooldownSeconds\":1}}",
                    definition);
            JobResult failed = new JobResult(
                    JobResult.Outcome.FINAL_FAILURE, "REMOTE_FAILURE", "NETWORK", null, Map.of(), Map.of());
            for (int i = 0; i < 2; i++) {
                f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("failure-" + i, 1, null, null, null));
                f.kernel.complete(f.kernel.claim("failing-node").orElseThrow(), failed);
            }
            long id = f.jdbc.queryForObject("SELECT id FROM job_circuit WHERE definition_id=?", Long.class, definition);
            assertEquals("OPEN", f.circuits.read(id).state());
            var receipt =
                    f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("probe", 1, null, null, null));
            assertTrue(f.kernel.claim("blocked-node").isEmpty());
            f.jdbc.update("UPDATE job_circuit SET next_probe_at='2000-01-01' WHERE id=?", id);
            f.jdbc.update(
                    "UPDATE job_execution SET next_check_at='2000-01-01' WHERE id=?",
                    Long.parseLong(receipt.executionId()));
            f.kernel.maintain(100);
            var lease = f.kernel.claim("probe-node").orElseThrow();
            assertEquals("HALF_OPEN", f.circuits.read(id).state());
            f.kernel.complete(lease, successful());
            assertEquals("CLOSED", f.circuits.read(id).state());
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_outbox WHERE event_type='jobCircuitOpened'", Integer.class));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_outbox WHERE event_type='jobCircuitRecovered'", Integer.class));
            assertTrue(f.jdbc.queryForObject(
                            "SELECT payload_json FROM job_outbox WHERE event_type='jobCircuitOpened'", String.class)
                    .contains("retention"));
        }
    }

    @Test
    void concurrentNodesRespectSharedHalfOpenProbeCapacity() throws Exception {
        JobOwnerPolicy owner = new JobOwnerPolicy() {
            @Override
            public String namespace() {
                return "system";
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void authorize(String action, long definitionId) {}

            @Override
            public void validateParameters(Map<String, Object> parameters) {}

            @Override
            public void checkBeforeExternalAction(JobContext context) {}

            @Override
            public com.astral.job.api.JobCircuitScope circuitScope(JobContext context) {
                return com.astral.job.api.JobCircuitScope.resource("system", "shared-probe-test");
            }

            @Override
            public Map<String, Object> circuitPolicy(
                    com.astral.job.api.JobCircuitScope scope,
                    JobContext context,
                    Map<String, Object> definitionPolicy) {
                return Map.of(
                        "failureThreshold", 1, "cooldownSeconds", 1, "halfOpenPermits", 2, "recoverySuccesses", 2);
            }
        };
        try (Fixture f = new Fixture(new FixtureHandler(), List.of(owner));
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            long first = f.addDefinition("shared-circuit-failure");
            f.kernel.enqueue(first, new JobExecutionKernel.ManualRequest("failed", 1, null, null, null));
            f.kernel.complete(
                    f.kernel.claim("failing-node").orElseThrow(),
                    new JobResult(
                            JobResult.Outcome.FINAL_FAILURE, "REMOTE_FAILURE", "NETWORK", null, Map.of(), Map.of()));
            long circuit = f.jdbc.queryForObject("SELECT id FROM job_circuit", Long.class);
            assertEquals("OPEN", f.circuits.read(circuit).state());
            for (int i = 0; i < 4; i++) {
                long definition = f.addDefinition("shared-probe-" + i);
                f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("probe", 1, null, null, null));
            }
            f.jdbc.update("UPDATE job_circuit SET next_probe_at='2000-01-01' WHERE id=?", circuit);
            var ready = new CountDownLatch(4);
            var start = new CountDownLatch(1);
            var claimed = new java.util.concurrent.ConcurrentLinkedQueue<JobExecutionKernel.Lease>();
            var calls = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 4; i++) {
                String node = "probe-node-" + i;
                calls.add(workers.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    for (int pass = 0; pass < 3; pass++) f.kernel.claim(node).ifPresent(claimed::add);
                    return null;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (var call : calls) call.get(15, TimeUnit.SECONDS);
            // Lock contention may postpone a candidate, but a later node still cannot exceed the shared cap.
            for (int pass = 0; pass < 3; pass++) f.kernel.claim("later-node").ifPresent(claimed::add);
            assertEquals(2, claimed.size());
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_circuit", Integer.class));
            assertEquals("HALF_OPEN", f.circuits.read(circuit).state());
            assertEquals(2, f.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_permit p
                            JOIN job_resource r ON r.id=p.resource_id
                            WHERE r.kind='CIRCUIT' AND p.state IN ('ACTIVE','QUARANTINED')
                            """, Integer.class));
            for (var lease : claimed) f.kernel.complete(lease, successful());
            assertEquals("CLOSED", f.circuits.read(circuit).state());
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_permit WHERE state IN ('ACTIVE','QUARANTINED')", Integer.class));
        }
    }

    @Test
    void lostHalfOpenProbeRevokesItsCycleButKeepsThePhysicalPermitQuarantined() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("lost-probe");
            f.jdbc.update(
                    "UPDATE job_definition SET concurrency_policy='PARALLEL',max_parallel=4,policy_json=? WHERE id=?",
                    "{\"circuit\":{\"failureThreshold\":1,\"cooldownSeconds\":1}}",
                    definition);
            f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("failed", 1, null, null, null));
            f.kernel.complete(
                    f.kernel.claim("failing-node").orElseThrow(),
                    new JobResult(
                            JobResult.Outcome.FINAL_FAILURE, "REMOTE_FAILURE", "NETWORK", null, Map.of(), Map.of()));
            long circuit =
                    f.jdbc.queryForObject("SELECT id FROM job_circuit WHERE definition_id=?", Long.class, definition);
            f.jdbc.update("UPDATE job_circuit SET next_probe_at='2000-01-01' WHERE id=?", circuit);
            f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("probe", 1, null, null, null));
            var lease = f.kernel.claim("lost-node").orElseThrow();
            long cycle = f.circuits.read(circuit).cycleEpoch();
            f.jdbc.update("UPDATE job_execution SET lease_until='2000-01-01' WHERE id=?", lease.executionId());
            assertEquals(1, f.kernel.maintain(100));
            assertEquals("OPEN", f.circuits.read(circuit).state());
            assertEquals(cycle + 1, f.circuits.read(circuit).cycleEpoch());
            assertEquals(1, f.circuits.read(circuit).failures());
            assertEquals(
                    "UNKNOWN",
                    f.jdbc.queryForObject(
                            "SELECT state FROM job_execution WHERE id=?", String.class, lease.executionId()));
            assertEquals(1, f.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_permit p
                            JOIN job_resource r ON r.id=p.resource_id
                            WHERE r.kind='CIRCUIT' AND p.state='QUARANTINED'
                            """, Integer.class));
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.kernel.complete(lease, successful()))
                            .getErrorCode());
            f.jdbc.update("UPDATE job_circuit SET next_probe_at='2000-01-01' WHERE id=?", circuit);
            f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("replacement", 1, null, null, null));
            assertTrue(f.kernel.claim("replacement-node").isEmpty());
            assertEquals(
                    0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_permit WHERE state='ACTIVE'", Integer.class));
        }
    }

    @Test
    void oldCircuitPolicyClaimCannotAffectNewPolicyCountersOrIssueNewRequests() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("circuit-policy-fence");
            var scope = com.astral.job.api.JobCircuitScope.definition("system", definition);
            var oldPolicy = JobCircuitService.Policy.from(Map.of("failureThreshold", 2));
            var old = f.transaction.execute(tx -> {
                var binding = f.circuits.bind(scope, oldPolicy);
                f.circuits.lockProbeResource(binding);
                return f.circuits.admit(binding);
            });
            var changed = JobCircuitService.Policy.from(Map.of("failureThreshold", 3));
            f.transaction.executeWithoutResult(tx -> {
                var binding = f.circuits.bind(scope, changed);
                f.circuits.lockProbeResource(binding);
                f.circuits.lock(binding);
                f.circuits.recordResult(
                        binding,
                        Map.of("circuit", old.checkpoint()),
                        new JobResult(JobResult.Outcome.FINAL_FAILURE, "FAIL", "NETWORK", null, Map.of(), Map.of()),
                        false,
                        false);
                f.circuits.recordResult(binding, Map.of("circuit", old.checkpoint()), successful(), false, false);
                f.circuits.probeOwnerLost(binding, Map.of("circuit", old.checkpoint()));
                assertThrows(
                        com.astral.job.api.JobGateException.class,
                        () -> f.circuits.checkRequest(binding, Map.of("circuit", old.checkpoint())));
            });
            var state = f.circuits.read(old.binding().id());
            assertEquals(0, state.failures());
            assertEquals("CLOSED", state.state());
            assertEquals(2, state.policyVersion());
        }
    }

    @Test
    void expiredCircuitFailureWindowGetsANewStartTime() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("circuit-window");
            var scope = com.astral.job.api.JobCircuitScope.definition("system", definition);
            var policy = JobCircuitService.Policy.from(Map.of("failureThreshold", 2, "failureWindowSeconds", 60));
            var old = f.transaction.execute(tx -> {
                var binding = f.circuits.bind(scope, policy);
                f.circuits.lockProbeResource(binding);
                return f.circuits.admit(binding);
            });
            f.jdbc.update(
                    "UPDATE job_circuit SET consecutive_failures=1,window_started_at='2000-01-01' WHERE id=?",
                    old.binding().id());
            JobResult failed =
                    new JobResult(JobResult.Outcome.FINAL_FAILURE, "FAIL", "NETWORK", null, Map.of(), Map.of());
            for (int i = 0; i < 2; i++)
                f.transaction.executeWithoutResult(tx -> {
                    var binding = f.circuits.bind(scope, policy);
                    f.circuits.lockProbeResource(binding);
                    f.circuits.lock(binding);
                    f.circuits.recordResult(binding, Map.of("circuit", old.checkpoint()), failed, false, false);
                });
            assertEquals("OPEN", f.circuits.read(old.binding().id()).state());
        }
    }

    @Test
    void terminalOutboxFreezesRetentionAndCreatesFailureAggregationBucket() {
        try (Fixture f = new Fixture()) {
            long definition = f.addDefinition("alert-retention");
            f.jdbc.update(
                    "UPDATE job_definition SET policy_json=? WHERE id=?",
                    "{\"retention\":{\"dedupDays\":7}}",
                    definition);
            f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("alert", 1, null, null, null));
            f.kernel.complete(
                    f.kernel.claim("alert-node").orElseThrow(),
                    new JobResult(
                            JobResult.Outcome.FINAL_FAILURE,
                            "REMOTE_FAILURE",
                            "REMOTE_SERVICE",
                            null,
                            Map.of(),
                            Map.of()));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_alert_bucket", Integer.class));
            String payload = f.jdbc.queryForObject(
                    "SELECT payload_json FROM job_outbox WHERE event_type='EXECUTION_FAILED'", String.class);
            assertTrue(payload.contains("retention"));
            assertTrue(payload.contains("dedupDays"));
            assertTrue(payload.contains("settingsVersion"));
        }
    }

    private static JobResult successful() {
        return new JobResult(JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true));
    }

    @Test
    void retentionDeletesExpiredDetailsButPreservesPermanentReceiptsAndIndependentAudit() {
        try (Fixture f = new Fixture()) {
            long expired = retentionFixture(f, "retention-expired");
            long permanent = retentionFixture(f, "retention-permanent");
            f.jdbc.update(
                    "UPDATE job_execution SET retention_snapshot_json=jsonb_set(retention_snapshot_json::jsonb,'{executionDays}','0')::text WHERE id=?",
                    permanent);
            f.jdbc.update("UPDATE job_dedup SET window_expires_at=NULL WHERE execution_id=?", expired);
            var page = f.retention.cleanupExecutions(null, 100);
            assertEquals(1, page.deleted());
            assertEquals(0, page.failed());
            assertFalse(page.hasMore());
            assertEquals(
                    0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution WHERE id=?", Integer.class, expired));
            assertEquals(
                    1,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution WHERE id=?", Integer.class, permanent));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_dedup WHERE execution_ref=? AND execution_id IS NULL AND window_expires_at IS NULL",
                            Integer.class,
                            Long.toString(expired)));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='RETENTION_DELETE' AND target_ref=?",
                            Integer.class,
                            Long.toString(expired)));
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_attempt WHERE execution_id=?", Integer.class, expired));
        }
    }

    @Test
    void retentionProtectsUnknownPendingDeliveryAndUnconfirmedArtifactDeletion() {
        try (Fixture f = new Fixture()) {
            long unknown = retentionFixture(f, "retention-unknown");
            long pending = retentionFixture(f, "retention-pending");
            long artifact = retentionFixture(f, "retention-artifact");
            f.jdbc.update("UPDATE job_execution SET state='UNKNOWN' WHERE id=?", unknown);
            f.jdbc.update(
                    "UPDATE job_outbox SET state='PENDING',finished_at=NULL WHERE aggregate_type='JOB_EXECUTION' AND aggregate_id=?",
                    pending);
            f.jdbc.update("""
                    INSERT INTO job_artifact(
                        id,artifact_key,execution_id,attempt_id,owner_namespace,mime,size_bytes,sha256,
                        state,create_time,update_time)
                    SELECT 900001,'retention-proof',e.id,a.id,'system','image/png',1,repeat('0',64),
                           'DELETING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
                    FROM job_execution e
                    JOIN job_attempt a ON a.execution_id=e.id
                    WHERE e.id=? LIMIT 1
                    """, artifact);
            var page = f.retention.cleanupExecutions(null, 100);
            assertEquals(3, page.protectedCount());
            assertEquals(0, page.deleted());
            assertEquals(0, page.failed());
            f.jdbc.update("UPDATE job_artifact SET state='DELETED' WHERE execution_id=?", artifact);
            var nextPass = f.retention.cleanupExecutions(null, 100);
            assertEquals(1, nextPass.deleted());
            assertEquals(2, nextPass.protectedCount());
            assertEquals(0, nextPass.failed());
        }
    }

    @Test
    void failedRetentionCandidateRollsBackAuditAndDoesNotAdvanceItsCursor() {
        try (Fixture f = new Fixture()) {
            long first = retentionFixture(f, "retention-first");
            long second = retentionFixture(f, "retention-second");
            // Fixture uses a new connection per statement; keep this helper in its isolated schema.
            f.jdbc.execute("CREATE TABLE retention_blocked_ids(id bigint)");
            f.jdbc.update("INSERT INTO retention_blocked_ids(id) VALUES (?)", second);
            f.jdbc.execute("""
                    CREATE FUNCTION block_retention_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF EXISTS (SELECT 1 FROM retention_blocked_ids WHERE id=OLD.id) THEN
                            RAISE EXCEPTION 'fixture retention failure';
                        END IF;
                        RETURN OLD;
                    END $$
                    """);
            f.jdbc.execute(
                    "CREATE TRIGGER block_retention_delete BEFORE DELETE ON job_execution FOR EACH ROW EXECUTE FUNCTION block_retention_delete()");
            var failed = f.retention.cleanupExecutions(null, 100);
            assertEquals(1, failed.deleted());
            assertEquals(1, failed.failed());
            assertEquals(first, failed.nextCursor().id());
            assertTrue(failed.hasMore());
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='RETENTION_DELETE' AND target_ref=?",
                            Integer.class,
                            Long.toString(second)));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_dedup WHERE execution_id=?", Integer.class, second));
            f.jdbc.execute("DROP TRIGGER block_retention_delete ON job_execution");
            var retried = f.retention.cleanupExecutions(failed.nextCursor(), 100);
            assertEquals(1, retried.deleted());
            assertEquals(0, retried.failed());
            assertFalse(retried.hasMore());
        }
    }

    @Test
    void retentionPreviewUsesTheSameProtectionChecksWithoutMutatingRows() {
        try (Fixture f = new Fixture()) {
            long eligible = retentionFixture(f, "preview-eligible");
            long protectedId = retentionFixture(f, "preview-protected");
            f.jdbc.update("UPDATE job_execution SET state='UNKNOWN',has_pending_effects=TRUE WHERE id=?", protectedId);
            int auditBefore = f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class);
            var first = f.retention.previewExecutions(null, 1);
            assertEquals(1, first.scanned());
            assertEquals(1, first.eligible());
            assertEquals(0, first.failed());
            assertEquals(eligible, first.nextCursor().id());
            assertNotNull(first.earliestCutoff());
            assertTrue(first.hasMore());
            var second = f.retention.previewExecutions(first.nextCursor(), 1);
            assertEquals(0, second.eligible());
            assertEquals(1, second.protectedCount());
            assertEquals(0, second.failed());
            assertFalse(second.hasMore());
            assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution", Integer.class));
            assertEquals(
                    2,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_dedup WHERE execution_id IS NOT NULL", Integer.class));
            assertEquals(auditBefore, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
        }
    }

    @Test
    void retentionStopsBeforeTheNextCandidateWhenItsRuntimeFenceIsLost() {
        try (Fixture f = new Fixture()) {
            long first = retentionFixture(f, "fence-first");
            long second = retentionFixture(f, "fence-second");
            var checks = new java.util.concurrent.atomic.AtomicInteger();
            var failure = assertThrows(
                    BusinessException.class,
                    () -> f.retention.cleanupExecutions(null, 100, () -> {
                        if (checks.incrementAndGet() == 3) throw new BusinessException("JOB_LEASE_LOST");
                    }));
            assertEquals("JOB_LEASE_LOST", failure.getErrorCode());
            assertEquals(
                    0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution WHERE id=?", Integer.class, first));
            assertEquals(
                    1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_execution WHERE id=?", Integer.class, second));
            var retry = f.retention.cleanupExecutions(null, 100);
            assertEquals(1, retry.deleted());
            assertEquals(0, retry.failed());
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='RETENTION_DELETE' AND target_ref=?",
                            Integer.class,
                            Long.toString(first)));
        }
    }

    private static long retentionFixture(Fixture f, String code) {
        long definition = f.addDefinition(code);
        var receipt = f.kernel.enqueue(definition, new JobExecutionKernel.ManualRequest("expire", 1, null, null, null));
        long id = Long.parseLong(receipt.executionId());
        f.kernel.complete(
                f.kernel.claim("retention-fixture").orElseThrow(),
                new JobResult(JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true)));
        org.awaitility.Awaitility.await()
                .atMost(java.time.Duration.ofSeconds(3))
                .untilAsserted(() -> assertEquals(
                        "CLOSED",
                        f.jdbc.queryForObject("SELECT log_state FROM job_execution WHERE id=?", String.class, id)));
        f.jdbc.update("UPDATE job_execution SET finished_at='2000-01-01' WHERE id=?", id);
        f.jdbc.update("UPDATE job_run_log SET expires_at='2000-01-02' WHERE execution_id=?", id);
        f.jdbc.update(
                "UPDATE job_outbox SET state='SENT',finished_at=CURRENT_TIMESTAMP WHERE aggregate_type='JOB_EXECUTION' AND aggregate_id=?",
                id);
        return id;
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_kernel_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JobExecutionKernel kernel;
        private final JobDefinitionMapper definitions;
        private final JobResourceMapper resources;
        private final JobRunLogMapper runLogs;
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        private final JobSettingsService settings;
        private final JobDefinitionService definitionService;
        private final JobExecutionAdminService adminService;
        private final JobScheduleService schedules;
        private final JobCircuitService circuits;
        private final com.astral.job.retention.JobRetentionService retention;
        private final org.springframework.transaction.support.TransactionTemplate transaction;

        private Fixture() {
            this(new FixtureHandler());
        }

        private Fixture(JobHandler handler) {
            this(handler, List.of());
        }

        private Fixture(JobHandler handler, List<JobOwnerPolicy> policies) {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                new ResourceDatabasePopulator(new FileSystemResource(Path.of(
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
                jdbc.execute("""
                        CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128) UNIQUE NOT NULL,
                        config_name VARCHAR(128) NOT NULL,config_value TEXT,config_type INTEGER,description VARCHAR(256),
                        create_time TIMESTAMP,update_time TIMESTAMP)
                        """);
                jdbc.execute(
                        "CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code VARCHAR(64));CREATE TABLE sys_dict_data(id BIGINT PRIMARY KEY,dict_type_id BIGINT,dict_value VARCHAR(64),dict_label VARCHAR(128),dict_sort INT,status INT);CREATE TABLE sequence_segment(id BIGSERIAL,biz_key VARCHAR(128) UNIQUE,min_value BIGINT,max_value BIGINT,current_max_value BIGINT,step INT,version INT,update_time TIMESTAMP)");
                try {
                    jdbc.execute(java.nio.file.Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261119002__job_checkin_constraints.sql")));
                    jdbc.execute(java.nio.file.Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261120004__job_circuit_ownership.sql")));
                } catch (java.io.IOException missing) {
                    throw new IllegalStateException("Circuit migration missing", missing);
                }
                var config = new MybatisConfiguration();
                config.setEnvironment(
                        new Environment("job-kernel-test", new SpringManagedTransactionFactory(), source));
                config.setMapUnderscoreToCamelCase(true);
                var ids = new AtomicLong(1_000_000);
                GlobalConfigUtils.setGlobalConfig(
                        config,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(MetaObject row) {
                                        LocalDateTime now = jdbc.queryForObject(
                                                "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                                        if (row.getValue("id") == null) {
                                            row.setValue("id", ids.incrementAndGet());
                                        }
                                        if (row.hasSetter("createTime")) {
                                            row.setValue("createTime", now);
                                        }
                                        if (row.hasSetter("updateTime")) {
                                            row.setValue("updateTime", now);
                                        }
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {
                                        // The kernel's explicit UPDATEs use database time directly.
                                    }
                                }));
                config.addMapper(JobDefinitionMapper.class);
                config.addMapper(JobExecutionMapper.class);
                config.addMapper(JobDedupMapper.class);
                config.addMapper(JobAttemptMapper.class);
                config.addMapper(JobCircuitMapper.class);
                config.addMapper(JobAlertBucketMapper.class);
                config.addMapper(JobPermitMapper.class);
                config.addMapper(JobRunLogMapper.class);
                config.addMapper(JobOutboxMapper.class);
                config.addMapper(JobResourceMapper.class);
                config.addMapper(JobAuditEventMapper.class);
                config.addMapper(JobCommandReceiptMapper.class);
                config.addMapper(SysConfigMapper.class);
                config.addMapper(JobTriggerMapper.class);
                config.addMapper(JobCalendarMapper.class);
                config.addMapper(JobCalendarDateMapper.class);
                config.addMapper(JobDependencySubscriptionMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                definitions = session.getMapper(JobDefinitionMapper.class);
                resources = session.getMapper(JobResourceMapper.class);
                runLogs = session.getMapper(JobRunLogMapper.class);
                var tx = new DataSourceTransactionManager(source);
                transaction = new org.springframework.transaction.support.TransactionTemplate(tx);
                var serde = JsonMapper.builder().build();
                var registry = new JobHandlerRegistry(List.of(handler));
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, serde, validation.getValidator());
                settings = new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), serde, audit, tx);
                definitionService = new JobDefinitionService(
                        jdbc, tx, definitions, registry, policies, serde, validation.getValidator(), audit, settings);
                schedules = new JobScheduleService(
                        jdbc,
                        tx,
                        session.getMapper(JobTriggerMapper.class),
                        session.getMapper(JobCalendarMapper.class),
                        session.getMapper(JobCalendarDateMapper.class),
                        session.getMapper(JobDependencySubscriptionMapper.class),
                        definitionService,
                        audit,
                        settings,
                        serde,
                        validation.getValidator());
                circuits = new JobCircuitService(
                        jdbc,
                        session.getMapper(JobCircuitMapper.class),
                        resources,
                        session.getMapper(JobOutboxMapper.class),
                        settings,
                        serde);
                var alerts = new JobAlertService(
                        jdbc,
                        session.getMapper(JobAlertBucketMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        serde,
                        tx);
                kernel = new JobExecutionKernel(
                        jdbc,
                        new DataSourceTransactionManager(source),
                        JsonMapper.builder().build(),
                        new JobHandlerRegistry(List.of(handler)),
                        policies,
                        definitions,
                        session.getMapper(JobExecutionMapper.class),
                        session.getMapper(JobDedupMapper.class),
                        session.getMapper(JobAttemptMapper.class),
                        session.getMapper(JobPermitMapper.class),
                        session.getMapper(JobRunLogMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        settings,
                        schedules,
                        circuits,
                        alerts);
                var retentionBeans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
                retentionBeans.registerSingleton("kernel", kernel);
                retention = new com.astral.job.retention.JobRetentionService(
                        jdbc,
                        tx,
                        retentionBeans.getBeanProvider(JobExecutionKernel.class),
                        policies,
                        List.of(),
                        audit,
                        settings,
                        serde);
                adminService = new JobExecutionAdminService(
                        jdbc,
                        session.getMapper(JobExecutionMapper.class),
                        session.getMapper(JobCommandReceiptMapper.class),
                        kernel,
                        settings,
                        audit,
                        serde,
                        tx,
                        policies);
            } catch (RuntimeException | AssertionError e) {
                close();
                throw e;
            }
        }

        long addDefinition(String code) {
            var d = new JobDefinition();
            d.setJobCode(code);
            d.setName(code);
            d.setOwnerNamespace("system");
            d.setHandlerType("FIXTURE");
            d.setStatus("ACTIVE");
            definitions.insert(d);
            return d.getId();
        }

        @Override
        public void close() {
            if (kernel != null) kernel.destroy();
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }

    private static class FixtureHandler implements JobHandler {
        @Override
        public String type() {
            return "FIXTURE";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return Map.of();
        }

        @Override
        public Set<Capability> capabilities() {
            return Set.of(Capability.RECONCILABLE);
        }

        @Override
        public void validate(Map<String, Object> parameters) {}

        @Override
        public JobResult execute(JobContext context) {
            return successful();
        }

        @Override
        public JobResult reconcile(JobContext context) {
            return successful();
        }
    }
}
