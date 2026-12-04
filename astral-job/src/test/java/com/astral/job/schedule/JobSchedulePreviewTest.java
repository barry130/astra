package com.astral.job.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.job.web.JobScheduleController;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

/** Public service/route contract tests; only the calendar case requires actual PostgreSQL. */
class JobSchedulePreviewTest {
    private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
    private final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void closeValidation() {
        validation.close();
    }

    private JobScheduleService service(JdbcTemplate jdbc) {
        // No read-only preview transaction is executed; missing dependencies must not be used.
        return new JobScheduleService(
                jdbc,
                new DataSourceTransactionManager(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                json,
                validation.getValidator());
    }

    private static Map<String, Object> trigger(String type) {
        var input = new HashMap<String, Object>();
        input.put("name", "Preview fixture");
        input.put("type", type);
        input.put("timezone", "UTC");
        return input;
    }

    @Test
    void leapCenturyPreviewPreservesFoundResultsWhenTheFiveYearBudgetEnds() {
        var input = trigger("CRON");
        input.put("expression", "0 0 9 29 2 *");
        Instant asOf = Instant.parse("2096-01-01T00:00:00Z");
        var result = service(null).previewDetailed(input, 2, asOf);
        assertEquals("PREVIEW_LIMIT_REACHED", result.stopReason());
        assertEquals(1, result.moments().size());
        assertEquals("2096-02-29T09:00:00Z", result.moments().getFirst().get("fireAt"));
        assertEquals("2101-01-01T00:00:00Z", result.horizonUtc());
        assertEquals(asOf.toString(), result.asOfUtc());
        assertTrue(result.scannedCandidates() <= 400);
    }

    @Test
    void fillingTheRequestedCountDoesNotSearchAndDiscardAValidLastResult() {
        var input = trigger("CRON");
        input.put("expression", "0 0 9 29 2 *");
        var result = service(null).previewDetailed(input, 1, Instant.parse("2096-01-01T00:00:00Z"));
        assertNull(result.stopReason());
        assertEquals(1, result.scannedCandidates());
        assertEquals(1, result.moments().size());
    }

    @Test
    void noSuccessorIsDistinctFromHorizonAndInvalidExpressionRetainsItsField() {
        var impossible = trigger("CRON");
        impossible.put("expression", "0 0 0 30 2 *");
        var result = service(null).previewDetailed(impossible, 10, Instant.parse("2026-01-01T00:00:00Z"));
        assertEquals("NO_NEXT_FIRE", result.stopReason());
        assertTrue(result.moments().isEmpty());
        impossible.put("expression", "0 0 0 * * * 2026");
        var failure = assertThrows(
                IllegalArgumentException.class, () -> service(null).previewDetailed(impossible, 1, Instant.EPOCH));
        assertTrue(failure.getMessage().contains("expression"));
    }

    @Test
    void fixedAsOfAndSharedNormalizationAreDeterministicAcrossServiceInstances() {
        var input = trigger("CRON");
        input.put("expression", "30 8 * * *");
        Instant asOf = Instant.parse("2026-01-01T00:00:00Z");
        var one = service(null).previewDetailed(input, 3, asOf);
        var two = service(null).previewDetailed(input, 3, asOf);
        assertEquals(one, two);
        assertEquals("0 30 8 * * *", one.normalizedExpression());
        assertEquals(
                JobTriggerPlanner.normalizeCron(input.get("expression").toString()),
                JobScheduleService.normalizeCron(input.get("expression").toString()));
        assertEquals(
                Set.of("fireAt", "utc", "localOffset", "jitterFrom", "jitterTo"),
                one.moments().getFirst().keySet());
    }

    @Test
    void onceAndEventDrivenAndFixedDelayHaveExplicitNonRecurringResults() {
        Instant asOf = Instant.parse("2026-01-01T00:00:00Z");
        var once = trigger("ONCE");
        once.put("fireAt", "2026-01-01T01:00:00Z");
        var one = service(null).previewDetailed(once, 10, asOf);
        assertEquals(1, one.moments().size());
        assertEquals("NO_NEXT_FIRE", one.stopReason());
        assertNull(one.normalizedExpression());
        assertTrue(service(null)
                .previewDetailed(once, 10, Instant.parse("2026-01-02T00:00:00Z"))
                .moments()
                .isEmpty());

        var dependency = trigger("DEPENDENCY");
        dependency.put("upstreamDefinitionId", "21");
        var events = service(null).previewDetailed(dependency, 10, asOf);
        assertTrue(events.eventDriven());
        assertTrue(events.moments().isEmpty());
        assertNull(events.stopReason());

        var delay = trigger("FIXED_DELAY");
        delay.put("intervalSeconds", 60);
        delay.put("anchorAt", "2026-01-01T02:00:00Z");
        var initial = service(null).previewDetailed(delay, 10, asOf);
        assertTrue(initial.continuationRequiresCompletion());
        assertEquals(1, initial.moments().size());
        assertEquals("2026-01-01T02:00:00Z", initial.moments().getFirst().get("fireAt"));
        assertNull(initial.stopReason());
    }

    @Test
    void fixedRateMissingAnchorUsesTheExplicitClockWithoutAnyDatabaseClockRead() {
        var input = trigger("FIXED_RATE");
        input.put("intervalSeconds", 60);
        var result = service(null).previewDetailed(input, 2, Instant.parse("2026-01-01T00:00:00Z"));
        assertEquals("2026-01-01T00:01:00Z", result.moments().getFirst().get("fireAt"));
        assertEquals("2026-01-01T00:02:00Z", result.moments().getLast().get("fireAt"));
        assertFalse(result.continuationRequiresCompletion());
    }

    @Test
    void dailyWindowPreviewReportsTheUnfixedRangeRatherThanDrawingNewRandomTimes() {
        var input = trigger("DAILY_WINDOW");
        input.put("windowStart", "08:00");
        input.put("windowEnd", "09:00");
        Instant asOf = Instant.parse("2026-01-01T00:00:00Z");
        var result = service(null).previewDetailed(input, 2, asOf);
        assertFalse(result.randomWindowFixed());
        assertEquals(result, service(null).previewDetailed(input, 2, asOf));
        assertEquals("2026-01-01T08:00:00Z", result.moments().getFirst().get("jitterFrom"));
        assertEquals(
                "2026-01-01T08:59:59.999999999Z", result.moments().getFirst().get("jitterTo"));
        assertEquals("2026-01-02T08:00:00Z", result.moments().getLast().get("fireAt"));
    }

    @Test
    void detailedControllerParsesTheUtcQueryClockAndKeepsLegacyPreviewReturnType() throws Exception {
        var input = trigger("CRON");
        input.put("expression", "30 8 * * *");
        input.put("count", 1);
        var body = json.convertValue(input, JobScheduleController.TriggerInput.class);
        var controller = new JobScheduleController(service(null), null);
        var response = controller.previewDetails(body, "2026-01-01T00:00:00Z");
        assertEquals("2026-01-01T00:00:00Z", response.getData().asOfUtc());
        assertEquals(1, response.getData().moments().size());
        assertThrows(IllegalArgumentException.class, () -> controller.previewDetails(body, "not-a-clock"));
        assertThrows(
                IllegalArgumentException.class, () -> controller.previewDetails(body, "2026-01-01T01:00:00+01:00"));
        var legacy = JobScheduleController.class.getMethod("preview", JobScheduleController.TriggerInput.class);
        assertTrue(legacy.getGenericReturnType().getTypeName().contains("java.util.List"));
    }

    @Test
    @EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
    void postgresCalendarExclusionsShareTheFourHundredCandidateBudgetWithoutWrites() {
        String schema = "preview_" + UUID.randomUUID().toString().replace("-", "");
        String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
        admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
        try {
            var jdbc =
                    new JdbcTemplate(new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", ""));
            jdbc.execute("""
                    CREATE TABLE job_calendar(
                        id BIGINT PRIMARY KEY,
                        name VARCHAR(128),
                        timezone VARCHAR(64),
                        enabled BOOLEAN,
                        excluded_weekdays TEXT);
                    CREATE TABLE job_calendar_date(
                        calendar_id BIGINT,
                        local_date DATE,
                        action VARCHAR(16))
                    """);
            jdbc.update("INSERT INTO job_calendar VALUES(1,'Excluded','UTC',TRUE,'[1,2,3,4,5,6,7]')");
            var input = trigger("CRON");
            input.put("expression", "* * * * * *");
            input.put("calendarId", "1");
            var result = service(jdbc).previewDetailed(input, 1, Instant.parse("2026-01-01T00:00:00Z"));
            assertEquals("PREVIEW_LIMIT_REACHED", result.stopReason());
            assertEquals(400, result.scannedCandidates());
            assertTrue(result.moments().isEmpty());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM job_calendar_date", Integer.class));
            assertEquals(
                    "[1,2,3,4,5,6,7]",
                    jdbc.queryForObject("SELECT excluded_weekdays FROM job_calendar WHERE id=1", String.class));
            var legacy = service(jdbc)
                    .preview(
                            Map.of("name", "Legacy", "type", "CRON", "timezone", "UTC", "expression", "30 8 * * *"), 1);
            assertEquals(1, legacy.size());
            assertEquals(
                    Set.of("fireAt", "utc", "localOffset", "jitterFrom", "jitterTo"),
                    legacy.getFirst().keySet());
        } finally {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
