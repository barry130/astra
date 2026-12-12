package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinDeviceFlowService.AttemptView;
import com.astral.checkin.CheckinDtos.DeviceFlowAdmission;
import com.astral.checkin.CheckinDtos.DeviceFlowAvailability;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttempt;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttemptMapper;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL persistence fixture for the device-flow state machine: real races through public behavior with
 * two database connections and no reflection into private methods. Migrations load the table baseline and the
 * constraint migration (V20261119001 and V20261119002), so status and ownership checks are real PostgreSQL behavior.
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class CheckinDeviceFlowPersistenceTest {

    private static final long ACTOR = 41L;
    private static final String BEGIN_JSON = """
            {"device_code":"DEV123","user_code":"ABCD-EFGH","verification_uri":"https://provider.example.com/activate","verification_uri_complete":"https://provider.example.com/activate?user_code=ABCD-EFGH","expires_in":600,"interval":7}
            """;
    private static final String PENDING_JSON = """
            {"error":"authorization_pending"}
            """;
    private static final String GRANTED_JSON = """
            {"access_token":"ACC-NEW","refresh_token":"RT-NEW","expires_in":3600}
            """;
    private static final String TRANSPORT_JSON = """
            {"error":"temporarily_unavailable"}
            """;
    private static final String REFRESH_JSON = """
            {"access_token":"ACC-R","refresh_token":"RT-R","expires_in":3600}
            """;

    @Test
    void grantedCandidateVerifiesBeforeCredentialActivationAndOutboxCommit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView started = fixture.service.startDeviceFlow(accountId, ACTOR, "verify-success", 1);
            fixture.pushPollDue(Long.parseLong(started.id()));
            fixture.connector.enqueueJson(200, GRANTED_JSON);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> "VERIFIED".equals(fixture.text("SELECT state FROM checkin_auth_attempt")), "verified");
            assertEquals("v1|ACC-NEW", fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals("VALID", fixture.text("SELECT session_health FROM checkin_account"));
            assertTrue(fixture.connector.calls.contains("GET /profile/me"));
            assertTrue(fixture.connector.inTransaction.stream().noneMatch(Boolean::booleanValue));
            assertEquals(
                    1,
                    fixture.count("SELECT COUNT(*) FROM job_outbox WHERE event_type='checkinAuthorizationCompleted'"));
        }
    }

    @Test
    void poolExhaustionRetainsCandidateAndKeepsBoundedRetryWithoutGate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.jdbc.update("""
                    INSERT INTO checkin_proxy_group(
                        id,name,strategy,sticky_scope,enabled,health_policy_json,selection_cursor,
                        version,create_time,update_time)
                    VALUES(77,'empty-pool','ROUND_ROBIN','EXECUTION',TRUE,'{}',0,1,
                        CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            fixture.jdbc.update(
                    "UPDATE checkin_account SET use_proxy_pool=true, proxy_group_id=77 WHERE id=?", accountId);
            long attemptId = fixture.stageExchangeCandidate(accountId, false);
            long baseEpoch = fixture.longValue("SELECT lease_epoch FROM checkin_auth_attempt WHERE id=?", attemptId);
            fixture.service.startWorker();
            fixture.awaitUntil(() -> fixture.bool("""
                            SELECT lease_until IS NOT NULL
                              AND lease_until > CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                              AND lease_until <= CURRENT_TIMESTAMP AT TIME ZONE 'UTC' + INTERVAL '8 seconds'
                            FROM checkin_auth_attempt WHERE id=?
                            """, attemptId), "pool backoff lease");
            assertEquals("EXCHANGING", fixture.text("SELECT state FROM checkin_auth_attempt WHERE id=?", attemptId));
            assertTrue(
                    fixture.bool(
                            "SELECT candidate_credentials_cipher IS NOT NULL FROM checkin_auth_attempt WHERE id=?",
                            attemptId),
                    "single-use candidate must be retained");
            assertTrue(
                    fixture.bool("SELECT access_token_cipher IS NULL FROM checkin_account WHERE id=?", accountId),
                    "no credential may be installed while the pool is unusable");
            long firstEpoch = fixture.longValue("SELECT lease_epoch FROM checkin_auth_attempt WHERE id=?", attemptId);
            assertEquals(baseEpoch + 1, firstEpoch);
            fixture.awaitUntil(
                    () -> fixture.longValue("SELECT lease_epoch FROM checkin_auth_attempt WHERE id=?", attemptId)
                            >= firstEpoch + 1,
                    "second bounded retry after backoff expiry");
            assertEquals("EXCHANGING", fixture.text("SELECT state FROM checkin_auth_attempt WHERE id=?", attemptId));
            assertTrue(fixture.bool("""
                            SELECT candidate_credentials_cipher IS NOT NULL AND failure_code IS NULL
                            FROM checkin_auth_attempt WHERE id=?
                            """, attemptId), "bounded retries keep the candidate and stay failure-free");
        }
    }

    @Test
    void subjectMismatchLeavesExistingCredentialsUntouched() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedRefreshAccount("VALID", false);
            fixture.jdbc.update("UPDATE checkin_account SET expected_subject='different' WHERE id=?", accountId);
            fixture.connector.enqueueJson(200, REFRESH_JSON);
            fixture.connector.enqueueJson(200, "{\"subject\":\"wrong-subject\"}");
            AttemptView result = fixture.service.refreshProviderGrant(accountId, ACTOR, "verify-mismatch", 1);
            assertEquals("FAILED", result.state());
            assertEquals("v1|ACC-OLD", fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals(3L, fixture.longValue("SELECT credential_version FROM checkin_account"));
            assertEquals(0, fixture.count("SELECT COUNT(*) FROM job_outbox"));
        }
    }

    @Test
    void staleCandidateEpochCancelsWithoutChangingCredentials() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.stageExchangeCandidate(accountId, false);
            fixture.jdbc.update(
                    "UPDATE checkin_account SET credential_version=credential_version+1 WHERE id=?", accountId);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> "CANCELLED".equals(fixture.text("SELECT state FROM checkin_auth_attempt")),
                    "stale cancelled");
            assertNull(fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals(0, fixture.count("SELECT COUNT(*) FROM job_outbox"));
        }
    }

    @Test
    void expiredExchangeCandidateIsTerminalAndPreservesOldCredentials() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedRefreshAccount("VALID", false);
            fixture.stageExchangeCandidate(accountId, true);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> "EXPIRED".equals(fixture.text("SELECT state FROM checkin_auth_attempt")), "expired exchange");
            assertEquals("v1|ACC-OLD", fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals(3L, fixture.longValue("SELECT credential_version FROM checkin_account"));
        }
    }

    @Test
    void startReplayReturnsSameAttemptWithoutSecondProviderBegin() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView first = fixture.service.startDeviceFlow(accountId, ACTOR, "req-1", 1);
            assertEquals("PENDING", first.state());
            assertNotNull(first.verification());
            assertEquals("ABCD-EFGH", first.verification().userCode());
            assertEquals(
                    "https://provider.example.com/activate?user_code=ABCD-EFGH",
                    first.verification().verificationUriComplete());
            assertEquals(7L, first.verification().intervalSeconds());

            AttemptView replay = fixture.service.startDeviceFlow(accountId, ACTOR, "req-1", 1);
            assertEquals(first.id(), replay.id());
            assertEquals("PENDING", replay.state());
            assertEquals(1, fixture.connector.begins());
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_auth_attempt"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_command_receipt WHERE request_id='req-1'"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='DEVICE_FLOW_STARTED'"));
            assertEquals(7, fixture.integer("SELECT poll_interval_seconds FROM checkin_auth_attempt"));
        }
    }

    @Test
    void startRejectsSameRequestIdWithDifferentBodyOrActor() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            fixture.service.startDeviceFlow(accountId, ACTOR, "req-2", 1);

            fixture.connector.enqueueJson(200, BEGIN_JSON);
            BusinessException conflict = assertThrows(
                    BusinessException.class, () -> fixture.service.startDeviceFlow(accountId, ACTOR, "req-2", 2));
            assertEquals("JOB_REQUEST_ID_CONFLICT", conflict.getErrorCode());

            fixture.connector.enqueueJson(200, BEGIN_JSON);
            BusinessException foreign = assertThrows(
                    BusinessException.class, () -> fixture.service.startDeviceFlow(accountId, 42L, "req-2", 1));
            assertEquals("Authorization attempt not found", foreign.getMessage());
            assertEquals(1, fixture.connector.begins());
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_command_receipt"));
        }
    }

    @Test
    void cancelDuringInFlightPollPreventsLateGrantPersistence() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView started = fixture.service.startDeviceFlow(accountId, ACTOR, "cancel-race", 1);
            long attemptId = Long.parseLong(started.id());
            fixture.pushPollDue(attemptId);
            Gate gate = new Gate(fixture.connector.response(200, GRANTED_JSON));
            fixture.connector.enqueue(gate);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> fixture.longValue("SELECT lease_epoch FROM checkin_auth_attempt") >= 1, "poll lease claimed");

            AttemptView cancelled = fixture.service.cancelDeviceFlow(attemptId, ACTOR, "cancel-1");
            assertEquals("CANCELLED", cancelled.state());
            gate.release();
            Thread.sleep(1_000);

            assertEquals("CANCELLED", fixture.text("SELECT state FROM checkin_auth_attempt"));
            assertNull(fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals(
                    0, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='DEVICE_GRANT_PERSISTED'"));
            assertTrue(fixture.connector.inTransaction.stream().noneMatch(Boolean::booleanValue));
        }
    }

    @Test
    void externallyBumpedCredentialVersionRejectsLateGrantAsStale() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView started = fixture.service.startDeviceFlow(accountId, ACTOR, "stale-race", 1);
            long attemptId = Long.parseLong(started.id());
            fixture.pushPollDue(attemptId);
            Gate gate = new Gate(fixture.connector.response(200, GRANTED_JSON));
            fixture.connector.enqueue(gate);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> fixture.longValue("SELECT lease_epoch FROM checkin_auth_attempt") >= 1, "poll lease claimed");

            fixture.jdbc.update(
                    "UPDATE checkin_account SET credential_version=credential_version+1 WHERE id=?", accountId);
            gate.release();
            fixture.awaitUntil(
                    () -> "STALE_CREDENTIALS".equals(fixture.text("SELECT failure_code FROM checkin_auth_attempt")),
                    "late grant rejected");

            assertEquals("CANCELLED", fixture.text("SELECT state FROM checkin_auth_attempt"));
            assertNull(fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals(
                    0, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='DEVICE_GRANT_PERSISTED'"));
        }
    }

    @Test
    void secondWorkerCannotClaimPollHeldByFirstWorker() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView started = fixture.service.startDeviceFlow(accountId, ACTOR, "dual-claim", 1);
            long attemptId = Long.parseLong(started.id());
            fixture.pushPollDue(attemptId);
            Gate gate = new Gate(fixture.connector.response(200, PENDING_JSON));
            fixture.connector.enqueue(gate);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> fixture.longValue("SELECT lease_epoch FROM checkin_auth_attempt") >= 1, "poll lease claimed");
            fixture.awaitUntil(() -> fixture.connector.polls() == 1, "provider poll started");

            CheckinDeviceFlowService second = fixture.newService();
            second.startWorker();
            Thread.sleep(1_500);
            assertEquals(1, fixture.connector.polls());
            assertTrue(
                    fixture.text("SELECT lease_owner FROM checkin_auth_attempt").startsWith("node:"));
            second.stopWorker();
            gate.release();
            fixture.awaitUntil(
                    () -> fixture.text("SELECT lease_owner FROM checkin_auth_attempt") == null, "lease released");
            assertEquals("PENDING", fixture.text("SELECT state FROM checkin_auth_attempt"));
            assertTrue(fixture.connector.inTransaction.stream().noneMatch(Boolean::booleanValue));
        }
    }

    @Test
    void transportFailureBacksOffPersistedIntervalAndNextPoll() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView started = fixture.service.startDeviceFlow(accountId, ACTOR, "backoff", 1);
            long attemptId = Long.parseLong(started.id());
            fixture.pushPollDue(attemptId);
            fixture.connector.enqueueJson(400, TRANSPORT_JSON);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> fixture.integer("SELECT poll_interval_seconds FROM checkin_auth_attempt") == 14,
                    "transport backoff persisted");

            assertEquals("PENDING", fixture.text("SELECT state FROM checkin_auth_attempt"));
            assertNull(fixture.text("SELECT lease_owner FROM checkin_auth_attempt"));
            assertTrue(fixture.bool("SELECT next_poll_at IS NOT NULL FROM checkin_auth_attempt"));
        }
    }

    @Test
    void stagedAttemptsExpireThroughSweepWithoutProviderCall() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            CheckinAuthAttempt attempt = new CheckinAuthAttempt();
            attempt.setAccountId(accountId);
            attempt.setGeneration(1L);
            attempt.setKind("DEVICE_CODE");
            attempt.setState("CREATED");
            attempt.setBaseCredentialVersion(0L);
            attempt.setRequestedBy(ACTOR);
            attempt.setLeaseEpoch(0L);
            attempt.setExpiresAt(fixture.utc().minusMinutes(1));
            fixture.attempts.insert(attempt);

            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> "EXPIRED".equals(fixture.text("SELECT state FROM checkin_auth_attempt")),
                    "staged attempt expired");
            assertEquals("STAGE_WINDOW_ELAPSED", fixture.text("SELECT failure_code FROM checkin_auth_attempt"));
            assertEquals(0, fixture.connector.calls.size());
        }
    }

    @Test
    void getSuppressesVerificationForExpiredOrSupersededAttempts() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView first = fixture.service.startDeviceFlow(accountId, ACTOR, "get-1", 1);
            long attemptId = Long.parseLong(first.id());
            assertNotNull(fixture.service.authAttempt(attemptId, ACTOR).verification());

            fixture.jdbc.update(
                    "UPDATE checkin_auth_attempt SET expires_at=? WHERE id=?",
                    fixture.utc().minusMinutes(1),
                    attemptId);
            AttemptView expired = fixture.service.authAttempt(attemptId, ACTOR);
            assertEquals("EXPIRED", expired.state());
            assertNull(expired.verification());

            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView second = fixture.service.startDeviceFlow(accountId, ACTOR, "get-2", 1);
            assertEquals("PENDING", second.state());
            AttemptView superseded = fixture.service.authAttempt(attemptId, ACTOR);
            assertEquals("CANCELLED", superseded.state());
            assertNull(superseded.verification());
            BusinessException foreign =
                    assertThrows(BusinessException.class, () -> fixture.service.authAttempt(attemptId, 42L));
            assertEquals("Authorization attempt not found", foreign.getMessage());
        }
    }

    @Test
    void manualRefreshRotatesOnceAndReplaySkipsSecondRotation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedRefreshAccount("UNVERIFIED", false);
            fixture.connector.enqueueJson(200, REFRESH_JSON);
            AttemptView refreshed = fixture.service.refreshProviderGrant(accountId, ACTOR, "refresh-1", 1);
            assertEquals("TOKEN_REFRESH", refreshed.kind());
            assertEquals("VERIFIED", refreshed.state());
            assertNull(refreshed.verification());

            assertEquals("v1|ACC-R", fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals("v1|RT-R", fixture.text("SELECT refresh_token_cipher FROM checkin_account"));
            assertEquals(4L, fixture.longValue("SELECT credential_version FROM checkin_account"));
            assertEquals(2, fixture.integer("SELECT generation FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals(2, fixture.integer("SELECT auth_generation FROM checkin_account"));
            assertNull(fixture.text("SELECT refresh_owner FROM checkin_account"));
            assertNull(fixture.text("SELECT refresh_lease_until FROM checkin_account"));
            assertTrue(fixture.bool("SELECT next_refresh_at IS NOT NULL FROM checkin_account"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals(1, fixture.connector.refreshes());

            AttemptView replay = fixture.service.refreshProviderGrant(accountId, ACTOR, "refresh-1", 1);
            assertEquals(refreshed.id(), replay.id());
            assertEquals(1, fixture.connector.refreshes());
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_command_receipt WHERE request_id='refresh-1'"));
        }
    }

    @Test
    void refreshReDriveAfterCrashFinalizesSingleRow() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedRefreshAccount("UNVERIFIED", false);
            fixture.jdbc.update("UPDATE checkin_account SET auth_generation=2 WHERE id=?", accountId);
            CheckinAuthAttempt crashRow = new CheckinAuthAttempt();
            crashRow.setAccountId(accountId);
            crashRow.setGeneration(2L);
            crashRow.setKind("TOKEN_REFRESH");
            crashRow.setState("CREATED");
            crashRow.setBaseCredentialVersion(3L);
            crashRow.setRequestedBy(ACTOR);
            crashRow.setLeaseEpoch(0L);
            fixture.attempts.insert(crashRow);
            String hash = requestHash("TOKEN_REFRESH", accountId, ACTOR, "refresh-2", "1");
            String receiptSql = """
                    INSERT INTO job_command_receipt
                        (id,namespace,command_kind,target_ref,request_id,request_hash,actor_id,state,result_json,version,
                         create_by,update_by,create_time,update_time)
                    VALUES(%d,'checkin','TOKEN_REFRESH','%d','refresh-2','%s',41,'PENDING','{"attemptId":%d}',1,41,41,
                           CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    """.formatted(fixture.ids.incrementAndGet(), accountId, hash, crashRow.getId());
            fixture.jdbc.update(receiptSql);

            fixture.connector.enqueueJson(200, REFRESH_JSON);
            AttemptView view = fixture.service.refreshProviderGrant(accountId, ACTOR, "refresh-2", 1);
            assertEquals("VERIFIED", view.state());
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals("VERIFIED", fixture.text("SELECT state FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals(1, fixture.connector.refreshes());
            assertEquals(2, fixture.integer("SELECT generation FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals(2, fixture.integer("SELECT auth_generation FROM checkin_account"));
            assertEquals("v1|ACC-R", fixture.text("SELECT access_token_cipher FROM checkin_account"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_command_receipt"));
        }
    }

    @Test
    void workerRefreshClaimsOnlyDueHealthyAccounts() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long healthy = fixture.seedRefreshAccount("UNVERIFIED", true);
            long degraded = fixture.seedRefreshAccount("AUTH_REQUIRED", true);
            fixture.connector.enqueueJson(200, REFRESH_JSON);
            fixture.service.startWorker();
            fixture.awaitUntil(
                    () -> fixture.longValue("SELECT credential_version FROM checkin_account WHERE id=?", healthy) == 4,
                    "due account refreshed");

            assertEquals(
                    "v1|RT-OLD", fixture.text("SELECT refresh_token_cipher FROM checkin_account WHERE id=?", degraded));
            assertNull(fixture.text("SELECT refresh_owner FROM checkin_account WHERE id=?", degraded));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals("VERIFIED", fixture.text("SELECT state FROM checkin_auth_attempt WHERE kind='TOKEN_REFRESH'"));
            assertEquals(1, fixture.connector.refreshes());
        }
    }

    @Test
    void startReplaySurvivesChangedAdmissionAndAccountVersion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView first = fixture.service.startDeviceFlow(accountId, ACTOR, "start-replay", 1);
            fixture.jdbc.update("UPDATE checkin_account SET version=version+? WHERE id=?", 1, accountId);
            when(fixture.checkins.deviceFlowAdmission(accountId))
                    .thenReturn(new DeviceFlowAdmission(DeviceFlowAvailability.DISABLED));
            assertEquals(
                    first.id(),
                    fixture.service
                            .startDeviceFlow(accountId, ACTOR, "start-replay", 1)
                            .id());
            assertEquals(1, fixture.connector.begins());
            assertThrows(
                    BusinessException.class, () -> fixture.service.startDeviceFlow(accountId, ACTOR, "start-new", 2));
        }
    }

    @Test
    void refreshReplayPrecedesLiveVersionAndRefreshTokenChecks() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedRefreshAccount("UNVERIFIED", false);
            fixture.connector.enqueueJson(200, REFRESH_JSON);
            AttemptView first = fixture.service.refreshProviderGrant(accountId, ACTOR, "refresh-old", 1);
            fixture.jdbc.update(
                    "UPDATE checkin_account SET version=version+1, refresh_token_cipher=NULL WHERE id=?", accountId);
            assertEquals(
                    first.id(),
                    fixture.service
                            .refreshProviderGrant(accountId, ACTOR, "refresh-old", 1)
                            .id());
            assertEquals(1, fixture.connector.refreshes());
        }
    }

    @Test
    void terminalReceiptExpiryAndTombstoneNeverReopenAuthorization() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView first = fixture.service.startDeviceFlow(accountId, ACTOR, "expired-start", 1);
            fixture.jdbc.update(
                    "UPDATE job_command_receipt SET expires_at=? WHERE request_id='expired-start'",
                    fixture.utc().minusDays(1));
            assertEquals(
                    first.id(),
                    fixture.service
                            .startDeviceFlow(accountId, ACTOR, "expired-start", 1)
                            .id());
            fixture.service.cancelDeviceFlow(Long.parseLong(first.id()), ACTOR, "stop-one");
            fixture.jdbc.update(
                    "UPDATE job_command_receipt SET expires_at=? WHERE request_id='expired-start'",
                    fixture.utc().minusDays(1));
            BusinessException expired = assertThrows(
                    BusinessException.class,
                    () -> fixture.service.startDeviceFlow(accountId, ACTOR, "expired-start", 1));
            assertEquals("JOB_REQUEST_ID_EXPIRED", expired.getErrorCode());
            fixture.jdbc.update("""
                    UPDATE job_command_receipt
                    SET state='TOMBSTONE', result_json='{}', expires_at=NULL
                    WHERE request_id='expired-start'
                    """);
            BusinessException tombstone = assertThrows(
                    BusinessException.class,
                    () -> fixture.service.startDeviceFlow(accountId, ACTOR, "expired-start", 1));
            assertEquals("JOB_REQUEST_ID_EXPIRED", tombstone.getErrorCode());
            assertEquals(1, fixture.connector.begins());
        }
    }

    @Test
    void cancellingAttemptPersistsOneReplayableReceiptAndAudit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            long attemptId = Long.parseLong(fixture.service
                    .startDeviceFlow(accountId, ACTOR, "cancel-start", 1)
                    .id());
            AttemptView first = fixture.service.cancelDeviceFlow(attemptId, ACTOR, "cancel-once");
            assertEquals("CANCELLED", first.state());
            assertEquals(first, fixture.service.cancelDeviceFlow(attemptId, ACTOR, "cancel-once"));
            assertEquals(
                    1,
                    fixture.count("SELECT COUNT(*) FROM job_command_receipt WHERE command_kind='AUTH_ATTEMPT_CANCEL'"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='DEVICE_FLOW_CANCELLED'"));
            assertTrue(fixture.bool("""
                    SELECT expires_at > CURRENT_TIMESTAMP AT TIME ZONE 'UTC' + INTERVAL '29 days'
                    FROM job_command_receipt WHERE request_id='cancel-once'
                    """));
        }
    }

    @Test
    void activeAuthorizationIsRequesterScopedAndClosesAfterCancellation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long accountId = fixture.seedDeviceAccount();
            assertNull(fixture.service.activeAuthorization(accountId, ACTOR));
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView first = fixture.service.startDeviceFlow(accountId, ACTOR, "reopen", 1);
            assertEquals(first, fixture.service.activeAuthorization(accountId, ACTOR));
            assertNull(fixture.service.activeAuthorization(accountId, ACTOR + 1));
            fixture.service.cancelDeviceFlow(Long.parseLong(first.id()), ACTOR, "close-reopen");
            assertNull(fixture.service.activeAuthorization(accountId, ACTOR));
            assertEquals("DONE", fixture.text("SELECT state FROM job_command_receipt WHERE request_id='reopen'"));
        }
    }

    @Test
    void zeroDedupDaysRetainsTerminalAuthorizationReceiptPermanently() throws Exception {
        try (Fixture fixture = new Fixture()) {
            when(fixture.settings.current())
                    .thenReturn(new JobSettingsService.Settings(1, Map.of("retention", Map.of("dedupDays", 0))));
            long accountId = fixture.seedDeviceAccount();
            fixture.connector.enqueueJson(200, BEGIN_JSON);
            AttemptView first = fixture.service.startDeviceFlow(accountId, ACTOR, "retain-forever", 1);
            fixture.service.cancelDeviceFlow(Long.parseLong(first.id()), ACTOR, "cancel-forever");
            assertEquals(
                    "DONE", fixture.text("SELECT state FROM job_command_receipt WHERE request_id='retain-forever'"));
            assertNull(fixture.text("SELECT expires_at FROM job_command_receipt WHERE request_id='retain-forever'"));
            assertEquals(
                    first.id(),
                    fixture.service
                            .startDeviceFlow(accountId, ACTOR, "retain-forever", 1)
                            .id());
        }
    }

    /** Service formula mirror: SHA-256 over commandKind|accountId|actorId|requestId|expectedVersion. */
    private static String requestHash(
            String kind, long accountId, long actorId, String requestId, String expectedVersion) {
        String material = kind + "|" + accountId + "|" + actorId + "|" + requestId + "|" + expectedVersion;
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class Gate {
        private final CountDownLatch open = new CountDownLatch(1);
        private final CheckinHttpTransport.Response payload;

        Gate(CheckinHttpTransport.Response payload) {
            this.payload = payload;
        }

        void release() {
            open.countDown();
        }
    }

    private final class GatedConnector implements CheckinHttpTransport.Connector {
        private final Deque<Object> queue = new ArrayDeque<>();
        final List<String> calls = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        final List<Boolean> inTransaction = new ArrayList<>();

        void enqueue(Object entry) {
            queue.addLast(entry);
        }

        CheckinHttpTransport.Response response(int status, String json) {
            return new CheckinHttpTransport.Response(
                    status, Map.of("Content-Type", List.of("application/json")), json.getBytes(StandardCharsets.UTF_8));
        }

        void enqueueJson(int status, String json) {
            queue.addLast(response(status, json));
        }

        int begins() {
            return (int) calls.stream()
                    .filter(call -> call.contains("/oauth/device/code"))
                    .count();
        }

        int polls() {
            return (int) bodies.stream()
                    .filter(body -> body.contains("grant_type=urn"))
                    .count();
        }

        int refreshes() {
            return (int) bodies.stream()
                    .filter(body -> body.contains("grant_type=refresh_token"))
                    .count();
        }

        @Override
        public CheckinHttpTransport.Response exchange(
                URI uri, String method, Map<String, String> headers, byte[] body, Instant deadline, Runnable beforeSend)
                throws IOException, InterruptedException {
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            calls.add(method + " " + uri.getPath());
            bodies.add(new String(body, StandardCharsets.UTF_8));
            Object entry = queue.pollFirst();
            if (entry instanceof Gate gate) {
                try {
                    if (!gate.open.await(30, TimeUnit.SECONDS)) {
                        throw new IOException("GATE_TIMEOUT");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException("GATE_INTERRUPTED");
                }
                entry = gate.payload;
            }
            beforeSend.run();
            if (entry == null && "/profile/me".equals(uri.getPath())) {
                entry = response(200, "{\"subject\":\"subject-1\"}");
            }
            if (entry instanceof IOException failure) {
                throw failure;
            }
            if (entry == null) {
                throw new IOException("QUEUE_EMPTY");
            }
            return (CheckinHttpTransport.Response) entry;
        }
    }

    private final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "device_flow_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final CheckinSiteMapper sites;
        private final CheckinAccountMapper accounts;
        private final CheckinProviderMapper providers;
        private final CheckinAuthAttemptMapper attempts;
        private final CheckinProxyService proxies;
        private final JobAuditEventMapper audits;
        private final JobCommandReceiptMapper receipts;
        private final JobOutboxMapper outbox;
        private final ObjectProvider<CheckinSiteSessionAdapter> siteAdapters;
        private final TransactionTemplate tx;
        private final PluginRegistry plugins = mock(PluginRegistry.class);
        private final CheckinService checkins = mock(CheckinService.class);
        private final JobCredentialVault vault = mock(JobCredentialVault.class);
        private final JobSettingsService settings = mock(JobSettingsService.class);
        private final GatedConnector connector = new GatedConnector();
        private final CheckinHttpTransport transport = new CheckinHttpTransport(connector);
        private final ObjectProvider<CheckinDeviceProviderAdapter> adapters;
        private final CheckinDeviceFlowService service;
        private final List<CheckinDeviceFlowService> extra = new ArrayList<>();
        private final long siteId;
        private final long providerId;
        private final long workflowId;
        private final AtomicLong ids = new AtomicLong(1_000_000);

        private Fixture() throws Exception {
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
            when(settings.current()).thenReturn(new JobSettingsService.Settings(1, JobPolicyRules.defaults()));
            when(checkins.deviceFlowAdmission(anyLong()))
                    .thenReturn(new DeviceFlowAdmission(DeviceFlowAvailability.AVAILABLE));
            when(vault.seal(anyString(), anyLong(), anyString(), anyLong(), anyString()))
                    .thenAnswer(invocation -> "v1|" + invocation.getArgument(4));
            when(vault.open(anyString(), anyLong(), anyString(), anyString())).thenAnswer(invocation -> {
                String stored = invocation.getArgument(3);
                return stored != null && stored.startsWith("v1|") ? stored.substring(3) : null;
            });

            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            DriverManagerDataSource source =
                    new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            java.nio.file.Path migrations = java.nio.file.Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration");
            try (Connection connection = source.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
                String proxyLifecycle =
                        Files.readString(migrations.resolve("V20261120007__checkin_proxy_lifecycle.sql"));
                statement.execute(proxyLifecycle.substring(0, proxyLifecycle.indexOf("-- Registration follows")));
                String protocols = Files.readString(migrations.resolve("V20261129001__checkin_proxy_protocols.sql"));
                statement.execute(protocols.substring(0, protocols.indexOf("LOCK TABLE")));
                statement.execute(
                        Files.readString(migrations.resolve("V20261129002__checkin_proxy_subscriptions.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261129005__checkin_proxy_deletion.sql")));
            }

            MybatisConfiguration config = new MybatisConfiguration();
            config.setEnvironment(new Environment("device-flow", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            GlobalConfig global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject metaObject) {
                    if (metaObject.hasSetter("id") && metaObject.getValue("id") == null) {
                        metaObject.setValue("id", ids.incrementAndGet());
                    }
                    if (metaObject.hasSetter("createTime") && metaObject.getValue("createTime") == null) {
                        metaObject.setValue("createTime", utc());
                    }
                    if (metaObject.hasSetter("updateTime") && metaObject.getValue("updateTime") == null) {
                        metaObject.setValue("updateTime", utc());
                    }
                }

                @Override
                public void updateFill(MetaObject metaObject) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            config.addMapper(CheckinSiteMapper.class);
            config.addMapper(CheckinAccountMapper.class);
            config.addMapper(CheckinProviderMapper.class);
            config.addMapper(CheckinAuthAttemptMapper.class);
            config.addMapper(JobAuditEventMapper.class);
            config.addMapper(JobCommandReceiptMapper.class);
            config.addMapper(JobOutboxMapper.class);
            config.addMapper(CheckinProxyGroupMapper.class);
            config.addMapper(CheckinProxyNodeMapper.class);
            config.addMapper(CheckinProxyLeaseMapper.class);
            SqlSessionTemplate session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            sites = session.getMapper(CheckinSiteMapper.class);
            accounts = session.getMapper(CheckinAccountMapper.class);
            providers = session.getMapper(CheckinProviderMapper.class);
            attempts = session.getMapper(CheckinAuthAttemptMapper.class);
            audits = session.getMapper(JobAuditEventMapper.class);
            receipts = session.getMapper(JobCommandReceiptMapper.class);
            outbox = session.getMapper(JobOutboxMapper.class);
            tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            proxies = new CheckinProxyService(
                    jdbc,
                    session.getMapper(CheckinProxyGroupMapper.class),
                    session.getMapper(CheckinProxyNodeMapper.class),
                    session.getMapper(CheckinProxyLeaseMapper.class),
                    audits,
                    vault,
                    plugins,
                    tx.getTransactionManager());

            StaticListableBeanFactory beans = new StaticListableBeanFactory();
            beans.addBean("rfc8628", new CheckinRfc8628Adapter(transport));
            beans.addBean("httpBearer", new CheckinHttpBearerSiteSessionAdapter(jdbc, transport, proxies));
            adapters = beans.getBeanProvider(CheckinDeviceProviderAdapter.class);
            siteAdapters = beans.getBeanProvider(CheckinSiteSessionAdapter.class);
            service = new CheckinDeviceFlowService(
                    plugins,
                    checkins,
                    sites,
                    accounts,
                    providers,
                    attempts,
                    jdbc,
                    audits,
                    receipts,
                    outbox,
                    tx,
                    vault,
                    settings,
                    adapters,
                    beans.getBeanProvider(CheckinSiteSessionAdapter.class),
                    proxies);

            CheckinSite site = new CheckinSite();
            site.setSiteCode("demo");
            site.setName("Demo");
            site.setBaseUrl("https://site.example.com/");
            site.setAllowedOriginsJson("[\"https://site.example.com\"]");
            site.setTemplateType("BUTTON_REWARD");
            site.setExecutorType("HTTP");
            site.setBusinessTimezone("UTC");
            site.setDayResetAt("00:00");
            site.setEnabled(true);
            sites.insert(site);
            siteId = site.getId();
            workflowId = ids.incrementAndGet();
            jdbc.update(
                    "INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,input_schema_json,capabilities_json,content_hash,published_at,published_by,version,create_by,update_by,create_time,update_time) VALUES(?,?,1,'PUBLISHED','HTTP',?,'{}','{}','fixture',CURRENT_TIMESTAMP AT TIME ZONE 'UTC',41,1,41,41,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')",
                    workflowId,
                    siteId,
                    "{\"schemaVersion\":1,\"identity\":{\"path\":\"/profile/me\",\"subjectPointer\":\"/subject\"},\"today\":{\"path\":\"/today\",\"subjectPointer\":\"/subject\",\"datePointer\":\"/date\",\"donePointer\":\"/done\"},\"steps\":[{\"id\":\"submit\",\"name\":\"Submit\",\"type\":\"REQUEST\",\"timeoutMs\":1000,\"effect\":\"NON_IDEMPOTENT_WRITE\",\"onFailure\":\"ABORT\",\"method\":\"POST\",\"url\":\"/checkin\",\"role\":\"ACTION\",\"resultPointer\":\"/ok\",\"resultValue\":true}]}");
            jdbc.update("UPDATE checkin_site SET published_workflow_id=? WHERE id=?", workflowId, siteId);
            CheckinProvider provider = new CheckinProvider();
            provider.setProviderCode("demo-oauth");
            provider.setName("Demo OAuth");
            provider.setAdapterType("RFC8628");
            provider.setIssuer("https://provider.example.com");
            provider.setDeviceEndpoint("https://provider.example.com/oauth/device/code");
            provider.setTokenEndpoint("https://provider.example.com/oauth/token");
            provider.setClientId("client-1");
            provider.setScopesJson("""
                    ["read:checkin","offline_access"]
                    """);
            provider.setCapabilitiesJson("{}");
            provider.setEnabled(true);
            providers.insert(provider);
            providerId = provider.getId();
        }

        CheckinDeviceFlowService newService() {
            CheckinDeviceFlowService created = new CheckinDeviceFlowService(
                    plugins,
                    checkins,
                    sites,
                    accounts,
                    providers,
                    attempts,
                    jdbc,
                    audits,
                    receipts,
                    outbox,
                    tx,
                    vault,
                    settings,
                    adapters,
                    siteAdapters,
                    proxies);
            extra.add(created);
            return created;
        }

        long seedDeviceAccount() {
            CheckinAccount account = new CheckinAccount();
            account.setSiteId(siteId);
            account.setLabel("acct-" + UUID.randomUUID().toString().substring(0, 8));
            account.setAuthType("DEVICE_CODE");
            account.setProviderId(providerId);
            account.setSiteAdapterType(CheckinHttpBearerSiteSessionAdapter.TYPE);
            account.setExpectedSubject("subject-1");
            account.setEnabled(true);
            return insertBoundAccount(account);
        }

        long seedRefreshAccount(String sessionHealth, boolean due) {
            CheckinAccount account = new CheckinAccount();
            account.setSiteId(siteId);
            account.setLabel("acct-" + UUID.randomUUID().toString().substring(0, 8));
            account.setAuthType("DEVICE_CODE");
            account.setProviderId(providerId);
            account.setSiteAdapterType(CheckinHttpBearerSiteSessionAdapter.TYPE);
            account.setExpectedSubject("subject-1");
            account.setEnabled(true);
            account.setAccessTokenCipher("v1|ACC-OLD");
            account.setRefreshTokenCipher("v1|RT-OLD");
            account.setCredentialVersion(3L);
            account.setAuthGeneration(1L);
            account.setSessionGeneration(0L);
            account.setTokenExpiresAt(utc().plusHours(2));
            account.setSessionHealth(sessionHealth);
            account.setNextRefreshAt(due ? utc().minusMinutes(1) : null);
            return insertBoundAccount(account);
        }

        /**
         * The deferred account/definition binding triggers require the definition and its account to land in
         * one transaction: the definition picks its id first, the account row carries that id, and the
         * definition row references the generated account id in job_code/params_json.
         */
        private long insertBoundAccount(CheckinAccount account) {
            return tx.execute(status -> {
                long definitionId = ids.incrementAndGet();
                account.setJobDefinitionId(definitionId);
                accounts.insert(account);
                LocalDateTime now = utc();
                jdbc.update(
                        """
                        INSERT INTO job_definition(
                            id, job_code, name, owner_namespace, handler_type, params_json, create_time, update_time)
                        VALUES(?, ?, ?, 'checkin', 'CHECKIN', ?, ?, ?)
                        """,
                        definitionId,
                        "account:" + account.getId(),
                        "checkin-account-" + account.getId(),
                        """
                        {"accountId":"%d"}
                        """.formatted(account.getId()).strip(),
                        now,
                        now);
                return account.getId();
            });
        }

        long stageExchangeCandidate(long accountId, boolean expired) {
            long generation = longValue("SELECT auth_generation FROM checkin_account WHERE id=?", accountId);
            long credentialVersion = longValue("SELECT credential_version FROM checkin_account WHERE id=?", accountId);
            long sessionGeneration = longValue("SELECT session_generation FROM checkin_account WHERE id=?", accountId);
            long refreshEpoch = longValue("SELECT refresh_epoch FROM checkin_account WHERE id=?", accountId);
            int accountVersion = integer("SELECT version FROM checkin_account WHERE id=?", accountId);
            String candidate = "{\"accessTokenCipher\":\"v1|ACC-CAND\",\"generation\":" + generation
                    + ",\"baseCredentialVersion\":" + credentialVersion + ",\"accountVersion\":" + accountVersion
                    + ",\"sessionGeneration\":" + sessionGeneration + ",\"refreshEpoch\":" + refreshEpoch
                    + ",\"siteVersion\":1,\"workflowId\":" + workflowId
                    + ",\"providerVersion\":1,\"tokenExpiresAt\":\"2099-01-01T00:00:00\",\"expiresInSeconds\":3600,\"refresh\":false}";
            CheckinAuthAttempt attempt = new CheckinAuthAttempt();
            attempt.setAccountId(accountId);
            attempt.setGeneration(generation);
            attempt.setKind("DEVICE_CODE");
            attempt.setState("EXCHANGING");
            attempt.setBaseCredentialVersion(credentialVersion);
            attempt.setRequestedBy(ACTOR);
            attempt.setLeaseEpoch(0L);
            attempt.setLeaseUntil(utc().minusMinutes(1));
            attempt.setExpiresAt(expired ? utc().minusMinutes(1) : utc().plusMinutes(5));
            attempt.setCandidateCredentialsCipher("v1|" + candidate);
            assertEquals(1, attempts.insert(attempt));
            assertNotNull(attempt.getId());
            return attempt.getId();
        }

        void pushPollDue(long attemptId) {
            jdbc.update("UPDATE checkin_auth_attempt SET next_poll_at=? WHERE id=?", utc().minusSeconds(1), attemptId);
        }

        LocalDateTime utc() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        int count(String sql, Object... args) {
            return jdbc.queryForObject(sql, Integer.class, args);
        }

        int integer(String sql, Object... args) {
            return jdbc.queryForObject(sql, Integer.class, args);
        }

        long longValue(String sql, Object... args) {
            return jdbc.queryForObject(sql, Long.class, args);
        }

        String text(String sql, Object... args) {
            return jdbc.queryForObject(sql, String.class, args);
        }

        boolean bool(String sql, Object... args) {
            return jdbc.queryForObject(sql, Boolean.class, args);
        }

        void awaitUntil(BooleanSupplier condition, String what) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 15_000;
            while (!condition.getAsBoolean()) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("timeout: " + what);
                }
                Thread.sleep(50);
            }
        }

        @Override
        public void close() {
            for (CheckinDeviceFlowService worker : extra) {
                worker.stopWorker();
            }
            service.stopWorker();
            transport.close();
            try {
                admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
            } catch (RuntimeException ex) {
                // Schema teardown is best effort; a blocked worker releases it eventually.
            }
        }
    }
}
