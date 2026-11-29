package com.astral.job.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobResult;
import com.astral.job.artifact.JobArtifactService;
import com.astral.job.config.JobPolicyRules;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Real Handler execution and durable checkpoint roundtrips; phase services are ports tested by their own real-PG suites. */
class JobRetentionHandlerPostgresTest {
    @Test
    void artifactCursorSurvivesHandlerReconstructionAndYield() {
        try (Fixture f = new Fixture()) {
            var firstCursor = new JobArtifactService.Cursor(f.old(), 100);
            f.answer = cursor -> new JobArtifactService.CleanupPage(1, 0, 1, 0, firstCursor, true, null);
            JobResult first = f.handler().execute(f.context());
            assertEquals(JobResult.Outcome.YIELD, first.outcome());
            assertEquals("ARTIFACTS", progress(first).get("phase"));
            f.persist(first);
            f.answer = cursor -> {
                assertEquals(firstCursor, cursor);
                return new JobArtifactService.CleanupPage(
                        1, 1, 0, 0, new JobArtifactService.Cursor(f.old(), 101), false, null);
            };
            JobResult next = f.handler().execute(f.context());
            assertEquals(JobResult.Outcome.YIELD, next.outcome());
            assertEquals("LOGS", progress(next).get("phase"));
            assertTrue(JobPolicyRules.object(progress(next).get("cursor")).isEmpty());
            assertEquals(2, f.seen.size());
            assertNull(f.seen.getFirst());
            assertEquals(firstCursor, f.seen.get(1));
        }
    }

    @Test
    void failedArtifactPageRetriesTheSamePersistedBoundary() {
        try (Fixture f = new Fixture()) {
            var boundary = new JobArtifactService.Cursor(f.old(), 50);
            f.answer = cursor -> new JobArtifactService.CleanupPage(1, 1, 0, 1, boundary, true, null);
            JobResult failed = f.handler().execute(f.context());
            assertEquals(JobResult.Outcome.RETRYABLE_FAILURE, failed.outcome());
            assertEquals("ARTIFACTS", progress(failed).get("phase"));
            f.persist(failed);
            f.answer = cursor -> {
                assertEquals(boundary, cursor);
                return new JobArtifactService.CleanupPage(
                        1, 1, 0, 0, new JobArtifactService.Cursor(f.old(), 51), false, null);
            };
            assertEquals("LOGS", progress(f.handler().execute(f.context())).get("phase"));
            assertEquals(boundary, f.seen.get(1));
        }
    }

    @Test
    void deferredArtifactRetryYieldsUntilExactUtcWakeupWithoutAdvancingPhase() {
        try (Fixture f = new Fixture()) {
            LocalDateTime retry = f.old().plusYears(10);
            f.answer = cursor -> new JobArtifactService.CleanupPage(1, 0, 0, 0, null, true, retry);
            JobResult result = f.handler().execute(f.context());
            assertEquals(JobResult.Outcome.YIELD, result.outcome());
            assertEquals(retry.toInstant(ZoneOffset.UTC), result.availableAt());
            assertEquals("ARTIFACTS", progress(result).get("phase"));
            assertTrue(JobPolicyRules.object(progress(result).get("cursor")).isEmpty());
        }
    }

    @Test
    void oneArtifactPageReceivesBoundedLimitAndTransactionFreeRuntimeFence() {
        try (Fixture f = new Fixture()) {
            f.answer = cursor -> new JobArtifactService.CleanupPage(
                    1, 1, 0, 0, new JobArtifactService.Cursor(f.old(), 1), false, null);
            JobResult result = f.handler().execute(f.context());
            assertEquals(1, f.limits.getFirst());
            assertEquals(1, f.seen.size());
            assertTrue(f.checks.get() >= 3);
            assertEquals(JobResult.Outcome.YIELD, result.outcome());
            assertEquals(
                    3L,
                    JobPolicyRules.object(JobPolicyRules.object(progress(result).get("totals"))
                                    .get("remainingDue"))
                            .get("ARTIFACTS"));
        }
    }

    @Test
    void lostRuntimeFenceAbortsBeforeTheHandlerReturnsAnotherCheckpoint() {
        try (Fixture f = new Fixture()) {
            f.answer = cursor -> {
                f.lost.set(true);
                throw new BusinessException("JOB_LEASE_LOST");
            };
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.handler().execute(f.context()))
                            .getErrorCode());
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_attempt WHERE checkpoint_json::jsonb->'handler' IS NOT NULL",
                            Integer.class));
        }
    }

    @Test
    void executionPhaseResumesItsDurableCursorAndAllIndependentPhasesComplete() {
        try (Fixture f = new Fixture()) {
            var cursor = new JobRetentionService.Cursor(f.old(), 200);
            f.saved("EXECUTIONS", Map.of("expiresAt", cursor.expiresAt().toString(), "id", cursor.id()));
            when(f.executions.cleanupExecutions(any(), anyInt(), any())).thenAnswer(call -> {
                assertEquals(cursor, call.getArgument(0));
                ((Runnable) call.getArgument(2)).run();
                return new JobRetentionService.Batch(1, 1, 0, 0, 0, cursor, false);
            });
            assertEquals(
                    "MANUAL_DEDUP", progress(f.handler().execute(f.context())).get("phase"));
            f.saved("AUDIT", Map.of());
            when(f.ledgers.page(anyString(), any(), anyInt(), anyBoolean(), any()))
                    .thenReturn(new JobRetentionLedgerService.Batch(0, 0, 0, 0, 0, null, false));
            JobResult last = f.handler().execute(f.context());
            assertEquals(JobResult.Outcome.SUCCESS, last.outcome());
            assertEquals(true, last.evidence().get("allPhasesVisited"));
        }
    }

    private static Map<String, Object> progress(JobResult result) {
        return JobPolicyRules.object(result.checkpoint().get("retention"));
    }

    private static final class Fixture implements AutoCloseable {
        final String schema =
                "retention_handler_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final JsonMapper json = JsonMapper.builder().build();
        final JobRetentionService executions = mock(JobRetentionService.class);
        final JobRetentionLedgerService ledgers = mock(JobRetentionLedgerService.class);
        final JobRetentionHistoryService history = mock(JobRetentionHistoryService.class);
        final JobArtifactService artifacts = mock(JobArtifactService.class);
        final StaticListableBeanFactory beans = new StaticListableBeanFactory();
        final AtomicInteger checks = new AtomicInteger();
        final AtomicBoolean lost = new AtomicBoolean();
        final List<JobArtifactService.Cursor> seen = new ArrayList<>();
        final List<Integer> limits = new ArrayList<>();
        Function<JobArtifactService.Cursor, JobArtifactService.CleanupPage> answer =
                cursor -> new JobArtifactService.CleanupPage(0, 0, 0, 0, null, false, null);
        long attemptId = 30;

        Fixture() {
            String port = Objects.requireNonNull(System.getProperty("audit.postgres.port"), "Use isolated PG fixture");
            String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                jdbc = new JdbcTemplate(
                        new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", ""));
                Path migrations = Path.of(
                        System.getProperty("basedir"),
                        "..",
                        "astral-server",
                        "src",
                        "main",
                        "resources",
                        "db",
                        "migration");
                jdbc.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                jdbc.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,create_time,update_time) VALUES(10,'system:retention','Retention','system','SYSTEM_RETENTION','ACTIVE',?,?)",
                        now(),
                        now());
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,definition_version,execution_key,dedup_kind,source,state,scheduled_for,available_at,deadline_at,create_time,update_time) VALUES(20,10,1,'fixture','MANUAL','MANUAL','RUNNING',?,?,?,?,?)",
                        now(),
                        now(),
                        now().plusDays(1),
                        now(),
                        now());
                beans.addBean("artifacts", artifacts);
                beans.addBean("executions", executions);
                beans.addBean("ledgers", ledgers);
                beans.addBean("history", history);
                when(ledgers.phases()).thenReturn(List.of());
                when(ledgers.remainingDue(anyString())).thenReturn(3L);
                when(artifacts.cleanupDue(anyString(), nullable(JobArtifactService.Cursor.class), anyInt(), any()))
                        .thenAnswer(call -> {
                            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                            JobArtifactService.Cursor cursor = call.getArgument(1);
                            seen.add(cursor);
                            limits.add(call.getArgument(2));
                            ((Runnable) call.getArgument(3)).run();
                            return answer.apply(cursor);
                        });
            } catch (Exception failure) {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                throw new IllegalStateException(failure);
            }
        }

        JobRetentionHandler handler() {
            return new JobRetentionHandler(
                    beans.getBeanProvider(JobRetentionService.class),
                    beans.getBeanProvider(JobRetentionLedgerService.class),
                    beans.getBeanProvider(JobRetentionHistoryService.class),
                    beans.getBeanProvider(JobArtifactService.class),
                    jdbc,
                    json);
        }

        JobContext context() {
            attemptId++;
            insertAttempt(attemptId);
            JobContext.Control control = mock(JobContext.Control.class);
            doAnswer(call -> {
                        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                        checks.incrementAndGet();
                        if (lost.get()) throw new BusinessException("JOB_LEASE_LOST");
                        return null;
                    })
                    .when(control)
                    .checkActive(any());
            return new JobContext(
                    20,
                    attemptId,
                    1,
                    Instant.now().plusSeconds(600),
                    Map.of("mode", "CLEANUP", "batchSize", 1),
                    Map.of(),
                    false,
                    control);
        }

        void insertAttempt(long id) {
            jdbc.update(
                    "INSERT INTO job_attempt(id,execution_id,attempt_no,kind,state,owner_id,owner_epoch,started_at,attempt_deadline_at,create_time,update_time) VALUES(?,20,?,'EXECUTE','RUNNING','node',1,?,?,?,?)",
                    id,
                    (int) id,
                    now(),
                    now().plusHours(1),
                    now(),
                    now());
        }

        void persist(JobResult result) {
            jdbc.update(
                    "UPDATE job_attempt SET checkpoint_json=?,state='SUCCEEDED',finished_at=? WHERE id=?",
                    json.writeValueAsString(
                            Map.of("handler", result.checkpoint(), "journalVersion", 1, "pendingEffects", List.of())),
                    now(),
                    attemptId);
        }

        void saved(String phase, Map<String, Object> cursor) {
            attemptId++;
            insertAttempt(attemptId);
            jdbc.update(
                    "UPDATE job_attempt SET checkpoint_json=?,state='SUCCEEDED',finished_at=? WHERE id=?",
                    json.writeValueAsString(Map.of(
                            "handler",
                            Map.of("retention", Map.of("phase", phase, "cursor", cursor, "totals", Map.of())))),
                    now(),
                    attemptId);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        LocalDateTime old() {
            return LocalDateTime.of(2020, 1, 1, 0, 0);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
