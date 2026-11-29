package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobExecution;
import com.astral.job.artifact.JobArtifactService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class CheckinRetentionParticipantPostgresTest {
    @Test
    void confirmedOperationIsRetainedWhileItsIndependentDailyResultStillReferencesIt() {
        try (Fixture f = new Fixture()) {
            f.operation(40, "CONFIRMED_SUCCESS", true);
            f.daily(50, "operation-40", false, "{}");
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("OPERATIONS", null, 10, false, () -> {})
                            .protectedCount());
            assertEquals(1, f.count("checkin_operation"));
            assertEquals(
                    0,
                    f.retention
                            .cleanupLedger("DAILY_RESULTS", null, 10, false, () -> {})
                            .scanned());
        }
    }

    @Test
    void expiredDailyResultThenConfirmedOperationAreActuallyDeleted() {
        try (Fixture f = new Fixture()) {
            f.operation(40, "CONFIRMED_SUCCESS", true);
            f.daily(50, "operation-40", true, "{}");
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("DAILY_RESULTS", null, 10, true, () -> {})
                            .deleted());
            assertEquals(1, f.count("checkin_daily_result"));
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("DAILY_RESULTS", null, 10, false, () -> {})
                            .deleted());
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("OPERATIONS", null, 10, false, () -> {})
                            .deleted());
            assertEquals(0, f.count("checkin_operation"));
        }
    }

    @Test
    void unconfirmedOperationProtectsExecutionAndEvenExpiredDailyEvidence() {
        try (Fixture f = new Fixture()) {
            f.operation(40, "UNKNOWN", true);
            f.daily(50, "operation-40", true, "{}");
            assertTrue(f.tx.<Boolean>execute(tx -> f.retention.protectsExecution(f.execution())));
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("DAILY_RESULTS", null, 10, false, () -> {})
                            .protectedCount());
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("OPERATIONS", null, 10, false, () -> {})
                            .protectedCount());
        }
    }

    @Test
    void detachPreservesExecutionRefsAndFirstIndependentExpiry() {
        try (Fixture f = new Fixture()) {
            f.operation(40, "CONFIRMED_SUCCESS", true);
            f.daily(50, "operation-40", false, "{}");
            LocalDateTime expiry =
                    f.jdbc.queryForObject("SELECT expires_at FROM checkin_operation", LocalDateTime.class);
            f.tx.executeWithoutResult(tx -> {
                f.retention.lockDefinitionParents(300);
                f.jdbc.queryForList("SELECT id FROM job_execution WHERE id=20 FOR UPDATE");
                f.retention.detachExecution(f.execution());
            });
            assertNull(f.jdbc.queryForObject("SELECT execution_id FROM checkin_operation", Long.class));
            assertNull(f.jdbc.queryForObject("SELECT execution_id FROM checkin_daily_result", Long.class));
            assertEquals("20", f.jdbc.queryForObject("SELECT execution_ref FROM checkin_operation", String.class));
            assertEquals("20", f.jdbc.queryForObject("SELECT execution_ref FROM checkin_daily_result", String.class));
            assertEquals(
                    expiry, f.jdbc.queryForObject("SELECT expires_at FROM checkin_operation", LocalDateTime.class));
        }
    }

    @Test
    void activeAndUnknownAuthAreProtectedButExpiredTerminalSecretsAreDeleted() {
        try (Fixture f = new Fixture()) {
            f.auth(60, "EXCHANGING", true);
            f.auth(61, "EXPIRED", true);
            var result = f.retention.cleanupLedger("AUTH_TEMP", null, 10, false, () -> {});
            assertEquals(1, result.deleted());
            assertEquals(1, result.protectedCount());
            assertEquals("EXCHANGING", f.jdbc.queryForObject("SELECT state FROM checkin_auth_attempt", String.class));
        }
    }

    @Test
    void permanentCommandReceiptPinsItsExpiredTerminalAuthAttempt() {
        try (Fixture f = new Fixture()) {
            f.auth(60, "EXPIRED", true);
            f.jdbc.update(
                    "INSERT INTO job_command_receipt(id,namespace,command_kind,target_ref,request_id,request_hash,actor_id,state,result_json,expires_at,create_time,update_time) VALUES(70,'checkin','AUTH_START','200','request',?,42,'DONE','{\"attemptId\":\"60\"}',NULL,?,?)",
                    "a".repeat(64),
                    f.now(),
                    f.now());
            assertEquals(
                    1,
                    f.retention
                            .cleanupLedger("AUTH_TEMP", null, 10, false, () -> {})
                            .protectedCount());
            assertNotNull(f.jdbc.queryForObject("SELECT device_code_cipher FROM checkin_auth_attempt", String.class));
        }
    }

    @Test
    void liveArtifactEvidenceReferenceIsRecognizedWithoutGuessingObjectKeys() {
        try (Fixture f = new Fixture()) {
            f.daily(50, null, false, "{\"artifactId\":\"500\"}");
            assertTrue(f.tx.<Boolean>execute(tx ->
                    f.retention.hasLiveReferences(new JobArtifactService.Reference(500, 20, 30, "private-evidence"))));
            assertFalse(f.tx.<Boolean>execute(tx ->
                    f.retention.hasLiveReferences(new JobArtifactService.Reference(501, 20, 30, "other-evidence"))));
        }
    }

    @Test
    void failedIndependentLedgerCandidateDoesNotSkipItsCursor() {
        try (Fixture f = new Fixture()) {
            f.operation(40, "CONFIRMED_SUCCESS", true);
            f.operation(41, "CONFIRMED_FAILURE", true);
            f.jdbc.execute(
                    "CREATE FUNCTION reject_operation_retention() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''fixture retention rollback''; END'; CREATE TRIGGER reject_operation_retention BEFORE DELETE ON checkin_operation FOR EACH ROW EXECUTE FUNCTION reject_operation_retention()");
            var result = f.retention.cleanupLedger("OPERATIONS", null, 10, false, () -> {});
            assertEquals(1, result.failed());
            assertNull(result.nextCursor());
            assertEquals(2, f.count("checkin_operation"));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema =
                "checkin_retention_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final TransactionTemplate tx;
        final CheckinRetentionParticipant retention;

        Fixture() {
            String port = Objects.requireNonNull(System.getProperty("audit.postgres.port"), "Use isolated PG fixture");
            String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                var manager = new DataSourceTransactionManager(source);
                tx = new TransactionTemplate(manager);
                retention = new CheckinRetentionParticipant(jdbc, manager);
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
                tx.executeWithoutResult(status -> {
                    jdbc.update(
                            "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,create_time,update_time) VALUES(100,'fixture','Fixture','https://fixture.invalid','[]','GENERIC','HTTP','UTC','00:00',?,?)",
                            now(),
                            now());
                    jdbc.update(
                            "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,create_time,update_time) VALUES(200,100,'Fixture','subject',300,'COOKIE_IMPORT','HTTP_COOKIE',?,?)",
                            now(),
                            now());
                    jdbc.update(
                            "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,create_time,update_time) VALUES(300,'account:200','Fixture','checkin','CHECKIN','ACTIVE','{\"accountId\":\"200\"}',?,?)",
                            now(),
                            now());
                });
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,definition_version,execution_key,dedup_kind,source,state,scheduled_for,available_at,deadline_at,log_state,finished_at,create_time,update_time) VALUES(20,300,1,'fixture','MANUAL','MANUAL','FAILED',?,?,?,'CLOSED',?,?,?)",
                        old(),
                        old(),
                        now().plusDays(1),
                        old(),
                        old(),
                        old());
            } catch (Exception failure) {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                throw new IllegalStateException(failure);
            }
        }

        void operation(long id, String state, boolean finite) {
            jdbc.update(
                    "INSERT INTO checkin_operation(id,operation_id,execution_id,execution_ref,attempt_no,site_id,account_id,credential_version,business_date,step_id,effect_type,state,request_hash,confirmed_at,expires_at,create_time) VALUES(?,?,20,'20',1,100,200,1,CURRENT_DATE,'checkin','CHECKIN',?,?,?, ?,?)",
                    id,
                    "operation-" + id,
                    state,
                    "a".repeat(64),
                    old(),
                    finite ? old() : null,
                    old());
        }

        void daily(long id, String operation, boolean finite, String evidence) {
            jdbc.update(
                    "INSERT INTO checkin_daily_result(id,site_id,account_id,business_date,status,execution_id,execution_ref,operation_id,remote_subject,verified_at,expires_at,retention_source,retention_version,evidence_json,create_time) VALUES(?,100,200,CURRENT_DATE,'VERIFIED_SUCCESS',20,'20',?,'subject',?,?,'EXECUTION',1,?,?)",
                    id,
                    operation,
                    old(),
                    finite ? old() : null,
                    evidence,
                    old());
        }

        void auth(long id, String state, boolean finite) {
            jdbc.update(
                    "INSERT INTO checkin_auth_attempt(id,account_id,generation,kind,state,device_code_cipher,user_code_cipher,candidate_credentials_cipher,base_credential_version,requested_by,expires_at,create_time) VALUES(?,200,?,'DEVICE_FLOW',?,'secret-device','secret-user','secret-candidate',1,42,?,?)",
                    id,
                    id,
                    state,
                    finite ? old() : null,
                    old());
        }

        JobExecution execution() {
            return jdbc.queryForObject(
                    "SELECT * FROM job_execution WHERE id=20", BeanPropertyRowMapper.newInstance(JobExecution.class));
        }

        int count(String table) {
            return jdbc.queryForObject(
                    String.format("SELECT COUNT(*) FROM %s", SqlIdentifiers.requireSafe(table)), Integer.class);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        LocalDateTime old() {
            return now().minusDays(500);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
