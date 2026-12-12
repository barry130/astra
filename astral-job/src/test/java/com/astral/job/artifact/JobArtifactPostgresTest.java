package com.astral.job.artifact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.astral.auth.security.PermissionChecker;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobAttempt;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobRunLog;
import com.astral.dao.mapper.JobArtifactMapper;
import com.astral.dao.mapper.JobAttemptMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.job.api.JobArtifactStorage;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.schedule.JobScheduleService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

class JobArtifactPostgresTest {
    @Test
    void uploadIsPrivateIdempotentAndFreezesItsExecutionRetention() {
        try (Fixture f = new Fixture(7)) {
            var created = f.create("same");
            assertEquals("AVAILABLE", created.state());
            assertEquals(1, f.store.puts.get());
            assertEquals(created.artifactId(), f.create("same").artifactId());
            assertEquals(1, f.store.puts.get());
            LocalDateTime deadline = f.jdbc.queryForObject("SELECT expires_at FROM job_artifact", LocalDateTime.class);
            assertTrue(deadline.isAfter(f.now().plusDays(6)));
            assertTrue(deadline.isBefore(f.now().plusDays(8)));
            f.jdbc.update(
                    "UPDATE job_execution SET retention_snapshot_json='{\"artifactDays\":1}' WHERE id=?",
                    f.executionId);
            assertEquals(deadline, f.jdbc.queryForObject("SELECT expires_at FROM job_artifact", LocalDateTime.class));
            assertFalse(f.service
                    .metadata(f.executionId, Long.parseLong(created.artifactId()))
                    .toString()
                    .contains("private.invalid"));
        }
    }

    @Test
    void permanentArtifactRetentionNeverClaimsTheObject() {
        try (Fixture f = new Fixture(0)) {
            long id = Long.parseLong(f.create("permanent").artifactId());
            f.finish();
            assertNull(f.jdbc.queryForObject("SELECT expires_at FROM job_artifact", LocalDateTime.class));
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            assertEquals(0, f.service.cleanupDue("janitor", 10).scanned());
        }
    }

    @Test
    void activeUnknownPendingAndReferencedEvidenceRemainProtected() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("protected").artifactId());
            f.expire();
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            f.finish();
            f.jdbc.update("UPDATE job_execution SET state='UNKNOWN' WHERE id=?", f.executionId);
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            f.jdbc.update("UPDATE job_execution SET state='FAILED',has_pending_effects=TRUE WHERE id=?", f.executionId);
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            f.jdbc.update("UPDATE job_execution SET has_pending_effects=FALSE WHERE id=?", f.executionId);
            f.tx.executeWithoutResult(
                    tx -> f.service.withAvailableReferenceInTransaction(f.executionId, id, reference -> {
                        f.log(reference.artifactId());
                        return null;
                    }));
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            assertEquals(0, f.store.deletes.get());
        }
    }

    @Test
    void confirmedRemoteAbsencePrecedesFencedLocalUnbinding() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("delete").artifactId());
            f.finish();
            f.expire();
            var lease = f.service.claimDelete(id, "janitor").orElseThrow();
            assertEquals("DELETING", f.state());
            assertNotNull(f.jdbc.queryForObject("SELECT storage_public_id FROM job_artifact", String.class));
            assertTrue(f.service.delete(lease));
            assertEquals("DELETED", f.state());
            assertNull(f.jdbc.queryForObject("SELECT storage_public_id FROM job_artifact", String.class));
            assertEquals(1, f.store.completed.get());
            assertFalse(f.service.delete(lease));
            assertEquals(1, f.store.deletes.get());
        }
    }

    @Test
    void sameEpochForgedLocatorOrPrincipalCannotTriggerRemoteIo() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("binding").artifactId());
            f.finish();
            f.expire();
            var original = f.service.claimDelete(id, "janitor").orElseThrow();
            var l = original.upload().locator();
            var wrong = new JobArtifactStorage.Locator(
                    l.provider(),
                    l.configId(),
                    l.configVersion(),
                    l.bucket(),
                    "private/job/another-object",
                    l.objectVersion(),
                    l.storagePublicId(),
                    l.configFingerprint());
            var forged = new JobArtifactService.DeleteLease(
                    original.artifactId(),
                    original.executionId(),
                    original.attemptId(),
                    original.ownerNamespace(),
                    original.artifactKey(),
                    original.ownerId(),
                    original.epoch(),
                    original.leaseUntil(),
                    new JobArtifactStorage.Upload(
                            original.upload().uploadRef(),
                            wrong,
                            original.upload().putConfirmed()));
            assertFalse(f.service.delete(forged));
            assertEquals(0, f.store.deletes.get());
            assertEquals("DELETING", f.state());
        }
    }

    @Test
    void failedDeletionRetainsLocatorAndRetriesWithANewEpoch() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("retry").artifactId());
            f.finish();
            f.expire();
            var first = f.service.claimDelete(id, "first").orElseThrow();
            f.store.deleteFailure = true;
            assertFalse(f.service.delete(first));
            assertEquals("DELETING", f.state());
            assertNotNull(f.jdbc.queryForObject("SELECT locator_json FROM job_artifact", String.class));
            assertTrue(f.service.claimDelete(id, "second").isEmpty());
            f.jdbc.update("UPDATE job_artifact SET next_cleanup_at='2000-01-01'");
            var second = f.service.claimDelete(id, "second").orElseThrow();
            assertTrue(second.epoch() > first.epoch());
            assertFalse(f.service.delete(first));
            f.store.deleteFailure = false;
            assertTrue(f.service.delete(second));
            assertEquals("DELETED", f.state());
        }
    }

    @Test
    void expiredOldDeleteCannotCommitAfterNewOwnerTakesItsLease() throws Exception {
        try (Fixture f = new Fixture(7);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long id = Long.parseLong(f.create("late").artifactId());
            f.finish();
            f.expire();
            var first = f.service.claimDelete(id, "old").orElseThrow();
            f.store.deleteEntered = new CountDownLatch(1);
            f.store.deleteRelease = new CountDownLatch(1);
            var old = executor.submit(() -> f.service.delete(first));
            assertTrue(f.store.deleteEntered.await(5, TimeUnit.SECONDS));
            f.jdbc.update("UPDATE job_artifact SET delete_lease_until='2000-01-01'");
            var second = f.service.claimDelete(id, "new").orElseThrow();
            f.store.deleteRelease.countDown();
            assertFalse(old.get(5, TimeUnit.SECONDS));
            assertEquals(0, f.store.completed.get());
            assertEquals("DELETING", f.state());
            f.store.deleteEntered = null;
            f.store.deleteRelease = null;
            assertTrue(f.service.delete(second));
            assertEquals(1, f.store.completed.get());
        }
    }

    @Test
    void uploadedObjectCanBeRecoveredAfterRegistrationFailureWithoutReupload() {
        try (Fixture f = new Fixture(7)) {
            f.store.verifyFailure = true;
            assertThrows(BusinessException.class, () -> f.create("crashed"));
            assertEquals("UPLOADING", f.state());
            long id = f.jdbc.queryForObject("SELECT id FROM job_artifact", Long.class);
            f.store.verifyFailure = false;
            assertEquals("AVAILABLE", f.service.recoverUpload(id).orElseThrow().state());
            assertEquals(1, f.store.puts.get());
        }
    }

    @Test
    void uploadCannotPublishAfterCapturedExecutionEpochWasRevoked() {
        try (Fixture f = new Fixture(7)) {
            f.store.afterPut = () ->
                    f.jdbc.update("UPDATE job_execution SET owner_epoch=owner_epoch+? WHERE id=?", 1, f.executionId);
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.create("late-upload"))
                            .getErrorCode());
            assertEquals("UPLOADING", f.state());
            assertEquals(1, f.store.puts.get());
        }
    }

    @Test
    void privateReadChecksExecutionIdentityAndAdminPermission() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("read").artifactId());
            var url = f.service.read(f.executionId, id);
            assertTrue(url.expiresAt().isBefore(Instant.now().plusSeconds(61)));
            verify(f.permissions).require("admin:job:execution:view");
            doThrow(new BusinessException("AUTH003")).when(f.permissions).require("admin:job:execution:view");
            assertThrows(BusinessException.class, () -> f.service.read(f.executionId, id));
            assertEquals(1, f.store.reads.get());
        }
    }

    @Test
    void referenceWriterHoldingExecutionParentWinsAgainstCleanupClaim() throws Exception {
        try (Fixture f = new Fixture(7);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long id = Long.parseLong(f.create("reference-first").artifactId());
            f.finish();
            f.expire();
            CountDownLatch referenceLocked = new CountDownLatch(1),
                    commit = new CountDownLatch(1),
                    claimStarted = new CountDownLatch(1);
            var writer = executor.submit(() -> f.tx.executeWithoutResult(
                    tx -> f.service.withAvailableReferenceInTransaction(f.executionId, id, reference -> {
                        referenceLocked.countDown();
                        await(commit);
                        f.log(reference.artifactId());
                        return null;
                    })));
            assertTrue(referenceLocked.await(5, TimeUnit.SECONDS));
            var cleaner = executor.submit(() -> {
                claimStarted.countDown();
                return f.service.claimDelete(id, "janitor");
            });
            assertTrue(claimStarted.await(5, TimeUnit.SECONDS));
            commit.countDown();
            writer.get(5, TimeUnit.SECONDS);
            assertTrue(cleaner.get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(0, f.store.deletes.get());
        }
    }

    @Test
    void cleanupClaimHoldingExecutionParentRejectsAnyNewEvidenceReference() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("cleanup-first").artifactId());
            f.finish();
            f.expire();
            assertTrue(f.service.claimDelete(id, "janitor").isPresent());
            assertEquals(
                    "ARTIFACT_NOT_AVAILABLE",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.executeWithoutResult(tx -> f.service.withAvailableReferenceInTransaction(
                                            f.executionId, id, reference -> {
                                                f.log(reference.artifactId());
                                                return null;
                                            })))
                            .getErrorCode());
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_run_log", Integer.class));
        }
    }

    @Test
    void latePutAfterFirst404IsFoundAndDeletedByDurableCompensation() {
        try (Fixture f = new Fixture(7)) {
            f.store.delayedPut = true;
            assertThrows(BusinessException.class, () -> f.create("late-after-404"));
            long id = f.jdbc.queryForObject("SELECT id FROM job_artifact", Long.class);
            f.finish();
            f.expire();
            f.jdbc.update("UPDATE job_artifact SET create_time='2000-01-01'");
            var first = f.service.claimDelete(id, "cleanup-one").orElseThrow();
            assertFalse(f.service.delete(first));
            assertEquals("DELETING", f.state());
            assertTrue(f.store.remote.isEmpty());
            assertEquals(0, f.store.completed.get());
            f.store.completeLatePut();
            assertFalse(f.store.remote.isEmpty());
            f.jdbc.update("UPDATE job_artifact SET next_cleanup_at='2000-01-01'");
            var second = f.service.claimDelete(id, "cleanup-two").orElseThrow();
            assertTrue(second.epoch() > first.epoch());
            assertFalse(f.service.delete(second));
            assertTrue(f.store.remote.isEmpty());
            assertEquals("DELETING", f.state());
            assertNotNull(f.jdbc.queryForObject("SELECT locator_json FROM job_artifact", String.class));
            assertNotNull(f.jdbc.queryForObject("SELECT next_cleanup_at FROM job_artifact", LocalDateTime.class));
        }
    }

    @Test
    void openLogStreamProtectsExpiredArtifactAfterBusinessTermination() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("open-log").artifactId());
            f.finish();
            f.expire();
            f.jdbc.update("UPDATE job_execution SET log_state='OPEN' WHERE id=?", f.executionId);
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            assertEquals(0, f.store.deletes.get());
        }
    }

    @Test
    void pendingOriginalOutboxProtectsExpiredArtifact() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("pending-event").artifactId());
            f.finish();
            f.expire();
            f.event("PENDING");
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            assertEquals(0, f.store.deletes.get());
        }
    }

    @Test
    void unknownDeliveryProtectsArtifactEvenAfterOutboxAggregation() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("unknown-delivery").artifactId());
            f.finish();
            f.expire();
            String event = f.event("SENT");
            f.jdbc.update(
                    "INSERT INTO job_event_delivery(id,event_id,kind,target_key,target_snapshot_json,state,next_attempt_at,create_time,update_time) VALUES(990005,?,'NOTIFY','fixture','{}','DELIVERY_UNKNOWN',?,?,?)",
                    event,
                    f.now(),
                    f.now(),
                    f.now());
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            assertEquals(0, f.store.deletes.get());
        }
    }

    @Test
    void openAlertLastOriginalEventProtectsArtifact() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("alert-last").artifactId());
            f.finish();
            f.expire();
            String event = f.event("SENT");
            f.jdbc.update(
                    "INSERT INTO job_alert_bucket(id,aggregate_key,namespace,event_type,first_event_id,last_event_id,opened_at,emit_at,suppressed_count,state,create_time,update_time) VALUES(990006,'fixture-alert','system','jobExecutionFailed','different-first',?,?,?,1,'OPEN',?,?)",
                    event,
                    f.now(),
                    f.now(),
                    f.now(),
                    f.now());
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
            assertEquals(0, f.store.deletes.get());
        }
    }

    @Test
    void auditArtifactIdPrefixIsNotAnActualEvidenceReference() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("audit-prefix").artifactId());
            f.finish();
            f.expire();
            f.audit("[\"artifact:" + id + "0\"]", "{}");
            assertTrue(f.service.claimDelete(id, "janitor").isPresent());
        }
    }

    @Test
    void structuredAuditArtifactIdentityIsProtectedWithoutTextPrefixGuessing() {
        try (Fixture f = new Fixture(7)) {
            long id = Long.parseLong(f.create("audit-structured").artifactId());
            f.finish();
            f.expire();
            f.audit("[]", "{\"artifactId\":\"" + id + "\"}");
            assertTrue(f.service.claimDelete(id, "janitor").isEmpty());
        }
    }

    @Test
    void cursorProgressesPastProtectedOldestArtifactToAnotherExpiredObject() {
        try (Fixture f = new Fixture(7)) {
            long first = Long.parseLong(f.create("oldest-protected").artifactId());
            long second = Long.parseLong(f.create("later-free").artifactId());
            f.finish();
            f.expire();
            f.tx.executeWithoutResult(tx -> f.service.withAvailableReferenceInTransaction(f.executionId, first, ref -> {
                f.log(ref.artifactId());
                return null;
            }));
            var one = f.service.cleanupDue("janitor", null, 1, () -> {});
            assertEquals(1, one.protectedCount());
            assertTrue(one.hasMore());
            assertEquals(first, one.nextCursor().id());
            var two = f.service.cleanupDue("janitor", one.nextCursor(), 1, () -> {});
            assertEquals(1, two.deleted());
            assertEquals(second, two.nextCursor().id());
            assertEquals(
                    "AVAILABLE",
                    f.jdbc.queryForObject("SELECT state FROM job_artifact WHERE id=?", String.class, first));
            assertEquals(
                    "DELETED",
                    f.jdbc.queryForObject("SELECT state FROM job_artifact WHERE id=?", String.class, second));
        }
    }

    @Test
    void failedArtifactDoesNotAdvanceCursorOrDeleteLaterCandidate() {
        try (Fixture f = new Fixture(7)) {
            long first = Long.parseLong(f.create("failed-first").artifactId());
            long second = Long.parseLong(f.create("later").artifactId());
            f.finish();
            f.expire();
            f.store.deleteFailure = true;
            var page = f.service.cleanupDue("janitor", null, 10, () -> {});
            assertEquals(1, page.failed());
            assertNull(page.nextCursor());
            assertEquals(1, f.store.deletes.get());
            assertEquals(
                    "AVAILABLE",
                    f.jdbc.queryForObject("SELECT state FROM job_artifact WHERE id=?", String.class, second));
            f.store.deleteFailure = false;
            f.jdbc.update("UPDATE job_artifact SET next_cleanup_at='2000-01-01' WHERE id=?", first);
            var retry = f.service.cleanupDue("janitor", page.nextCursor(), 10, () -> {});
            assertEquals(2, retry.deleted());
        }
    }

    @Test
    void deferredArtifactRetryKeepsCursorBeforeFailureAndExposesWakeupTime() {
        try (Fixture f = new Fixture(7)) {
            f.create("backoff");
            f.finish();
            f.expire();
            f.store.deleteFailure = true;
            assertEquals(1, f.service.cleanupDue("janitor", null, 1, () -> {}).failed());
            int sent = f.store.deletes.get();
            var deferred = f.service.cleanupDue("janitor", null, 1, () -> {});
            assertEquals(0, deferred.failed());
            assertTrue(deferred.hasMore());
            assertNull(deferred.nextCursor());
            assertNotNull(deferred.retryAt());
            assertEquals(sent, f.store.deletes.get());
        }
    }

    @Test
    void runtimeFenceIsCheckedAfterRemoteDeleteBeforeAnyLocalCompletion() {
        try (Fixture f = new Fixture(7)) {
            f.create("fence-after-io");
            f.finish();
            f.expire();
            java.util.concurrent.atomic.AtomicInteger checkpoints = new java.util.concurrent.atomic.AtomicInteger();
            BusinessException lost = assertThrows(
                    BusinessException.class,
                    () -> f.service.cleanupDue("janitor", null, 1, () -> {
                        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                        checkpoints.incrementAndGet();
                        if (f.store.deletes.get() > 0) throw new BusinessException("JOB_LEASE_LOST");
                    }));
            assertEquals("JOB_LEASE_LOST", lost.getErrorCode());
            assertTrue(checkpoints.get() >= 4);
            assertEquals(1, f.store.deletes.get());
            assertEquals(0, f.store.completed.get());
            assertEquals("DELETING", f.state());
        }
    }

    @Test
    void cleanupLocalSqlBudgetsAreEnforcedBeforeStorageMutation() {
        try (Fixture f = new Fixture(7)) {
            f.create("budget");
            f.finish();
            f.expire();
            f.store.checkLocalBudget = true;
            var page = f.service.cleanupDue("janitor", null, 1, () -> {});
            assertEquals(1, page.deleted());
            assertEquals(1, f.store.beginDeletes.get());
        }
    }

    @Test
    void coldExecutionParentDoesNotHoldArtifactCleanupBeyondLockBudget() throws Exception {
        try (Fixture f = new Fixture(7);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            f.create("cold-lock");
            f.finish();
            f.expire();
            CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
            var holder = pool.submit(() -> f.tx.executeWithoutResult(tx -> {
                f.jdbc.queryForList("SELECT id FROM job_execution WHERE id=? FOR UPDATE", f.executionId);
                held.countDown();
                await(release);
            }));
            assertTrue(held.await(5, TimeUnit.SECONDS));
            var failed = f.service.cleanupDue("janitor", null, 1, () -> {});
            assertEquals(1, failed.failed());
            assertNull(failed.nextCursor());
            assertEquals(0, f.store.deletes.get());
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            assertEquals(1, f.service.cleanupDue("janitor", null, 1, () -> {}).deleted());
        }
    }

    @Test
    void verifiedUploadPublishesStorageOnlyInsideTheFencedArtifactTransaction() {
        try (Fixture f = new Fixture(7)) {
            assertEquals("AVAILABLE", f.create("publish-hook").state());
            assertEquals(1, f.store.uploadsCompleted.get());
        }
    }

    @Test
    void staleUploadCannotPublishStorageRegistrationAfterEpochLoss() {
        try (Fixture f = new Fixture(7)) {
            f.store.afterPut = () ->
                    f.jdbc.update("UPDATE job_execution SET owner_epoch=owner_epoch+? WHERE id=?", 1, f.executionId);
            assertEquals(
                    "JOB_LEASE_LOST",
                    assertThrows(BusinessException.class, () -> f.create("publish-stale"))
                            .getErrorCode());
            assertEquals(0, f.store.uploadsCompleted.get());
            assertEquals("UPLOADING", f.state());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Artifact latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "job_artifact_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final JobArtifactService service;
        final FakeStore store;
        final PermissionChecker permissions = mock(PermissionChecker.class);
        final TransactionTemplate tx;
        final JobRunLogMapper logs;
        final long executionId, attemptId;

        Fixture(int days) {
            String port = Objects.requireNonNull(
                    System.getProperty("audit.postgres.port"), "Use the isolated real PostgreSQL fixture property");
            String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                var manager = new DataSourceTransactionManager(source);
                tx = new TransactionTemplate(manager);
                try {
                    jdbc.execute(Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261119001__job_checkin_tables.sql")));
                    jdbc.execute(Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261119002__job_checkin_constraints.sql")));
                } catch (java.io.IOException failure) {
                    throw new IllegalStateException(failure);
                }
                MybatisConfiguration config = new MybatisConfiguration();
                config.setEnvironment(
                        new Environment("job-artifact-test", new SpringManagedTransactionFactory(), source));
                config.setMapUnderscoreToCamelCase(true);
                AtomicLong ids = new AtomicLong(1000000);
                GlobalConfigUtils.setGlobalConfig(
                        config,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(MetaObject row) {
                                        if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                        if (row.hasSetter("createTime")) row.setValue("createTime", now());
                                        if (row.hasSetter("updateTime")) row.setValue("updateTime", now());
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {}
                                }));
                config.addMapper(JobArtifactMapper.class);
                config.addMapper(JobDefinitionMapper.class);
                config.addMapper(JobExecutionMapper.class);
                config.addMapper(JobAttemptMapper.class);
                config.addMapper(JobRunLogMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                logs = session.getMapper(JobRunLogMapper.class);
                JobDefinition definition = new JobDefinition();
                definition.setJobCode("artifact-fixture");
                definition.setName("Fixture");
                definition.setOwnerNamespace("system");
                definition.setHandlerType("FIXTURE");
                definition.setStatus("ACTIVE");
                session.getMapper(JobDefinitionMapper.class).insert(definition);
                JobExecution execution = new JobExecution();
                execution.setDefinitionId(definition.getId());
                execution.setDefinitionVersion(1);
                execution.setExecutionKey(UUID.randomUUID().toString());
                execution.setDedupKind("MANUAL");
                execution.setSource("MANUAL");
                execution.setState("RUNNING");
                execution.setOwnerId("worker");
                execution.setOwnerEpoch(1L);
                execution.setLeaseUntil(now().plusMinutes(10));
                execution.setSnapshotJson("{}");
                execution.setRetentionSnapshotJson("{\"artifactDays\":" + days + "}");
                execution.setScheduledFor(now());
                execution.setAvailableAt(now());
                execution.setDeadlineAt(now().plusHours(1));
                session.getMapper(JobExecutionMapper.class).insert(execution);
                executionId = execution.getId();
                JobAttempt attempt = new JobAttempt();
                attempt.setExecutionId(executionId);
                attempt.setAttemptNo(1);
                attempt.setKind("EXECUTE");
                attempt.setOwnerId("worker");
                attempt.setOwnerEpoch(1L);
                attempt.setState("RUNNING");
                attempt.setStartedAt(now());
                attempt.setAttemptDeadlineAt(now().plusMinutes(10));
                session.getMapper(JobAttemptMapper.class).insert(attempt);
                attemptId = attempt.getId();
                store = new FakeStore(jdbc);
                StaticListableBeanFactory beans = new StaticListableBeanFactory();
                beans.addBean("artifactStore", store);
                service = new JobArtifactService(
                        jdbc,
                        session.getMapper(JobArtifactMapper.class),
                        mock(JobScheduleService.class),
                        permissions,
                        JsonMapper.builder().build(),
                        manager,
                        beans.getBeanProvider(JobArtifactStorage.class),
                        beans.getBeanProvider(JobOwnerPolicy.class),
                        beans.getBeanProvider(JobArtifactService.ReferencePolicy.class));
            } catch (RuntimeException | Error failure) {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                throw failure;
            }
        }

        JobContext context() {
            JobContext.Control control = mock(JobContext.Control.class);
            return new JobContext(
                    executionId, attemptId, 1, Instant.now().plusSeconds(600), Map.of(), Map.of(), false, control);
        }

        JobArtifactService.View create(String key) {
            return service.create(context(), key, "image/png", new byte[] {1, 2, 3});
        }

        void finish() {
            jdbc.update(
                    "UPDATE job_execution SET state='FAILED',log_state='CLOSED',owner_id=NULL,lease_until=NULL,stopped_at=? WHERE id=?",
                    now(),
                    executionId);
            jdbc.update("UPDATE job_attempt SET state='FAILED',finished_at=? WHERE id=?", now(), attemptId);
        }

        void expire() {
            jdbc.update("UPDATE job_artifact SET expires_at='2000-01-01',next_cleanup_at=NULL");
        }

        void log(long artifact) {
            JobRunLog row = new JobRunLog();
            row.setExecutionId(executionId);
            row.setAttemptId(attemptId);
            row.setSequenceNo(1L);
            row.setOccurredAt(now());
            row.setPhase("EVIDENCE");
            row.setLevel("INFO");
            row.setEventCode("EVIDENCE_REFERENCE");
            row.setArtifactId(artifact);
            row.setExpiresAt(now().plusDays(30));
            logs.insert(row);
        }

        String event(String state) {
            String event = UUID.randomUUID().toString();
            jdbc.update(
                    "INSERT INTO job_outbox(id,event_id,aggregate_type,aggregate_id,event_type,occurred_at,payload_json,state,next_attempt_at,finished_at,create_time,update_time) VALUES(990004,?,'JOB_EXECUTION',?,'EXECUTION_FAILED',?,'{}',?,?,?, ?,?)",
                    event,
                    executionId,
                    now(),
                    state,
                    now(),
                    "SENT".equals(state) ? now() : null,
                    now(),
                    now());
            return event;
        }

        void audit(String references, String summary) {
            jdbc.update(
                    "INSERT INTO job_audit_event(id,event_id,actor_type,actor_id,namespace,target_type,target_ref,action,change_summary_json,evidence_refs,expires_at,create_time,update_time) VALUES(990007,?,'ADMIN','42','system','EXECUTION',?,'RESOLVE',?,?,NULL,?,?)",
                    UUID.randomUUID().toString(),
                    Long.toString(executionId),
                    summary,
                    references,
                    now(),
                    now());
        }

        String state() {
            return jdbc.queryForObject("SELECT state FROM job_artifact", String.class);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }

    private static final class FakeStore implements JobArtifactStorage {
        final JdbcTemplate jdbc;
        final Map<String, byte[]> remote = new ConcurrentHashMap<>();
        final AtomicInteger puts = new AtomicInteger(),
                deletes = new AtomicInteger(),
                completed = new AtomicInteger(),
                reads = new AtomicInteger();
        volatile boolean deleteFailure, verifyFailure, delayedPut, checkLocalBudget;
        final AtomicInteger beginDeletes = new AtomicInteger(), uploadsCompleted = new AtomicInteger();
        volatile String lateKey;
        volatile byte[] lateBytes;
        volatile Runnable afterPut;
        volatile CountDownLatch deleteEntered, deleteRelease;

        FakeStore(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public Upload begin(UploadRequest request) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return new Upload(
                    "upload-" + UUID.randomUUID(),
                    new Locator(
                            "FAKE",
                            1,
                            1,
                            "private",
                            "private/job/" + UUID.randomUUID(),
                            "version-1",
                            UUID.randomUUID().toString(),
                            "a".repeat(64)));
        }

        @Override
        public void put(UploadRequest request, Upload upload, byte[] bytes) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(
                    1,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_artifact WHERE artifact_key=? AND state='UPLOADING' AND locator_json IS NOT NULL",
                            Integer.class,
                            request.principal().artifactKey()));
            puts.incrementAndGet();
            if (delayedPut) {
                lateKey = upload.locator().objectKey();
                lateBytes = bytes.clone();
                throw new BusinessException("ARTIFACT_STORE_UNAVAILABLE");
            }
            remote.put(upload.locator().objectKey(), bytes.clone());
            if (afterPut != null) afterPut.run();
        }

        @Override
        public Optional<Verified> verify(UploadRequest request, Upload upload) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if (verifyFailure) throw new BusinessException("ARTIFACT_STORE_UNAVAILABLE");
            byte[] bytes = remote.get(upload.locator().objectKey());
            return bytes == null
                    ? Optional.empty()
                    : Optional.of(new Verified(upload.locator(), bytes.length, request.sha256()));
        }

        @Override
        public PrivateRead read(Principal principal, Locator locator, Duration lifetime) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            reads.incrementAndGet();
            return new PrivateRead(
                    "https://private.invalid/" + locator.storagePublicId(),
                    Instant.now().plus(lifetime));
        }

        @Override
        public DeleteStatus delete(Principal principal, Locator locator) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            deletes.incrementAndGet();
            if (deleteEntered != null) deleteEntered.countDown();
            if (deleteRelease != null) await(deleteRelease);
            if (deleteFailure) return DeleteStatus.RETRYABLE_FAILURE;
            remote.remove(locator.objectKey());
            return DeleteStatus.CONFIRMED_ABSENT;
        }

        void completeLatePut() {
            remote.put(lateKey, lateBytes);
        }

        @Override
        public void completeUpload(Principal principal, Verified verified) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(
                    "UPLOADING",
                    jdbc.queryForObject(
                            "SELECT state FROM job_artifact WHERE artifact_key=?",
                            String.class,
                            principal.artifactKey()));
            uploadsCompleted.incrementAndGet();
        }

        @Override
        public void beginDeletion(Principal principal, Locator locator) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            beginDeletes.incrementAndGet();
            if (checkLocalBudget) {
                assertEquals("500ms", jdbc.queryForObject("SHOW statement_timeout", String.class));
                assertEquals("50ms", jdbc.queryForObject("SHOW lock_timeout", String.class));
            }
        }

        @Override
        public void completeDeletion(Principal principal, Locator locator) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertFalse(remote.containsKey(locator.objectKey()));
            completed.incrementAndGet();
        }
    }
}
