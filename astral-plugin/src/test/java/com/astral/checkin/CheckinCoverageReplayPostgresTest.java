package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.checkin.CheckinCoverageReplay.Baseline;
import com.astral.checkin.CheckinCoverageReplay.Change;
import com.astral.checkin.CheckinCoverageReplay.Result;
import com.astral.checkin.CheckinCoverageReplay.TableBaseline;
import com.astral.common.util.SqlIdentifiers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Real source mutations and 009 database-captured before/after. Only the effective-time clock is deterministic. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
class CheckinCoverageReplayPostgresTest {
    private static final LocalDate DAY = LocalDate.of(2026, 11, 23);

    @Test
    void fullDatabaseBaselineAndNoChangeDayProducePositiveDensePlan() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertEquals(1, result.cohort().size());
            assertTrue(result.cohort().getFirst().planned());
            assertEquals(Duration.ofHours(24), Duration.between(result.start(), result.end()));
            assertEquals(
                    6,
                    f.jdbc.queryForObject("SELECT COUNT(*) FROM checkin_coverage_event WHERE op='B'", Integer.class));
            assertEquals(result.planHash(), f.replay().planHash());
        }
    }

    @Test
    void noonEnableCannotCreateAnAlreadyPassedMorningOpportunity() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", false)) {
            f.changeAt(
                    "12:00:00",
                    () -> f.jdbc.update("UPDATE checkin_account SET enabled=TRUE,version=version+? WHERE id=?", 1, 2L));
            assertTrue(f.jdbc.queryForObject("SELECT enabled FROM checkin_account WHERE id=?", Boolean.class, 2L));
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertFalse(result.cohort().getFirst().planned());
        }
    }

    @Test
    void noonPauseCannotEraseTheEarlierMorningOpportunity() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            f.changeAt(
                    "12:00:00",
                    () -> f.jdbc.update(
                            "UPDATE checkin_account SET enabled=FALSE,version=version+? WHERE id=?", 1, 2L));
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertTrue(result.cohort().getFirst().planned());
            assertFalse(f.jdbc.queryForObject("SELECT enabled FROM checkin_account WHERE id=?", Boolean.class, 2L));
        }
    }

    @Test
    void atomicTransactionDoesNotExposeEnabledAccountWithAnIntermediateActiveTrigger() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", false)) {
            f.changeAt("08:00:00", () -> {
                f.jdbc.update("UPDATE checkin_account SET enabled=TRUE,version=version+? WHERE id=?", 1, 2L);
                f.jdbc.update(
                        "UPDATE job_trigger SET status='PAUSED',schedule_version=schedule_version+? WHERE id=?", 1, 4L);
            });
            assertEquals(2, f.changes().size());
            assertEquals(f.changes().get(0).txId(), f.changes().get(1).txId());
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertFalse(result.cohort().getFirst().planned());
        }
    }

    @Test
    void laterAllowedTriggerStillPlansWhenTheFirstTriggerIsCalendarExcluded() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            f.changeAt("08:00:00", () -> {
                f.jdbc.update("UPDATE job_trigger SET calendar_id=5,calendar_version=1 WHERE id=4");
                f.jdbc.update(
                        "INSERT INTO job_trigger(id,definition_id,name,type,status,expression,timezone,misfire_policy,version,create_time,update_time) VALUES(8,3,'second','CRON','ACTIVE','0 0 10 * * *','UTC','SKIP',1,?,?)",
                        f.created,
                        f.created);
            });
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertTrue(result.cohort().getFirst().planned());
            assertEquals("OPEN", result.cohort().getFirst().calendarState());
        }
    }

    @Test
    void calendarAllowExceptionAndOwnTimezoneOverrideExcludedWeekday() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            f.changeAt("08:00:00", () -> {
                f.jdbc.update("UPDATE job_trigger SET calendar_id=5,calendar_version=1 WHERE id=4");
                f.jdbc.update(
                        "INSERT INTO job_calendar_date(id,calendar_id,local_date,action,version,create_time,update_time) VALUES(6,5,?,'ALLOW',1,?,?)",
                        DAY,
                        f.created,
                        f.created);
            });
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertTrue(result.cohort().getFirst().planned());
        }
    }

    @Test
    void deletedAccountRemainsInHistoricalDenseCohort() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            f.changeAt("12:00:00", () -> {
                f.jdbc.update("DELETE FROM job_trigger WHERE definition_id=3");
                f.jdbc.update("DELETE FROM checkin_account WHERE id=2");
                f.jdbc.update("DELETE FROM job_definition WHERE id=3");
            });
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM checkin_account WHERE id=2", Integer.class));
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertEquals(1, result.cohort().size());
            assertTrue(result.cohort().getFirst().planned());
        }
    }

    @Test
    void missingPredecessorOrChangedBeforeImageCannotProducePositiveProof() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", false)) {
            f.changeAt(
                    "08:00:00",
                    () -> f.jdbc.update("UPDATE checkin_account SET enabled=TRUE,version=version+? WHERE id=?", 1, 2L));
            Change source = f.changes().getFirst();
            var missing = new Change(
                    source.eventId(),
                    source.predecessorEventId() - 1,
                    source.effectiveAt(),
                    source.txId(),
                    source.table(),
                    source.operation(),
                    source.rowId(),
                    source.before(),
                    source.after());
            Result missingResult = f.replay(List.of(missing));
            assertFalse(missingResult.reconstructable());
            assertEquals("EVENT_PREDECESSOR_MISMATCH", missingResult.reason());
            JsonNode forged = source.before().deepCopy();
            ((tools.jackson.databind.node.ObjectNode) forged).put("enabled", true);
            var tampered = new Change(
                    source.eventId(),
                    source.predecessorEventId(),
                    source.effectiveAt(),
                    source.txId(),
                    source.table(),
                    source.operation(),
                    source.rowId(),
                    forged,
                    source.after());
            Result forgedResult = f.replay(List.of(tampered));
            assertFalse(forgedResult.reconstructable());
            assertEquals("EVENT_BEFORE_IMAGE_MISMATCH", forgedResult.reason());
        }
    }

    @Test
    void eventIdGapsAreLegitimateWhenTheirExplicitPredecessorMatches() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", false)) {
            f.jdbc.update(
                    "UPDATE sequence_segment SET max_value=max_value+1000 WHERE biz_key='checkin_coverage_event_id'");
            f.changeAt(
                    "08:00:00",
                    () -> f.jdbc.update("UPDATE checkin_account SET enabled=TRUE,version=version+? WHERE id=?", 1, 2L));
            assertTrue(f.changes().getFirst().eventId() - f.changes().getFirst().predecessorEventId() > 1);
            Result result = f.replay();
            assertTrue(result.reconstructable(), result.reason());
            assertTrue(result.cohort().getFirst().planned());
        }
    }

    @Test
    void dstBusinessDaysUseTheNextLocalResetInsteadOfUtcPlusOneDay() throws Exception {
        for (var example : Map.of(LocalDate.of(2026, 3, 8), 23, LocalDate.of(2026, 11, 1), 25)
                .entrySet()) {
            try (Fixture f = new Fixture(example.getKey(), "America/New_York", true)) {
                Result result = f.replay();
                assertTrue(result.reconstructable(), result.reason());
                assertEquals(Duration.ofHours(example.getValue()), Duration.between(result.start(), result.end()));
            }
        }
    }

    @Test
    void partialObservationAndRandomWindowChangeRemainUnprovable() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            Result partial = CheckinCoverageReplay.replay(
                    1, DAY, f.baseline, f.changes(), DAY.atTime(12, 0).toInstant(ZoneOffset.UTC));
            assertFalse(partial.reconstructable());
            assertEquals("BUSINESS_DAY_NOT_FULLY_OBSERVED", partial.reason());
            f.changeAt(
                    "08:00:00",
                    () -> f.jdbc.update(
                            "UPDATE job_trigger SET type='DAILY_WINDOW',expression=NULL,window_start='08:00',window_end='10:00',schedule_version=schedule_version+1 WHERE id=4"));
            f.changeAt(
                    "09:00:00",
                    () -> f.jdbc.update(
                            "UPDATE checkin_account SET enabled=FALSE,version=version+? WHERE id=?", 1, 2L));
            Result random = f.replay();
            assertFalse(random.reconstructable());
            assertFalse(random.cohort().getFirst().planned());
        }
    }

    @Test
    void sameDayObservationCannotProveWhichSideOfACronFireAChangeCommitted() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            f.changeAt(
                    "08:59:00",
                    () -> f.jdbc.update(
                            "UPDATE checkin_account SET enabled=FALSE,version=version+? WHERE id=?", 1, 2L));
            List<Change> changes = f.changes();
            Map<Long, Instant> upper = new HashMap<>();
            for (Change event : changes)
                upper.put(event.eventId(), DAY.atTime(9, 5).toInstant(ZoneOffset.UTC));
            Result result = CheckinCoverageReplay.replayObserved(
                    1, DAY, f.baseline, changes, DAY.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), upper);
            assertFalse(result.reconstructable());
            assertEquals("CONFIGURATION_CHANGE_COMMIT_UNCERTAIN", result.reason());
        }
    }

    @Test
    void aChangeObservedBeforeDayStartAllowsTheFollowingStableDayToBeProved() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", false)) {
            f.changeAt(
                    "08:00:00",
                    () -> f.jdbc.update("UPDATE checkin_account SET enabled=TRUE,version=version+? WHERE id=?", 1, 2L));
            Change original = f.changes().getFirst();
            Change yesterday = new Change(
                    original.eventId(),
                    original.predecessorEventId(),
                    DAY.minusDays(1).atTime(8, 0).toInstant(ZoneOffset.UTC),
                    original.txId(),
                    original.table(),
                    original.operation(),
                    original.rowId(),
                    original.before(),
                    original.after());
            Map<Long, Instant> upper =
                    Map.of(yesterday.eventId(), DAY.minusDays(1).atTime(8, 5).toInstant(ZoneOffset.UTC));
            Result result = CheckinCoverageReplay.replayObserved(
                    1,
                    DAY,
                    f.baseline,
                    List.of(yesterday),
                    DAY.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC),
                    upper);
            assertTrue(result.reconstructable(), result.reason());
            assertTrue(result.cohort().getFirst().planned());
        }
    }

    @Test
    void captureBeforeMidnightAndObservationAfterMidnightLeaveBothDaysUncertain() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true)) {
            f.changeAt(
                    "23:59:00",
                    () -> f.jdbc.update(
                            "UPDATE checkin_account SET enabled=FALSE,version=version+? WHERE id=?", 1, 2L));
            List<Change> events = f.changes();
            Map<Long, Instant> upper = new HashMap<>();
            for (Change event : events)
                upper.put(event.eventId(), DAY.plusDays(1).atTime(0, 5).toInstant(ZoneOffset.UTC));
            Instant through = DAY.plusDays(3).atStartOfDay().toInstant(ZoneOffset.UTC);
            assertFalse(CheckinCoverageReplay.replayObserved(1, DAY, f.baseline, events, through, upper)
                    .reconstructable());
            assertFalse(CheckinCoverageReplay.replayObserved(1, DAY.plusDays(1), f.baseline, events, through, upper)
                    .reconstructable());
        }
    }

    @Test
    void aRealSecondConnectionFenceNeverIncludesAnUncommittedCapturedEvent() throws Exception {
        try (Fixture f = new Fixture(DAY, "UTC", true);
                Connection writer = f.jdbc.getDataSource().getConnection()) {
            writer.setAutoCommit(false);
            try {
                try (PreparedStatement statement = writer.prepareStatement(
                        "UPDATE checkin_account SET enabled=FALSE,version=version+? WHERE id=?")) {
                    statement.setInt(1, 1);
                    statement.setLong(2, 2L);
                    statement.executeUpdate();
                }
                Long visibleBefore =
                        f.jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM checkin_coverage_event", Long.class);
                assertEquals(f.baselineEnd, visibleBefore);
                Long beforeFence = f.jdbc.queryForObject(
                        "INSERT INTO checkin_coverage_fence(id,seen_through,observed_at) SELECT checkin_coverage_next_id('checkin_coverage_fence'),COALESCE(MAX(id),0),clock_timestamp() AT TIME ZONE 'UTC' FROM checkin_coverage_event RETURNING seen_through",
                        Long.class);
                assertEquals(f.baselineEnd, beforeFence);
                writer.commit();
                Long committed = f.jdbc.queryForObject("SELECT MAX(id) FROM checkin_coverage_event", Long.class);
                assertTrue(committed > beforeFence);
                assertEquals(
                        0,
                        f.jdbc.queryForObject(
                                "SELECT COUNT(*) FROM checkin_coverage_fence WHERE seen_through>=?",
                                Integer.class,
                                committed));
                f.jdbc.update(
                        "INSERT INTO checkin_coverage_fence(id,seen_through,observed_at) SELECT checkin_coverage_next_id('checkin_coverage_fence'),MAX(id),clock_timestamp() AT TIME ZONE 'UTC' FROM checkin_coverage_event");
                LocalDateTime upper = f.jdbc.queryForObject(
                        "SELECT MIN(observed_at) FROM checkin_coverage_fence WHERE seen_through>=?",
                        LocalDateTime.class,
                        committed);
                LocalDateTime capture = f.jdbc.queryForObject(
                        "SELECT occurred_at FROM checkin_coverage_event WHERE id=?", LocalDateTime.class, committed);
                assertFalse(upper.isBefore(capture));
            } finally {
                writer.rollback();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "coverage_replay_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final TransactionTemplate tx;
        final LocalDate day;
        final LocalDateTime created;
        final Baseline baseline;
        final long baselineEnd;
        final Map<Long, Instant> effective = new HashMap<>();
        final JsonMapper json = JsonMapper.builder().build();

        Fixture(LocalDate day, String zone, boolean enabled) throws Exception {
            this.day = day;
            created = day.minusDays(2).atStartOfDay();
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            tx = new TransactionTemplate(new DataSourceTransactionManager(source));
            Path migration = Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration");
            try (Connection connection = source.getConnection();
                    Statement sql = connection.createStatement()) {
                sql.execute(Files.readString(migration.resolve("V20261119001__job_checkin_tables.sql")));
                sql.execute(Files.readString(migration.resolve("V20261119002__job_checkin_constraints.sql")));
                sql.execute(Files.readString(migration.resolve("V20261120009__checkin_coverage_ledger.sql")));
            }
            tx.executeWithoutResult(status -> {
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time) VALUES(1,'replay','Replay','https://replay.example','[\"https://replay.example\"]','BUTTON_REWARD','HTTP',?,'00:00',TRUE,1,?,?)",
                        zone,
                        created,
                        created);
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,version,create_time,update_time) VALUES(3,'account:2','Replay','checkin','CHECKIN','ACTIVE','{\"accountId\":\"2\"}',1,?,?)",
                        created,
                        created);
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,enabled,version,create_time,update_time) VALUES(2,1,'Replay','subject',3,'COOKIE_IMPORT','HTTP_COOKIE',?,1,?,?)",
                        enabled,
                        created,
                        created);
                jdbc.update(
                        "INSERT INTO job_trigger(id,definition_id,name,type,status,expression,timezone,misfire_policy,version,create_time,update_time) VALUES(4,3,'morning','CRON','ACTIVE','0 0 9 * * *','UTC','SKIP',1,?,?)",
                        created,
                        created);
                jdbc.update(
                        "INSERT INTO job_calendar(id,name,timezone,excluded_weekdays,enabled,version,create_time,update_time) VALUES(5,'exclude Monday','UTC','[1]',TRUE,1,?,?)",
                        created,
                        created);
            });
            assertTrue(jdbc.queryForObject("SELECT checkin_coverage_bootstrap()", Boolean.class));
            Map<String, TableBaseline> tables = new LinkedHashMap<>();
            long last = 0;
            for (var row : jdbc.queryForList(
                    "SELECT id,table_name,after_json FROM checkin_coverage_event WHERE op='B' ORDER BY id")) {
                List<JsonNode> records = new ArrayList<>();
                for (JsonNode record : json.readTree(row.get("after_json").toString())) records.add(record);
                long id = ((Number) row.get("id")).longValue();
                last = Math.max(last, id);
                // Test-only deterministic clock, after reading actual DB-captured row images/chain ids.
                tables.put(
                        row.get("table_name").toString(),
                        new TableBaseline(id, day.minusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), records));
            }
            baseline = new Baseline(tables);
            baselineEnd = last;
        }

        void changeAt(String clock, Runnable action) {
            long before = jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM checkin_coverage_event", Long.class);
            tx.executeWithoutResult(status -> action.run());
            for (Long id : jdbc.queryForList(
                    "SELECT id FROM checkin_coverage_event WHERE id>? ORDER BY id", Long.class, before))
                effective.put(id, LocalDateTime.parse(day + "T" + clock).toInstant(ZoneOffset.UTC));
        }

        List<Change> changes() {
            List<Change> changes = new ArrayList<>();
            for (var row :
                    jdbc.queryForList("SELECT * FROM checkin_coverage_event WHERE id>? ORDER BY id", baselineEnd)) {
                long id = ((Number) row.get("id")).longValue();
                changes.add(new Change(
                        id,
                        ((Number) row.get("prev_event_id")).longValue(),
                        effective.get(id),
                        ((Number) row.get("tx_id")).longValue(),
                        row.get("table_name").toString(),
                        row.get("op").toString(),
                        ((Number) row.get("row_id")).longValue(),
                        row.get("before_json") == null
                                ? null
                                : json.readTree(row.get("before_json").toString()),
                        row.get("after_json") == null
                                ? null
                                : json.readTree(row.get("after_json").toString())));
            }
            return changes;
        }

        Result replay() {
            return replay(changes());
        }

        Result replay(List<Change> events) {
            return CheckinCoverageReplay.replay(
                    1, day, baseline, events, day.plusDays(2).atStartOfDay().toInstant(ZoneOffset.UTC));
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
