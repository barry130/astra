package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Full 001/002/009 schema: real source row locks, deferred reciprocal checks and event-chain locks. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
class CheckinCoverageConcurrencyPostgresTest {
    @Test
    void sourceWritesAndFinalAppendMustNotCreateASegmentToParentLockCycle() throws Exception {
        try (Fixture f = new Fixture();
                Connection first = f.source.getConnection();
                Connection second = f.source.getConnection();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            int firstPid = pid(first), secondPid = pid(second);
            execute(first, "SET LOCAL statement_timeout='5s'");
            execute(first, "UPDATE checkin_site SET enabled=FALSE,version=version+1 WHERE id=1");
            CountDownLatch secondEntered = new CountDownLatch(1),
                    secondSourceDone = new CountDownLatch(1),
                    allowSecondCommit = new CountDownLatch(1),
                    firstNextSource = new CountDownLatch(1);
            var secondTransaction = workers.submit(() -> {
                try {
                    execute(second, "SET LOCAL statement_timeout='5s'");
                    secondEntered.countDown();
                    execute(second, "UPDATE checkin_account SET enabled=FALSE,version=version+1 WHERE id=2");
                    secondSourceDone.countDown();
                    await(allowSecondCommit);
                    second.commit();
                    return true;
                } catch (Exception failure) {
                    second.rollback();
                    throw failure;
                }
            });
            try {
                assertTrue(secondEntered.await(2, TimeUnit.SECONDS));
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(() -> secondSourceDone.getCount() == 0
                                || Boolean.TRUE.equals(f.jdbc.queryForObject(
                                        "SELECT ?=ANY(pg_blocking_pids(?))", Boolean.class, firstPid, secondPid)));
                var firstTransaction = workers.submit(() -> {
                    firstNextSource.countDown();
                    try {
                        execute(first, "UPDATE checkin_account SET enabled=TRUE,version=version+1 WHERE id=2");
                        first.commit();
                        return true;
                    } catch (Exception failure) {
                        first.rollback();
                        throw failure;
                    }
                });
                assertTrue(firstNextSource.await(2, TimeUnit.SECONDS));
                allowSecondCommit.countDown();
                // No retry wrapper: a deadlock victim or lock-timeout failure must fail the regression.
                assertTrue(firstTransaction.get(7, TimeUnit.SECONDS));
                assertTrue(secondTransaction.get(7, TimeUnit.SECONDS));
                assertEquals(
                        3,
                        f.jdbc.queryForObject(
                                "SELECT COUNT(*) FROM checkin_coverage_event WHERE op='U'", Integer.class));
            } finally {
                allowSecondCommit.countDown();
                first.rollback();
                second.rollback();
            }
        }
    }

    @Test
    void validatingReciprocalBindingDoesNotPrematurelyAcquireTheCaptureTailLock() throws Exception {
        try (Fixture f = new Fixture();
                Connection connection = f.source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                long before = f.maxEvent();
                execute(connection, "UPDATE checkin_account SET enabled=FALSE,version=version+1 WHERE id=2");
                execute(
                        connection,
                        "SET CONSTRAINTS ct_checkin_account_job_binding,ct_job_definition_checkin_binding IMMEDIATE");
                assertEquals(
                        before,
                        maxEvent(connection),
                        "Capture must remain deferred after the reciprocal-only validation phase");
                execute(connection, "UPDATE checkin_site SET enabled=FALSE,version=version+1 WHERE id=1");
                connection.commit();
                assertEquals(
                        2,
                        f.jdbc.queryForObject(
                                "SELECT COUNT(*) FROM checkin_coverage_event WHERE op='U'", Integer.class));
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void forcingAllDeferredCapturesSealsFurtherSourceWritesBeforeTheyCanWaitOnAParentRow() throws Exception {
        try (Fixture f = new Fixture();
                Connection source = f.source.getConnection();
                Connection locker = f.source.getConnection()) {
            source.setAutoCommit(false);
            locker.setAutoCommit(false);
            try {
                execute(locker, "SELECT id FROM checkin_site WHERE id=1 FOR UPDATE");
                execute(source, "UPDATE checkin_account SET enabled=FALSE,version=version+1 WHERE id=2");
                execute(source, "SET CONSTRAINTS ALL IMMEDIATE");
                execute(source, "SET LOCAL statement_timeout='2s'");
                SQLException denied = assertThrows(
                        SQLException.class,
                        () -> execute(source, "UPDATE checkin_site SET enabled=FALSE,version=version+1 WHERE id=1"));
                assertEquals(
                        "55000",
                        denied.getSQLState(),
                        "A source statement after the chain tail was locked must fail at its BEFORE STATEMENT gate, never wait for the locked parent");
            } finally {
                source.rollback();
                locker.rollback();
            }
            assertEquals(
                    0,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM checkin_coverage_event WHERE op='U'", Integer.class));
            assertTrue(f.jdbc.queryForObject("SELECT enabled FROM checkin_account WHERE id=2", Boolean.class));
        }
    }

    @Test
    void invalidReciprocalBindingCannotLeaveAnEventOrAnAdvancedCommittedHighWater() throws Exception {
        try (Fixture f = new Fixture();
                Connection connection = f.source.getConnection()) {
            long before = f.maxEvent();
            long segment = f.jdbc.queryForObject(
                    "SELECT max_value FROM sequence_segment WHERE biz_key='checkin_coverage_event_id'", Long.class);
            connection.setAutoCommit(false);
            try {
                execute(connection, "UPDATE checkin_account SET enabled=FALSE,version=version+1 WHERE id=2");
                execute(connection, "UPDATE job_definition SET params_json='{\"accountId\":\"999\"}' WHERE id=3");
                SQLException denied =
                        assertThrows(SQLException.class, () -> execute(connection, "SET CONSTRAINTS ALL IMMEDIATE"));
                assertEquals("23514", denied.getSQLState());
            } finally {
                connection.rollback();
            }
            assertEquals(before, f.maxEvent());
            assertEquals(
                    segment,
                    f.jdbc.queryForObject(
                            "SELECT max_value FROM sequence_segment WHERE biz_key='checkin_coverage_event_id'",
                            Long.class));
            assertTrue(f.jdbc.queryForObject("SELECT enabled FROM checkin_account WHERE id=2", Boolean.class));
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Coverage concurrency barrier expired");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int pid(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                var row = statement.executeQuery("SELECT pg_backend_pid()")) {
            row.next();
            return row.getInt(1);
        }
    }

    private static long maxEvent(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                var row = statement.executeQuery("SELECT COALESCE(MAX(id),0) FROM checkin_coverage_event")) {
            row.next();
            return row.getLong(1);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "coverage_locks_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final DriverManagerDataSource source;

        Fixture() throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            Path migrations = Path.of(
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
                for (String migration : List.of(
                        "V20261119001__job_checkin_tables.sql",
                        "V20261119002__job_checkin_constraints.sql",
                        "V20261120009__checkin_coverage_ledger.sql"))
                    statement.execute(Files.readString(migrations.resolve(migration)));
            }
            assertCaptureCatalog();
            var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
            transaction.executeWithoutResult(status -> {
                LocalDateTime now =
                        jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time) VALUES(1,'coverage-lock','Coverage','https://coverage.example','[\"https://coverage.example\"]','BUTTON_REWARD','HTTP','UTC','00:00',TRUE,1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,version,create_time,update_time) VALUES(3,'account:2','Coverage','checkin','CHECKIN','ACTIVE','{\"accountId\":\"2\"}',1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,enabled,version,create_time,update_time) VALUES(2,1,'coverage','subject',3,'COOKIE_IMPORT','HTTP_COOKIE',TRUE,1,?,?)",
                        now,
                        now);
            });
            assertTrue(jdbc.queryForObject("SELECT checkin_coverage_bootstrap()", Boolean.class));
        }

        void assertCaptureCatalog() {
            var expected = java.util.Map.of(
                    "checkin_site",
                    "site",
                    "checkin_account",
                    "account",
                    "job_definition",
                    "definition",
                    "job_trigger",
                    "trigger",
                    "job_calendar",
                    "calendar",
                    "job_calendar_date",
                    "calendar_date");
            int captures = 0, guards = 0;
            for (var table : expected.entrySet()) {
                var rows = jdbc.queryForList(
                        "SELECT t.tgname,t.tgtype,t.tgdeferrable,t.tginitdeferred,t.tgenabled,t.tgconstraint,p.proname,pg_get_functiondef(p.oid) AS function_def FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace JOIN pg_proc p ON p.oid=t.tgfoid WHERE n.nspname=current_schema() AND c.relname=? AND NOT t.tgisinternal AND t.tgname LIKE 'trg_cov_%'",
                        table.getKey());
                assertEquals(
                        4,
                        rows.size(),
                        table.getKey() + " must register exactly three captures and one admission guard");
                java.util.Set<Integer> operationTypes = new java.util.HashSet<>();
                for (var row : rows) {
                    int type = ((Number) row.get("tgtype")).intValue();
                    assertTrue(
                            java.util.Set.of("O", "A")
                                    .contains(row.get("tgenabled").toString()),
                            "Trigger must execute for ordinary source writes");
                    String function = row.get("proname").toString(),
                            body = row.get("function_def").toString();
                    if (function.equals("checkin_coverage_source_guard")) {
                        guards++;
                        assertEquals(
                                30, type, "Guard must be BEFORE STATEMENT and cover INSERT(4), DELETE(8), UPDATE(16)");
                        assertFalse(Boolean.TRUE.equals(row.get("tgdeferrable")));
                        assertFalse(Boolean.TRUE.equals(row.get("tginitdeferred")));
                        assertTrue(body.contains("checkin.coverage_chain_sealed"));
                        assertTrue(body.contains("55000"));
                    } else {
                        captures++;
                        assertEquals("checkin_coverage_capture_" + table.getValue(), function);
                        assertTrue(
                                Boolean.TRUE.equals(row.get("tgdeferrable")),
                                "Capture must be a deferrable constraint trigger");
                        assertTrue(
                                Boolean.TRUE.equals(row.get("tginitdeferred")),
                                "Capture must initially run only at commit");
                        assertTrue(
                                ((Number) row.get("tgconstraint")).longValue() > 0,
                                "Actual pg_constraint identity is required");
                        assertTrue(operationTypes.add(type), "Each source operation needs exactly one row capture");
                        assertTrue(body.contains("checkin_coverage_capture_append"));
                    }
                }
                assertEquals(
                        java.util.Set.of(5, 9, 17), operationTypes, "Captures must be AFTER ROW INSERT/DELETE/UPDATE");
            }
            assertEquals(18, captures);
            assertEquals(6, guards);
        }

        long maxEvent() {
            return jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM checkin_coverage_event", Long.class);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
