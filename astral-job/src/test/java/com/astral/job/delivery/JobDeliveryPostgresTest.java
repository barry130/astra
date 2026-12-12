package com.astral.job.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobEventDelivery;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobEventDeliveryMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobNotificationBridge;
import com.astral.job.api.JobNotificationBridge.Outcome;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.execution.JobAuthorizationWakeService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobDeliveryPostgresTest {
    @Test
    void expandsOnePlanOnceAndKeepsUnknownQuotaReservedUntilReplay() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.outcomes.add(new JobNotificationBridge.SendResult(Outcome.UNKNOWN, "REMOTE_TIMEOUT", null));
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"1001\"}");
            assertEquals(2, fixture.delivery.expand(outbox.getEventId()));
            assertEquals(0, fixture.delivery.expand(outbox.getEventId()));
            assertEquals(
                    2,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_event_delivery WHERE event_id=?",
                            Integer.class,
                            outbox.getEventId()));
            JobEventDelivery claim = fixture.delivery.claim("node-a");
            fixture.delivery.deliver(claim);
            assertEquals(
                    "DELIVERY_UNKNOWN",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(
                    "RESERVED",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            int version = fixture.jdbc.queryForObject(
                    "SELECT version FROM job_event_delivery WHERE id=?", Integer.class, claim.getId());
            assertEquals(
                    1,
                    fixture.delivery
                            .replay(claim.getId(), "replay-1", version, "manual review", 42)
                            .get("replayGeneration"));
            assertEquals(
                    "PENDING",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
        }
    }

    @Test
    void retryableDeliveryHasBoundedAttemptsAndDependencyOldVersionSkips() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.outcomes.add(
                    new JobNotificationBridge.SendResult(Outcome.NOT_SENT_RETRYABLE, "CONNECT", null));
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"1002\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("node-b");
            fixture.delivery.deliver(claim);
            assertEquals(
                    "FAILED_RETRYABLE",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertTrue(fixture.jdbc.queryForObject(
                            "SELECT next_attempt_at FROM job_event_delivery WHERE id=?",
                            LocalDateTime.class,
                            claim.getId())
                    != null);
            JobEventDelivery dependency = fixture.insertDependency(outbox.getEventId(), "old-trigger", 1);
            fixture.jdbc.update("""
                    INSERT INTO job_definition(
                        id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,
                        priority,max_parallel,concurrency_policy,create_time,update_time)
                    VALUES(7001,'dependency','Dependency','system','FIXTURE','ACTIVE','{}','{}',0,1,'SERIAL',
                           CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    ON CONFLICT DO NOTHING
                    """);
            fixture.jdbc.update("""
                    INSERT INTO job_trigger(
                        id,definition_id,name,type,status,timezone,subscription_version,schedule_version,
                        misfire_policy,misfire_grace_seconds,catch_up_limit,catch_up_age_seconds,
                        jitter_seconds,delay_pending,version,create_time,update_time)
                    VALUES(901,7001,'dependency','DEPENDENCY','ACTIVE','UTC',2,1,'SKIP',60,1,86400,0,
                           FALSE,1,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                           CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    """);
            fixture.jdbc.update("""
                    UPDATE job_event_delivery
                    SET state='SUCCEEDED', finished_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE event_id=? AND kind='NOTIFY'
                    """, outbox.getEventId());
            fixture.delivery.deliver(fixture.delivery.claim("node-c"));
            assertEquals(
                    "SKIPPED",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, dependency.getId()));
        }
    }

    @Test
    void quotaDeniedDoesNotSendAndLeavesDurableRetry() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.reserve = false;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"3001\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("quota-node");
            fixture.delivery.deliver(claim);
            assertEquals(0, fixture.bridge.sent);
            assertEquals(
                    "FAILED_RETRYABLE",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(
                    "NONE",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
        }
    }

    @Test
    void inappTransportFailureRollsBackReceiptAndKeepsSendingLeaseForRecovery() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.inapp = true;
            fixture.bridge.throwOnSend = true;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"3002\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("inapp-node");
            assertThrows(RuntimeException.class, () -> fixture.delivery.deliver(claim));
            assertEquals(
                    "IN_FLIGHT",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertTrue(fixture.jdbc
                    .queryForObject(
                            "SELECT result_json FROM job_event_delivery WHERE id=?", String.class, claim.getId())
                    .contains("SENDING"));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM sys_notice", Integer.class));
        }
    }

    @Test
    void expiredOwnerCannotSendAfterLeaseRecovery() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"3003\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("expired-node");
            fixture.jdbc.update("UPDATE job_event_delivery SET lease_until='2000-01-01' WHERE id=?", claim.getId());
            fixture.delivery.deliver(claim);
            assertEquals(0, fixture.bridge.sent);
            assertEquals(
                    "CLAIMED",
                    fixture.jdbc.queryForObject(
                            "SELECT result_json::jsonb ->> 'stage' FROM job_event_delivery WHERE id=?",
                            String.class,
                            claim.getId()));
            fixture.delivery.recoverExpired(10);
            assertEquals(
                    "FAILED_RETRYABLE",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(
                    "NONE",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
        }
    }

    @Test
    void confirmedSentSettlementFailureIsCompensatedWithoutResending() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.throwOnSettle = true;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"4001\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("settle-node");
            fixture.delivery.deliver(claim);
            assertEquals(1, fixture.bridge.sent);
            assertTrue(fixture.jdbc
                    .queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId())
                    .contains("PENDING"));
            fixture.bridge.throwOnSettle = false;
            assertEquals(1, fixture.restart().settlePendingQuota(100));
            assertEquals(
                    "SUCCEEDED",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(1, fixture.bridge.sent);
        }
    }

    @Test
    void confirmedRejectedReleaseFailureCompensatesWithoutResending() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.outcomes.add(
                    new JobNotificationBridge.SendResult(Outcome.CONFIRMED_REJECTED, "AUTHORIZATION", null));
            fixture.bridge.throwOnSettle = true;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"4002\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("reject-node");
            fixture.delivery.deliver(claim);
            assertEquals(1, fixture.bridge.sent);
            fixture.bridge.throwOnSettle = false;
            assertEquals(1, fixture.restart().settlePendingQuota(100));
            assertEquals(
                    "SKIPPED",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(1, fixture.bridge.sent);
        }
    }

    @Test
    void fifthNotSentAttemptIsFinalAndNoSixthClaim() {
        try (Fixture fixture = new Fixture()) {
            for (int attempt = 0; attempt < 5; attempt++)
                fixture.bridge.outcomes.add(
                        new JobNotificationBridge.SendResult(Outcome.NOT_SENT_RETRYABLE, "CONNECT", null));
            JobOutbox outbox = fixture.outbox(
                    "jobExecutionFailed",
                    JsonMapper.builder().build().writeValueAsString(Map.of("executionId", "4003")));
            fixture.delivery.expand(outbox.getEventId());
            long targetId = fixture.jdbc.queryForObject(
                    "SELECT MIN(id) FROM job_event_delivery WHERE event_id=?", Long.class, outbox.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='SKIPPED' WHERE event_id=? AND id<>?",
                    outbox.getEventId(),
                    targetId);
            for (int attempt = 0; attempt < 5; attempt++) {
                JobEventDelivery claim = fixture.delivery.claim("retry-node");
                assertTrue(claim != null);
                assertEquals(targetId, claim.getId());
                fixture.delivery.deliver(claim);
                fixture.jdbc.update(
                        "UPDATE job_event_delivery SET next_attempt_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=?",
                        targetId);
            }
            assertEquals(
                    "FAILED_FINAL",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, targetId));
            assertEquals(5, fixture.bridge.sent);
            assertTrue(fixture.delivery.claim("retry-node") == null);
        }
    }

    @Test
    void inappRollbackLeavesNoticeAndQuotaUnconsumed() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.inapp = true;
            fixture.bridge.throwOnSend = true;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"4004\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("inapp-node");
            assertThrows(RuntimeException.class, () -> fixture.delivery.deliver(claim));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM sys_notice", Integer.class));
            assertEquals(0, fixture.bridge.settleConsumed);
        }
    }

    @Test
    void expiredSendingLeaseIsUnknownAndCannotReenterSend() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"4005\"}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("sending-node");
            fixture.jdbc.update(
                    """
                    UPDATE job_event_delivery
                    SET state='IN_FLIGHT', quota_state='RESERVED', quota_ref='q1:test:1',
                        result_json=?, lease_until='2000-01-01'
                    WHERE id=?
                    """, JsonMapper.builder().build().writeValueAsString(Map.of("stage", "SENDING")), claim.getId());
            fixture.delivery.recoverExpired(100);
            fixture.delivery.deliver(claim);
            assertEquals(
                    "DELIVERY_UNKNOWN",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(0, fixture.bridge.sent);
            assertEquals(0, fixture.bridge.settleConsumed);
        }
    }

    @Test
    void deferredReceiptFailureRollsBackNoticeBeforeAnyQuotaConsumption() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.inapp = true;
            fixture.jdbc.execute("""
                CREATE FUNCTION reject_success_at_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.state = 'SUCCEEDED' THEN RAISE EXCEPTION 'receipt commit fixture'; END IF;
                    RETURN NEW;
                END;
                $$;
                CREATE CONSTRAINT TRIGGER reject_success_at_commit AFTER UPDATE ON job_event_delivery
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_success_at_commit();
                """);
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("local-commit-node");
            assertThrows(RuntimeException.class, () -> fixture.delivery.deliver(claim));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM sys_notice", Integer.class));
            assertEquals(0, fixture.bridge.settleConsumed);
            assertEquals(
                    "RESERVED",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
        }
    }

    @Test
    void expiredFinishCannotConsumeOrRefundQuotaAfterRemoteTransmission() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("late-result-node");
            fixture.bridge.afterSend = () -> fixture.jdbc.update(
                    "UPDATE job_event_delivery SET lease_until='2000-01-01' WHERE id=?", claim.getId());
            fixture.delivery.deliver(claim);
            assertEquals(1, fixture.bridge.sent);
            assertEquals(0, fixture.bridge.settleConsumed);
            assertEquals(0, fixture.bridge.settleReleased);
            fixture.delivery.recoverExpired(100);
            fixture.restart().deliver(claim);
            assertEquals(
                    "DELIVERY_UNKNOWN",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(
                    "RESERVED",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(1, fixture.bridge.sent);
        }
    }

    @Test
    void lostReservationReceiptIsRediscoveredWithoutSending() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery claim = fixture.delivery.claim("reserve-crash-node");
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET result_json=?,lease_until='2000-01-01' WHERE id=?",
                    JsonMapper.builder().build().writeValueAsString(Map.of("stage", "RESERVING")),
                    claim.getId());
            fixture.delivery.recoverExpired(100);
            assertEquals(
                    "RELEASE_PENDING",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(1, fixture.restart().settlePendingQuota(100));
            assertEquals(
                    "RELEASED",
                    fixture.jdbc.queryForObject(
                            "SELECT quota_state FROM job_event_delivery WHERE id=?", String.class, claim.getId()));
            assertEquals(0, fixture.bridge.sent);
            assertEquals(1, fixture.bridge.settleReleased);
        }
    }

    @Test
    void replayIsAuditedOnceAndReasonChangesReturnTheOriginalReceipt() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            Map<String, Object> first =
                    fixture.delivery.replay(row.getId(), "review-1", row.getVersion(), "confirmed duplicate risk", 42);
            assertEquals(
                    first, fixture.restart().replay(row.getId(), "review-1", row.getVersion(), "reworded reason", 42));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='REPLAY'", Integer.class));
            String audit = fixture.jdbc.queryForObject(
                    "SELECT change_summary_json FROM job_audit_event WHERE action='REPLAY'", String.class);
            assertTrue(audit.contains("FAILED_FINAL"));
            assertTrue(audit.contains("prior-receipt"));
            assertTrue(audit.contains("replayGeneration"));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT attempt_count FROM job_event_delivery WHERE id=?", Integer.class, row.getId()));
            assertTrue(fixture.jdbc.queryForObject("""
                    SELECT (result_json::jsonb->>'generationStartedAt')::timestamp > TIMESTAMP '2000-01-01'
                    FROM job_event_delivery WHERE id=?
                    """, Boolean.class, row.getId()));
        }
    }

    @Test
    void parallelReplayCreatesOneGenerationAndOneAuditAcrossConnections() throws Exception {
        try (Fixture fixture = new Fixture();
                var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            JobEventDelivery row = fixture.replayable();
            var ready = new java.util.concurrent.CountDownLatch(2);
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Map<String, Object>> command = () -> {
                ready.countDown();
                assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
                return fixture.delivery.replay(row.getId(), "parallel-review", row.getVersion(), "reviewed", 42);
            };
            var left = workers.submit(command);
            var right = workers.submit(command);
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            assertEquals(
                    left.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    right.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT replay_generation FROM job_event_delivery WHERE id=?", Integer.class, row.getId()));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='REPLAY'", Integer.class));
        }
    }

    @Test
    void replayAuditFailureRollsBackGenerationAndCommandReceipt() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            fixture.jdbc.execute(
                    "ALTER TABLE job_audit_event ADD CONSTRAINT fixture_reject_replay CHECK (action <> 'REPLAY')");
            assertThrows(
                    RuntimeException.class,
                    () -> fixture.delivery.replay(row.getId(), "failed-audit", row.getVersion(), "reviewed", 42));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT replay_generation FROM job_event_delivery WHERE id=?", Integer.class, row.getId()));
            assertEquals(
                    "FAILED_FINAL",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE id=?", String.class, row.getId()));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
        }
    }

    @Test
    void independentKindsCannotStealEachOthersDeliveries() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
            fixture.delivery.expand(outbox.getEventId());
            JobEventDelivery dependency = fixture.insertDependency(outbox.getEventId(), "901", 1);
            assertEquals(
                    dependency.getId(),
                    fixture.delivery.claim("dependency-node", "DEPENDENCY").getId());
            assertEquals(
                    "NOTIFY", fixture.delivery.claim("notify-node", "NOTIFY").getKind());
        }
    }

    @Test
    void outboxAggregateDistinguishesSentSkippedAndUnknownItems() {
        try (Fixture fixture = new Fixture()) {
            for (String expected : List.of("SENT", "PARTIAL", "PENDING_MANUAL")) {
                JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
                fixture.delivery.expand(outbox.getEventId());
                fixture.jdbc.update(
                        "UPDATE job_event_delivery SET state='SUCCEEDED' WHERE event_id=?", outbox.getEventId());
                if (!"SENT".equals(expected))
                    fixture.jdbc.update(
                            """
                            UPDATE job_event_delivery
                            SET state=?
                            WHERE id=(SELECT MIN(id) FROM job_event_delivery WHERE event_id=?)
                            """, "PARTIAL".equals(expected) ? "SKIPPED" : "DELIVERY_UNKNOWN", outbox.getEventId());
                fixture.delivery.aggregateDue(100);
                assertEquals(
                        expected,
                        fixture.jdbc.queryForObject(
                                "SELECT state FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            }
        }
    }

    @Test
    void noNotificationRulesProduceSkippedBranchWithoutSuppressingDependencies() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.targetCount = 0;
            JobOutbox outbox = fixture.outbox(
                    "jobExecutionFailed",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of(
                                    "dependencyRecipients",
                                    List.of(Map.of("triggerId", "901", "subscriptionVersion", 1)))));
            fixture.delivery.expand(outbox.getEventId());
            assertEquals(
                    "SKIPPED",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_event_delivery WHERE event_id=? AND kind='NOTIFY'",
                            String.class,
                            outbox.getEventId()));
            assertTrue(fixture.jdbc
                    .queryForObject(
                            "SELECT result_json FROM job_event_delivery WHERE event_id=? AND kind='NOTIFY'",
                            String.class,
                            outbox.getEventId())
                    .contains("NO_RULE"));
            assertEquals(
                    "DEPENDENCY",
                    fixture.delivery.claim("dependent-only", "DEPENDENCY").getKind());
            assertEquals(0, fixture.bridge.sent);
        }
    }

    @Test
    void excessiveRecipientPlanPreservesImmutableEventAndNeverPartiallySends() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.targetCount = 1001;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"original-event\"}");
            assertEquals(-1, fixture.delivery.expand(outbox.getEventId()));
            assertEquals(
                    outbox.getPayloadJson(),
                    fixture.jdbc.queryForObject(
                            "SELECT payload_json FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            assertEquals(
                    "PENDING_MANUAL",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_event_delivery", Integer.class));
            assertEquals(1, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_audit_event
                            WHERE change_summary_json::jsonb->>'reasonCode'='RECIPIENT_LIMIT'
                            """, Integer.class));
        }
    }

    @Test
    void replayHonorsReceiptTombstonesAndOriginalTargetExistence() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            fixture.delivery.replay(row.getId(), "old-review", row.getVersion(), "reviewed", 42);
            fixture.jdbc.update("UPDATE job_command_receipt SET state='TOMBSTONE',expires_at=NULL");
            fixture.jdbc.update("UPDATE job_event_delivery SET state='DELIVERY_UNKNOWN' WHERE id=?", row.getId());
            assertTrue(fixture.jdbc
                    .queryForObject("SELECT result_json FROM job_command_receipt", String.class)
                    .contains("replayGeneration"));
            assertEquals(
                    "JOB_REQUEST_ID_EXPIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> fixture.delivery.replay(
                                            row.getId(), "old-review", row.getVersion(), "new explanation", 42))
                            .getErrorCode());
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT replay_generation FROM job_event_delivery WHERE id=?", Integer.class, row.getId()));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='REPLAY'", Integer.class));
            fixture.jdbc.update("UPDATE job_command_receipt SET result_json='{}',expires_at='2000-01-01'");
            BusinessException expired = assertThrows(
                    BusinessException.class,
                    () -> fixture.delivery.replay(row.getId(), "old-review", row.getVersion(), "reviewed", 42));
            assertEquals("JOB_REQUEST_ID_EXPIRED", expired.getErrorCode());
            fixture.jdbc.update("DELETE FROM job_event_delivery WHERE id=?", row.getId());
            BusinessException missing = assertThrows(
                    BusinessException.class,
                    () -> fixture.delivery.replay(row.getId(), "old-review", row.getVersion(), "reviewed", 42));
            assertEquals("JOB_REQUEST_ID_EXPIRED", missing.getErrorCode());
        }
    }

    @Test
    void replayWaitsForQuotaCompensationAndNeverRefundsUnknownReservation() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            fixture.jdbc.update("UPDATE job_event_delivery SET quota_state='RELEASE_PENDING' WHERE id=?", row.getId());
            BusinessException pending = assertThrows(
                    BusinessException.class,
                    () -> fixture.delivery.replay(row.getId(), "quota-review", row.getVersion(), "reviewed", 42));
            assertEquals("JOB_DELIVERY_QUOTA_PENDING", pending.getErrorCode());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='SUCCEEDED',quota_state='CONSUMED' WHERE id=?", row.getId());
            assertEquals(
                    "JOB_REPLAY_NOT_ALLOWED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> fixture.delivery.replay(
                                            row.getId(), "quota-review", row.getVersion(), "reviewed", 42))
                            .getErrorCode());
            fixture.jdbc.update("""
                    UPDATE job_event_delivery
                    SET state='DELIVERY_UNKNOWN', quota_state='RESERVED',
                        quota_ref='original-unknown-reservation'
                    WHERE id=?
                    """, row.getId());
            fixture.delivery.replay(row.getId(), "quota-review", row.getVersion(), "confirmed duplicate risk", 42);
            assertEquals(0, fixture.bridge.settleReleased);
            assertTrue(fixture.jdbc
                    .queryForObject(
                            "SELECT change_summary_json FROM job_audit_event WHERE action='REPLAY'", String.class)
                    .contains("original-unknown-reservation"));
        }
    }

    @Test
    void pendingQuotaPreventsPrematureSentAggregate() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
            fixture.delivery.expand(outbox.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='SUCCEEDED' WHERE event_id=?", outbox.getEventId());
            fixture.jdbc.update("""
                    UPDATE job_event_delivery
                    SET quota_state='CONSUME_PENDING', quota_ref='q1:test:1'
                    WHERE id=(SELECT MIN(id) FROM job_event_delivery WHERE event_id=?)
                    """, outbox.getEventId());
            fixture.delivery.aggregateDue(100);
            assertEquals(
                    "PENDING",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            fixture.restart().settlePendingQuota(100);
            fixture.delivery.aggregateDue(100);
            assertEquals(
                    "SENT",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
        }
    }

    @Test
    void eventRetentionStartsAfterEveryDeliverySettlesAndUsesFrozenDays() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox outbox = fixture.outbox(
                    "jobExecutionFailed",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of("retention", Map.of("dedupDays", 7, "settingsVersion", 1))));
            fixture.delivery.expand(outbox.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='SUCCEEDED',quota_state='CONSUMED' WHERE event_id=?",
                    outbox.getEventId());
            fixture.jdbc.update("""
                    UPDATE job_event_delivery
                    SET quota_state='CONSUME_PENDING'
                    WHERE id=(SELECT MIN(id) FROM job_event_delivery WHERE event_id=?)
                    """, outbox.getEventId());
            fixture.delivery.aggregateDue(100);
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_outbox WHERE event_id=? AND expires_at IS NOT NULL",
                            Integer.class,
                            outbox.getEventId()));
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET quota_state='CONSUMED' WHERE event_id=?", outbox.getEventId());
            fixture.delivery.aggregateDue(100);
            Map<String, Object> times = fixture.jdbc.queryForMap(
                    "SELECT finished_at,expires_at FROM job_outbox WHERE event_id=?", outbox.getEventId());
            LocalDateTime finished = ((java.sql.Timestamp) times.get("finished_at")).toLocalDateTime();
            LocalDateTime expires = ((java.sql.Timestamp) times.get("expires_at")).toLocalDateTime();
            assertEquals(finished.plusDays(7), expires);
            assertEquals(
                    2,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_event_delivery WHERE event_id=? AND expires_at=?",
                            Integer.class,
                            outbox.getEventId(),
                            expires));
            assertFalse(fixture.bridge.lastPayload.containsKey("retention"));
        }
    }

    @Test
    void retentionChangesInvalidateReplayVersionsAndReplaysClearSiblingExpiryVersions() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            fixture.jdbc.update(
                    "UPDATE job_outbox SET payload_json=? WHERE event_id=?",
                    JsonMapper.builder().build().writeValueAsString(Map.of("retention", Map.of("dedupDays", 7))),
                    row.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='FAILED_FINAL',quota_state='RELEASED' WHERE event_id=?",
                    row.getEventId());
            assertEquals(1, fixture.delivery.aggregateDue(100));
            assertEquals(
                    "JOB_VERSION_CONFLICT",
                    assertThrows(
                                    BusinessException.class,
                                    () -> fixture.delivery.replay(
                                            row.getId(), "stale-expiry", row.getVersion(), "confirmed", 42))
                            .getErrorCode());
            int current = fixture.jdbc.queryForObject(
                    "SELECT version FROM job_event_delivery WHERE id=?", Integer.class, row.getId());
            assertEquals(row.getVersion() + 1, current);
            assertEquals(0, fixture.delivery.aggregateDue(100));
            long sibling = fixture.jdbc.queryForObject(
                    "SELECT id FROM job_event_delivery WHERE event_id=? AND id<>?",
                    Long.class,
                    row.getEventId(),
                    row.getId());
            int siblingVersion = fixture.jdbc.queryForObject(
                    "SELECT version FROM job_event_delivery WHERE id=?", Integer.class, sibling);
            fixture.delivery.replay(row.getId(), "fresh-expiry", current, "confirmed", 42);
            assertEquals(
                    siblingVersion + 1,
                    fixture.jdbc.queryForObject(
                            "SELECT version FROM job_event_delivery WHERE id=?", Integer.class, sibling));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_event_delivery WHERE event_id=? AND expires_at IS NOT NULL",
                            Integer.class,
                            row.getEventId()));
        }
    }

    @Test
    void permanentEventRetentionAndUnknownProtectionRemainIndependentOfGlobalDefaults() {
        try (Fixture fixture = new Fixture()) {
            JobOutbox permanent = fixture.outbox(
                    "jobExecutionFailed",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of("retention", Map.of("dedupDays", 0, "settingsVersion", 1))));
            fixture.delivery.expand(permanent.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='SUCCEEDED',quota_state='CONSUMED' WHERE event_id=?",
                    permanent.getEventId());
            fixture.delivery.aggregateDue(100);
            assertEquals(
                    "SENT",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_outbox WHERE event_id=?", String.class, permanent.getEventId()));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_outbox WHERE event_id=? AND expires_at IS NOT NULL",
                            Integer.class,
                            permanent.getEventId()));
            JobOutbox unknown = fixture.outbox(
                    "jobExecutionFailed",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of("retention", Map.of("dedupDays", 1, "settingsVersion", 1))));
            fixture.delivery.expand(unknown.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='DELIVERY_UNKNOWN',quota_state='RESERVED' WHERE event_id=?",
                    unknown.getEventId());
            fixture.delivery.aggregateDue(100);
            assertEquals(0, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_outbox
                            WHERE event_id=? AND (expires_at IS NOT NULL OR finished_at IS NOT NULL)
                            """, Integer.class, unknown.getEventId()));
            assertEquals(0, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_event_delivery
                            WHERE event_id=? AND expires_at IS NOT NULL
                            """, Integer.class, unknown.getEventId()));
        }
    }

    @Test
    void failedFinalAggregationDoesNotExtendRetentionAndReplayClearsBothExpiries() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            fixture.jdbc.update(
                    "UPDATE job_outbox SET payload_json=? WHERE event_id=?",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of("retention", Map.of("dedupDays", 0, "settingsVersion", 1))),
                    row.getEventId());
            fixture.jdbc.update(
                    "UPDATE job_event_delivery SET state='FAILED_FINAL',quota_state='RELEASED' WHERE event_id=?",
                    row.getEventId());
            fixture.delivery.aggregateDue(100);
            LocalDateTime finished = fixture.jdbc.queryForObject(
                    "SELECT finished_at FROM job_outbox WHERE event_id=?", LocalDateTime.class, row.getEventId());
            fixture.delivery.aggregateDue(100);
            assertEquals(
                    finished,
                    fixture.jdbc.queryForObject(
                            "SELECT finished_at FROM job_outbox WHERE event_id=?",
                            LocalDateTime.class,
                            row.getEventId()));
            fixture.delivery.replay(row.getId(), "permanent-replay", row.getVersion(), "operator confirmed", 42);
            assertEquals(0, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_command_receipt
                            WHERE request_id='permanent-replay' AND expires_at IS NOT NULL
                            """, Integer.class));
            assertEquals(0, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_outbox
                            WHERE event_id=? AND (finished_at IS NOT NULL OR expires_at IS NOT NULL)
                            """, Integer.class, row.getEventId()));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_event_delivery WHERE event_id=? AND expires_at IS NOT NULL",
                            Integer.class,
                            row.getEventId()));
        }
    }

    @Test
    void retainedReplayReceiptSurvivesEventCleanupButNewReplayCannotRecreateExpiredEvent() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            Map<String, Object> result =
                    fixture.delivery.replay(row.getId(), "retained-replay", row.getVersion(), "confirmed", 42);
            fixture.jdbc.update("DELETE FROM job_event_delivery WHERE event_id=?", row.getEventId());
            fixture.jdbc.update("DELETE FROM job_outbox WHERE event_id=?", row.getEventId());
            assertEquals(
                    result,
                    fixture.delivery.replay(row.getId(), "retained-replay", row.getVersion(), "different reason", 42));
            assertEquals(
                    "JOB_EVENT_NOT_RETAINED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> fixture.delivery.replay(
                                            row.getId(), "new-replay", row.getVersion(), "confirmed", 42))
                            .getErrorCode());
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_outbox", Integer.class));
        }
    }

    @Test
    void retainedReceiptWinsWhenDeliveryCleanupCommitsAfterTheInitialHint() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            Map<String, Object> result =
                    fixture.delivery.replay(row.getId(), "cleanup-race", row.getVersion(), "confirmed", 42);
            assertEquals(
                    result,
                    fixture.cleanupAfterHint(row.getId())
                            .replay(row.getId(), "cleanup-race", row.getVersion(), "same intent", 42));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_event_delivery WHERE id=?", Integer.class, row.getId()));
        }
    }

    @Test
    void newReplayRejectsDeliveryCleanupAfterTheInitialHintWithoutCreatingAReceipt() {
        try (Fixture fixture = new Fixture()) {
            JobEventDelivery row = fixture.replayable();
            assertEquals(
                    "JOB_EVENT_NOT_RETAINED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> fixture.cleanupAfterHint(row.getId())
                                            .replay(row.getId(), "new-cleanup-race", row.getVersion(), "confirmed", 42))
                            .getErrorCode());
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
        }
    }

    @Test
    void planningFailuresHaveDurableBoundedBackoffWithoutChangingPayload() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.throwOnPlan = true;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{\"executionId\":\"retained\"}");
            for (int attempt = 1; attempt <= 5; attempt++) {
                fixture.delivery.expandDue("planner", 100);
                assertEquals(
                        attempt,
                        fixture.jdbc.queryForObject(
                                "SELECT attempt_count FROM job_outbox WHERE event_id=?",
                                Integer.class,
                                outbox.getEventId()));
                assertEquals(
                        outbox.getPayloadJson(),
                        fixture.jdbc.queryForObject(
                                "SELECT payload_json FROM job_outbox WHERE event_id=?",
                                String.class,
                                outbox.getEventId()));
                if (attempt < 5) assertTrue(fixture.jdbc.queryForObject("""
                            SELECT next_attempt_at > CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            FROM job_outbox WHERE event_id=?
                            """, Boolean.class, outbox.getEventId()));
                fixture.jdbc.update(
                        "UPDATE job_outbox SET next_attempt_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE event_id=?",
                        outbox.getEventId());
            }
            assertEquals(
                    "PENDING_MANUAL",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            assertEquals(0, fixture.delivery.expandDue("planner", 100));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='EXPANSION_FAILED'", Integer.class));
            assertEquals(0, fixture.bridge.sent);
        }
    }

    @Test
    void hostRecipientLimitStopsPlanningImmediatelyWithOriginalEventIntact() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.recipientLimit = true;
            JobOutbox outbox = fixture.outbox("jobExecutionFailed", "{}");
            assertEquals(-1, fixture.delivery.expand(outbox.getEventId()));
            assertEquals(
                    "{}",
                    fixture.jdbc.queryForObject(
                            "SELECT payload_json FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            assertEquals(
                    "PENDING_MANUAL",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM job_outbox WHERE event_id=?", String.class, outbox.getEventId()));
            assertEquals(0, fixture.delivery.expandDue("planner", 100));
            assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_event_delivery", Integer.class));
        }
    }

    @Test
    void internalFailureEventsUseRegisteredNotificationContracts() {
        try (Fixture fixture = new Fixture()) {
            for (String type : List.of("EXECUTION_FAILED", "EXECUTION_TIMED_OUT", "EXECUTION_UNKNOWN")) {
                JobOutbox row = fixture.outbox(
                        type,
                        JsonMapper.builder()
                                .build()
                                .writeValueAsString(Map.of(
                                        "executionId",
                                        "1001",
                                        "state",
                                        "FAILED",
                                        "outcome",
                                        "FAILED",
                                        "reasonCode",
                                        "UPSTREAM_DOWN")));
                assertEquals(2, fixture.delivery.expand(row.getEventId()));
                assertEquals(
                        type.equals("EXECUTION_UNKNOWN") ? "jobEffectUnknown" : "jobExecutionFailed",
                        fixture.bridge.lastEventCode);
                assertEquals("FAILED", fixture.bridge.lastPayload.get("result"));
                assertEquals("UPSTREAM_DOWN", fixture.bridge.lastPayload.get("reason"));
            }
        }
    }

    @Test
    void internalSuccessExpandsDependenciesWithoutCallingUnregisteredNotifications() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.throwOnPlan = true;
            String payload = JsonMapper.builder()
                    .build()
                    .writeValueAsString(Map.of(
                            "dependencyRecipients",
                            List.of(Map.of(
                                    "triggerId",
                                    "901",
                                    "subscriptionVersion",
                                    1,
                                    "definitionId",
                                    "902",
                                    "scheduleVersion",
                                    1))));
            JobOutbox row = fixture.outbox("EXECUTION_SUCCEEDED", payload);
            assertEquals(2, fixture.delivery.expand(row.getEventId()));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_event_delivery WHERE kind='DEPENDENCY' AND state='PENDING'",
                            Integer.class));
            assertEquals(1, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_event_delivery
                            WHERE kind='NOTIFY' AND state='SKIPPED'
                              AND result_json::jsonb->>'stage'='NO_NOTIFICATION_EVENT'
                            """, Integer.class));
            assertEquals(0, fixture.delivery.expand(row.getEventId()));
        }
    }

    @Test
    void suppressedFailureKeepsAnExplicitReceiptAndSkipsRuleResolution() {
        try (Fixture fixture = new Fixture()) {
            fixture.bridge.throwOnPlan = true;
            JobOutbox row = fixture.outbox(
                    "EXECUTION_FAILED",
                    JsonMapper.builder().build().writeValueAsString(Map.of("notificationSuppressed", true)));
            assertEquals(1, fixture.delivery.expand(row.getEventId()));
            assertEquals(1, fixture.jdbc.queryForObject("""
                            SELECT COUNT(*) FROM job_event_delivery
                            WHERE state='SKIPPED' AND result_json::jsonb->>'stage'='ALERT_AGGREGATED'
                            """, Integer.class));
            assertTrue(fixture.delivery.claim("node") == null);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_delivery_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JobOutboxMapper outboxes;
        private final JobEventDeliveryMapper deliveries;
        private final JobCommandReceiptMapper receipts;
        private final FakeBridge bridge = new FakeBridge();
        private final JobDeliveryService delivery;
        private final JobAuditService audit;
        private final JobSettingsService settings;
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            bridge.jdbc = jdbc;
            jdbc.execute("CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128),config_value TEXT)");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS sys_notice(
                        id BIGINT PRIMARY KEY,
                        user_id BIGINT,
                        title VARCHAR(128),
                        content TEXT,
                        scene VARCHAR(64),
                        sender VARCHAR(64),
                        notice_type VARCHAR(32),
                        channel VARCHAR(64),
                        display BIGINT,
                        is_show BIGINT,
                        is_top BIGINT,
                        audience VARCHAR(32),
                        url VARCHAR(512),
                        create_time TIMESTAMP,
                        update_time TIMESTAMP)
                    """);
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
            var config = new MybatisConfiguration();
            config.setEnvironment(new Environment("delivery", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            AtomicLong ids = new AtomicLong(1_000_000);
            GlobalConfigUtils.setGlobalConfig(
                    config,
                    new GlobalConfig()
                            .setDbConfig(new GlobalConfig.DbConfig())
                            .setMetaObjectHandler(new MetaObjectHandler() {
                                @Override
                                public void insertFill(MetaObject row) {
                                    LocalDateTime now = jdbc.queryForObject(
                                            "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                                    if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                    if (row.hasSetter("createTime")) row.setValue("createTime", now);
                                    if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                                }

                                @Override
                                public void updateFill(MetaObject row) {}
                            }));
            config.addMapper(JobOutboxMapper.class);
            config.addMapper(JobEventDeliveryMapper.class);
            config.addMapper(JobCommandReceiptMapper.class);
            config.addMapper(JobAuditEventMapper.class);
            config.addMapper(SysConfigMapper.class);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            outboxes = session.getMapper(JobOutboxMapper.class);
            deliveries = session.getMapper(JobEventDeliveryMapper.class);
            receipts = session.getMapper(JobCommandReceiptMapper.class);
            var tx = new DataSourceTransactionManager(source);
            audit = new JobAuditService(
                    session.getMapper(JobAuditEventMapper.class),
                    jdbc,
                    JsonMapper.builder().build(),
                    validation.getValidator());
            settings = new JobSettingsService(
                    jdbc,
                    session.getMapper(SysConfigMapper.class),
                    JsonMapper.builder().build(),
                    audit,
                    tx);
            delivery = new JobDeliveryService(
                    jdbc,
                    tx,
                    outboxes,
                    deliveries,
                    receipts,
                    bridge,
                    JsonMapper.builder().build(),
                    null,
                    audit,
                    settings,
                    new JobAuthorizationWakeService(jdbc, JsonMapper.builder().build(), null, List.of()));
        }

        JobEventDelivery replayable() {
            JobOutbox outbox = outbox("jobExecutionFailed", "{}");
            delivery.expand(outbox.getEventId());
            JobEventDelivery row = deliveries.selectById(jdbc.queryForObject(
                    "SELECT MIN(id) FROM job_event_delivery WHERE event_id=?", Long.class, outbox.getEventId()));
            jdbc.update(
                    "UPDATE job_event_delivery SET state='FAILED_FINAL',attempt_count=5,result_json=? WHERE id=?",
                    JsonMapper.builder()
                            .build()
                            .writeValueAsString(Map.of(
                                    "remoteReceipt", "prior-receipt", "generationStartedAt", "2000-01-01T00:00:00")),
                    row.getId());
            return deliveries.selectById(row.getId());
        }

        JobDeliveryService restart() {
            return new JobDeliveryService(
                    jdbc,
                    new DataSourceTransactionManager(jdbc.getDataSource()),
                    outboxes,
                    deliveries,
                    receipts,
                    bridge,
                    JsonMapper.builder().build(),
                    null,
                    audit,
                    settings,
                    new JobAuthorizationWakeService(jdbc, JsonMapper.builder().build(), null, List.of()));
        }

        JobDeliveryService cleanupAfterHint(long deliveryId) {
            AtomicBoolean cleaned = new AtomicBoolean();
            var source = jdbc.getDataSource();
            JdbcTemplate interleaved = new JdbcTemplate(source) {
                @Override
                public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
                    List<T> result = super.queryForList(sql, type, args);
                    if (sql.equals("SELECT event_id FROM job_event_delivery WHERE id=?")
                            && cleaned.compareAndSet(false, true)) {
                        TransactionTemplate cleanup = new TransactionTemplate(new DataSourceTransactionManager(source));
                        cleanup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                        cleanup.executeWithoutResult(tx -> {
                            jdbc.queryForList(
                                    "SELECT id FROM job_outbox WHERE event_id=(SELECT event_id FROM job_event_delivery WHERE id=?) FOR UPDATE",
                                    Long.class,
                                    deliveryId);
                            jdbc.update("DELETE FROM job_event_delivery WHERE id=?", deliveryId);
                        });
                    }
                    return result;
                }
            };
            return new JobDeliveryService(
                    interleaved,
                    new DataSourceTransactionManager(source),
                    outboxes,
                    deliveries,
                    receipts,
                    bridge,
                    JsonMapper.builder().build(),
                    null,
                    audit,
                    settings,
                    new JobAuthorizationWakeService(jdbc, JsonMapper.builder().build(), null, List.of()));
        }

        JobOutbox outbox(String eventType, String payload) {
            JobOutbox row = new JobOutbox();
            row.setEventId(UUID.randomUUID().toString());
            row.setAggregateType("JOB_EXECUTION");
            row.setAggregateId(1001L);
            row.setEventType(eventType);
            row.setOccurredAt(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
            row.setPayloadJson(payload);
            row.setState("PENDING");
            row.setNextAttemptAt(
                    jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
            row.setAttemptCount(0);
            row.setVersion(1);
            outboxes.insert(row);
            return row;
        }

        JobEventDelivery insertDependency(String eventId, String trigger, int version) {
            JobEventDelivery row = new JobEventDelivery();
            row.setEventId(eventId);
            row.setKind("DEPENDENCY");
            row.setTargetKey("DEPENDENCY:" + trigger + ":" + version + ":" + eventId);
            row.setTargetSnapshotJson(JsonMapper.builder()
                    .build()
                    .writeValueAsString(Map.of(
                            "format", 1, "channel", "DEPENDENCY", "triggerId", "901", "subscriptionVersion", version)));
            row.setQuotaState("NONE");
            row.setReplayGeneration(0);
            row.setState("PENDING");
            row.setNextAttemptAt(
                    jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
            row.setAttemptCount(0);
            row.setVersion(1);
            deliveries.insert(row);
            return row;
        }

        @Override
        public void close() {
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }

    private static final class FakeBridge implements JobNotificationBridge {
        private final Deque<SendResult> outcomes = new ArrayDeque<>();
        String lastEventCode;
        Map<String, String> lastPayload = Map.of();
        boolean reserve = true;
        boolean inapp = false;
        boolean throwOnPlan = false;
        boolean recipientLimit = false;
        boolean throwOnSend = false;
        boolean throwOnSettle = false;
        int targetCount = 2;
        int sent = 0;
        int settleConsumed = 0;
        int settleReleased = 0;
        JdbcTemplate jdbc;
        Runnable afterSend = () -> {};

        @Override
        public List<Target> plan(String eventCode, Map<String, String> payload) {
            lastEventCode = eventCode;
            lastPayload = payload;
            if (throwOnPlan) throw new IllegalStateException("planning fixture");
            if (recipientLimit) throw new RecipientLimitException();
            String channel = inapp ? "INAPP" : "EMAIL";
            return java.util.stream.IntStream.range(0, targetCount)
                    .mapToObj(index -> new Target(
                            "recipient:" + index,
                            channel,
                            JsonMapper.builder().build().writeValueAsString(Map.of("format", 1, "channel", channel))))
                    .toList();
        }

        @Override
        public boolean eligible(Target target) {
            return true;
        }

        @Override
        public Quota reserveQuota(Target target, String deliveryKey, String priorReference) {
            return reserve ? new Quota("q1:test:1", true) : new Quota(null, false);
        }

        @Override
        public void settleQuota(Target target, String deliveryKey, String reference, boolean consumed) {
            assertTrue(
                    !org.springframework.transaction.support.TransactionSynchronizationManager
                            .isActualTransactionActive());
            if (throwOnSettle) throw new IllegalStateException("quota settle fixture");
            if (consumed) settleConsumed++;
            else settleReleased++;
        }

        @Override
        public SendResult sendOnce(Target target, String deliveryKey) {
            sent++;
            assertEquals(
                    inapp,
                    org.springframework.transaction.support.TransactionSynchronizationManager
                            .isActualTransactionActive());
            if (inapp)
                jdbc.update(
                        "INSERT INTO sys_notice(id,title) VALUES(?,?)",
                        Math.addExact(9_000L, sent),
                        "Local notice fixture");
            if (throwOnSend) throw new IllegalStateException("transport fixture");
            afterSend.run();
            return outcomes.isEmpty()
                    ? new SendResult(Outcome.CONFIRMED_SENT, "TEST", "receipt")
                    : outcomes.removeFirst();
        }
    }
}
