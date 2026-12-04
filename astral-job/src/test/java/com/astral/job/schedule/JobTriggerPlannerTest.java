package com.astral.job.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class JobTriggerPlannerTest {
    private final JobTriggerPlanner planner = new JobTriggerPlanner();
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    @Test
    void fiveAndSixFieldCronNormalizeAndReturnTheSameSavedAndPreviewedInstant() {
        Instant after = Instant.parse("2026-01-01T00:00:00Z");
        String five = "  30\t8  * * *  ";
        String six = "0 30 8 * * *";
        assertEquals(six, JobTriggerPlanner.normalizeCron(five));
        assertEquals(six, JobScheduleService.normalizeCron(five));
        assertEquals(six, JobScheduleService.normalizeCron(six));
        var preview = planner.searchCron(five, ZoneId.of("UTC"), after, 400, after.plus(Duration.ofDays(365)));
        assertEquals(JobTriggerPlanner.CronSearchStatus.FOUND, preview.status());
        assertEquals(six, preview.normalizedExpression());
        assertEquals(Instant.parse("2026-01-01T08:30:00Z"), preview.fireAt());
        assertEquals(
                preview.fireAt(), planner.nextCron(six, ZoneId.of("UTC"), after).orElseThrow());
    }

    @Test
    void invalidCronRetainsTheExpressionFieldAndSevenFieldsAreRejected() {
        for (String expression : List.of("* * * *", "0 30 8 * * * 2026", "0 61 8 * * *", "")) {
            var failure = assertThrows(
                    IllegalArgumentException.class,
                    () -> planner.nextCron(expression, ZoneId.of("UTC"), Instant.EPOCH));
            assertTrue(failure.getMessage().contains("INVALID_CRON"));
            assertTrue(failure.getMessage().contains("expression"));
            assertThrows(IllegalArgumentException.class, () -> JobScheduleService.normalizeCron(expression));
        }
    }

    @Test
    void lastDayOfMonthAndLeapDayKeepTheirExactUtcSuccessors() {
        ZoneId utc = ZoneId.of("UTC");
        assertEquals(
                Instant.parse("2026-02-28T09:00:00Z"),
                planner.nextCron("0 0 9 L * *", utc, Instant.parse("2026-01-31T09:00:00Z"))
                        .orElseThrow());
        assertEquals(
                Instant.parse("2028-02-29T09:00:00Z"),
                planner.nextCron("0 0 9 29 2 *", utc, Instant.parse("2026-03-01T00:00:00Z"))
                        .orElseThrow());
        assertEquals(
                Instant.parse("2104-02-29T09:00:00Z"),
                planner.nextCron("0 0 9 29 2 *", utc, Instant.parse("2096-02-29T09:00:00Z"))
                        .orElseThrow());
    }

    @Test
    void impossibleCalendarDateIsNoNextFireRatherThanSearchLimit() {
        var result = planner.searchCron(
                "0 0 0 30 2 *", ZoneId.of("UTC"), Instant.EPOCH, 400, Instant.parse("2030-01-01T00:00:00Z"));
        assertEquals(JobTriggerPlanner.CronSearchStatus.NO_NEXT_FIRE, result.status());
        assertEquals(null, result.fireAt());
        assertTrue(planner.nextCron("0 0 0 30 2 *", ZoneId.of("UTC"), Instant.EPOCH)
                .isEmpty());
        var schedule =
                new JobSchedule(TriggerType.CRON, "0 0 0 30 2 *", ZoneId.of("UTC"), 0, null, null, null, null, 0);
        assertEquals(null, planner.next(schedule, Instant.EPOCH, new Random(1)));
    }

    @Test
    void dstGapExhaustsCandidateBudgetWithoutClaimingThereCanNeverBeAFire() {
        Instant after = Instant.parse("2026-03-29T00:00:00Z");
        Instant horizon = after.plus(Duration.ofDays(2));
        var limited = planner.searchCron("0 30 2 * * *", BERLIN, after, 1, horizon);
        assertEquals(JobTriggerPlanner.CronSearchStatus.PREVIEW_LIMIT_REACHED, limited.status());
        assertEquals(1, limited.scannedCandidates());
        assertEquals(null, limited.fireAt());
        var found = planner.searchCron("0 30 2 * * *", BERLIN, after, 2, horizon);
        assertEquals(JobTriggerPlanner.CronSearchStatus.FOUND, found.status());
        assertEquals(Instant.parse("2026-03-30T00:30:00Z"), found.fireAt());
        assertEquals(2, found.scannedCandidates());
    }

    @Test
    void fiveYearPreviewHorizonDoesNotMislabelTheNextLeapCenturyOccurrence() {
        Instant after = Instant.parse("2096-02-29T09:00:00Z");
        var limited =
                planner.searchCron("0 0 9 29 2 *", ZoneId.of("UTC"), after, 400, Instant.parse("2101-02-28T09:00:00Z"));
        assertEquals(JobTriggerPlanner.CronSearchStatus.PREVIEW_LIMIT_REACHED, limited.status());
        assertEquals(1, limited.scannedCandidates());
        assertEquals(null, limited.fireAt());
        assertThrows(
                IllegalArgumentException.class,
                () -> planner.searchCron("0 0 0 * * *", ZoneId.of("UTC"), after, 0, after));
    }

    @Test
    void cronSkipsNonexistentLocalTimeDuringSpringGap() {
        Instant after = Instant.parse("2026-03-29T00:00:00Z");

        Instant next = planner.nextCron("0 30 2 * * *", BERLIN, after).orElseThrow();

        assertEquals(Instant.parse("2026-03-30T00:30:00Z"), next);
    }

    @Test
    void cronUsesEarlierOffsetOnceDuringAutumnOverlap() {
        Instant after = Instant.parse("2026-10-25T00:00:00Z");

        Instant next = planner.nextCron("0 30 2 * * *", BERLIN, after).orElseThrow();

        assertEquals(Instant.parse("2026-10-25T00:30:00Z"), next);
        assertEquals(
                Instant.parse("2026-10-26T01:30:00Z"),
                planner.nextCron("0 30 2 * * *", BERLIN, next).orElseThrow());
    }

    @Test
    void fixedRateUsesAnchorAndSkipsElapsedSlots() {
        Instant anchor = Instant.parse("2026-01-01T00:00:00Z");
        Instant after = anchor.plusSeconds(1_200);

        assertEquals(anchor.plusSeconds(1_800), planner.nextFixedRate(anchor, 600, after));
    }

    @Test
    void dailyWindowSkipsLocalTimeThatDoesNotExist() {
        Instant after = Instant.parse("2026-03-29T00:00:00Z");

        Instant next = planner.nextDailyWindow(LocalTime.of(2, 30), LocalTime.of(4, 0), BERLIN, after);

        assertEquals(Instant.parse("2026-03-30T00:30:00Z"), next);
    }

    @Test
    void dailyWindowRejectsCrossMidnightConfiguration() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new JobSchedule(
                        TriggerType.DAILY_WINDOW,
                        null,
                        BERLIN,
                        0,
                        null,
                        LocalTime.of(22, 0),
                        LocalTime.of(2, 0),
                        null,
                        0));
    }

    @Test
    void misfirePoliciesKeepWithinGraceAndApplyBoundedCatchUp() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        List<Instant> planned = List.of(
                now.minus(Duration.ofMinutes(10)), now.minus(Duration.ofMinutes(3)), now.plus(Duration.ofMinutes(3)));

        var skip = planner.applyMisfire(planned, now, Duration.ofMinutes(5), MisfirePolicy.SKIP, 2, Duration.ofDays(1));
        var once = planner.applyMisfire(
                planned, now, Duration.ofMinutes(5), MisfirePolicy.FIRE_ONCE, 2, Duration.ofDays(1));
        var catchUp = planner.applyMisfire(
                planned, now, Duration.ofMinutes(5), MisfirePolicy.CATCH_UP, 0, Duration.ofDays(1));

        assertEquals(List.of(now.minus(Duration.ofMinutes(3))), skip.materialize());
        assertEquals(1, skip.skippedCount());
        assertEquals(List.of(now.minus(Duration.ofMinutes(10)), now.minus(Duration.ofMinutes(3))), once.materialize());
        assertEquals(List.of(now.minus(Duration.ofMinutes(3))), catchUp.materialize());
        assertEquals(1, catchUp.skippedCount());
        assertEquals(now.plus(Duration.ofMinutes(3)), catchUp.nextFuture());
    }

    @Test
    void exactGraceBoundaryIsStillEligible() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        var result = planner.applyMisfire(
                List.of(now.minusSeconds(300)),
                now,
                Duration.ofSeconds(300),
                MisfirePolicy.SKIP,
                1,
                Duration.ofDays(1));
        assertEquals(List.of(now.minusSeconds(300)), result.materialize());
        assertEquals(0, result.skippedCount());
    }

    @Test
    void retryBackoffIsFullJitterWithinCappedExponentialWindow() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Instant retry = planner.retryAt(now, 4, 30, 100, new Random(1));

        assertFalse(retry.isBefore(now));
        assertTrue(retry.isBefore(now.plusSeconds(100)));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
    void savedFiveFieldCronAndPublicPreviewUseTheSameNormalizedExpression() {
        try (PersistentFixture fixture = new PersistentFixture()) {
            long definition = fixture.addDefinition("cron-normalization");
            var input = java.util.Map.<String, Object>of(
                    "name",
                    "Daily",
                    "type",
                    "CRON",
                    "expression",
                    "30 8 * * *",
                    "timezone",
                    "UTC",
                    "expectedDefinitionVersion",
                    1,
                    "status",
                    "ACTIVE");
            var saved = fixture.schedules.saveTrigger(definition, null, input, 42);
            long trigger = Long.parseLong(saved.get("id").toString());
            var persisted = fixture.schedules.requireTrigger(trigger);
            assertEquals("0 30 8 * * *", persisted.getExpression());
            var preview = fixture.schedules.preview(input, 1);
            assertEquals(
                    persisted
                            .getNextFireAt()
                            .toInstant(java.time.ZoneOffset.UTC)
                            .toString(),
                    preview.getFirst().get("fireAt"));
            var invalid = new java.util.HashMap<>(input);
            invalid.put("expression", "0 30 8 * * * 2026");
            assertThrows(IllegalArgumentException.class, () -> fixture.schedules.preview(invalid, 1));
            assertThrows(
                    IllegalArgumentException.class, () -> fixture.schedules.saveTrigger(definition, null, invalid, 42));
            assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM job_trigger", Integer.class));
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
    void reconstructedServicesReuseDailyWindowAndCommittedJitterWithoutChangingTheExecutionKey() {
        try (PersistentFixture fixture = new PersistentFixture()) {
            long definition = fixture.addDefinition("window-restart");
            var input = java.util.Map.<String, Object>of(
                    "name",
                    "Window",
                    "type",
                    "DAILY_WINDOW",
                    "timezone",
                    "UTC",
                    "windowStart",
                    "00:00:00",
                    "windowEnd",
                    "23:59:59",
                    "jitterSeconds",
                    300,
                    "misfirePolicy",
                    "FIRE_ONCE",
                    "expectedDefinitionVersion",
                    1,
                    "status",
                    "ACTIVE");
            long trigger = Long.parseLong(fixture.schedules
                    .saveTrigger(definition, null, input, 42)
                    .get("id")
                    .toString());
            var initiallyPlanned = fixture.schedules.requireTrigger(trigger).getNextFireAt();
            fixture.reconstruct();
            assertEquals(
                    initiallyPlanned, fixture.schedules.requireTrigger(trigger).getNextFireAt());
            fixture.schedules.preview(input, 2);
            assertEquals(
                    initiallyPlanned, fixture.schedules.requireTrigger(trigger).getNextFireAt());

            // Fix the persisted due point, not the wall clock or the planner's random generator.
            var databaseNow = fixture.jdbc.queryForObject(
                    "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", java.time.LocalDateTime.class);
            var due = databaseNow.minusSeconds(1);
            fixture.jdbc.update("UPDATE job_trigger SET next_fire_at=? WHERE id=?", due, trigger);
            fixture.reconstruct();
            assertEquals(due, fixture.schedules.requireTrigger(trigger).getNextFireAt());
            assertEquals(1, fixture.kernel.materializeDue(100));
            var committed = fixture.jdbc.queryForMap(
                    "SELECT execution_key,scheduled_for,available_at FROM job_execution WHERE trigger_id=?", trigger);
            assertEquals(
                    "SCHEDULE:" + trigger + ":1:" + due.toInstant(java.time.ZoneOffset.UTC),
                    committed.get("execution_key"));
            java.time.LocalDateTime available = ((java.sql.Timestamp) committed.get("available_at")).toLocalDateTime();
            assertFalse(available.isBefore(due));
            assertFalse(available.isAfter(due.plusSeconds(300)));
            fixture.reconstruct();
            assertEquals(0, fixture.kernel.materializeDue(100));
            assertEquals(
                    committed,
                    fixture.jdbc.queryForMap(
                            "SELECT execution_key,scheduled_for,available_at FROM job_execution WHERE trigger_id=?",
                            trigger));
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_execution WHERE trigger_id=?", Integer.class, trigger));
        }
    }

    /** Real public services and mappers share an isolated PG schema across reconstructed runtimes. */
    private static final class PersistentFixture implements AutoCloseable {
        private final String schema =
                "planner_" + java.util.UUID.randomUUID().toString().replace("-", "");
        private final org.springframework.jdbc.core.JdbcTemplate admin;
        private final org.springframework.jdbc.datasource.DriverManagerDataSource source;
        private final org.springframework.jdbc.core.JdbcTemplate jdbc;
        private final jakarta.validation.ValidatorFactory validation =
                jakarta.validation.Validation.buildDefaultValidatorFactory();
        private final java.util.concurrent.atomic.AtomicLong ids =
                new java.util.concurrent.atomic.AtomicLong(1_000_000);
        private com.astral.job.execution.JobExecutionKernel kernel;
        private JobScheduleService schedules;
        private com.astral.dao.mapper.JobDefinitionMapper definitions;

        private PersistentFixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new org.springframework.jdbc.core.JdbcTemplate(
                    new org.springframework.jdbc.datasource.DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
            try {
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                                resource("V20261119001__job_checkin_tables.sql"))
                        .execute(source);
                jdbc.execute("""
                        CREATE TABLE sys_config(
                            id BIGINT PRIMARY KEY,
                            config_key VARCHAR(128) UNIQUE NOT NULL,
                            config_name VARCHAR(128) NOT NULL,
                            config_value TEXT,
                            config_type INTEGER,
                            description VARCHAR(256),
                            create_time TIMESTAMP,
                            update_time TIMESTAMP)
                        """);
                jdbc.execute("""
                        CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code VARCHAR(64));
                        CREATE TABLE sys_dict_data(
                            id BIGINT PRIMARY KEY,
                            dict_type_id BIGINT,
                            dict_value VARCHAR(64),
                            dict_label VARCHAR(128),
                            dict_sort INT,
                            status INT);
                        CREATE TABLE sequence_segment(
                            id BIGSERIAL,
                            biz_key VARCHAR(128) UNIQUE,
                            min_value BIGINT,
                            max_value BIGINT,
                            current_max_value BIGINT,
                            step INT,
                            version INT,
                            update_time TIMESTAMP)
                        """);
                var proceduralMigrations = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        resource("V20261119002__job_checkin_constraints.sql"),
                        resource("V20261120004__job_circuit_ownership.sql"));
                proceduralMigrations.setSeparator(
                        org.springframework.jdbc.datasource.init.ScriptUtils.EOF_STATEMENT_SEPARATOR);
                proceduralMigrations.execute(source);
                reconstruct();
            } catch (RuntimeException | AssertionError failure) {
                close();
                throw failure;
            }
        }

        private static org.springframework.core.io.FileSystemResource resource(String name) {
            return new org.springframework.core.io.FileSystemResource(java.nio.file.Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration",
                    name));
        }

        private void reconstruct() {
            if (kernel != null) kernel.destroy();
            var config = new com.baomidou.mybatisplus.core.MybatisConfiguration();
            config.setEnvironment(new org.apache.ibatis.mapping.Environment(
                    "planner-test", new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils.setGlobalConfig(
                    config,
                    new com.baomidou.mybatisplus.core.config.GlobalConfig()
                            .setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig())
                            .setMetaObjectHandler(new com.baomidou.mybatisplus.core.handlers.MetaObjectHandler() {
                                @Override
                                public void insertFill(org.apache.ibatis.reflection.MetaObject row) {
                                    var now = jdbc.queryForObject(
                                            "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'",
                                            java.time.LocalDateTime.class);
                                    if (row.hasSetter("id") && row.getValue("id") == null)
                                        row.setValue("id", ids.incrementAndGet());
                                    if (row.hasSetter("createTime")) row.setValue("createTime", now);
                                    if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                                }

                                @Override
                                public void updateFill(org.apache.ibatis.reflection.MetaObject row) {
                                    // Production services issue explicit database-time updates.
                                }
                            }));
            for (Class<?> mapper : List.of(
                    com.astral.dao.mapper.JobDefinitionMapper.class,
                    com.astral.dao.mapper.JobExecutionMapper.class,
                    com.astral.dao.mapper.JobDedupMapper.class,
                    com.astral.dao.mapper.JobAttemptMapper.class,
                    com.astral.dao.mapper.JobPermitMapper.class,
                    com.astral.dao.mapper.JobRunLogMapper.class,
                    com.astral.dao.mapper.JobOutboxMapper.class,
                    com.astral.dao.mapper.JobResourceMapper.class,
                    com.astral.dao.mapper.JobAuditEventMapper.class,
                    com.astral.dao.mapper.JobTriggerMapper.class,
                    com.astral.dao.mapper.JobCalendarMapper.class,
                    com.astral.dao.mapper.JobCalendarDateMapper.class,
                    com.astral.dao.mapper.JobDependencySubscriptionMapper.class,
                    com.astral.dao.mapper.JobCircuitMapper.class,
                    com.astral.dao.mapper.JobAlertBucketMapper.class,
                    com.astral.dao.mapper.SysConfigMapper.class)) config.addMapper(mapper);
            var session = new org.mybatis.spring.SqlSessionTemplate(
                    new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(config));
            definitions = session.getMapper(com.astral.dao.mapper.JobDefinitionMapper.class);
            var transaction = new org.springframework.jdbc.datasource.DataSourceTransactionManager(source);
            var json = tools.jackson.databind.json.JsonMapper.builder().build();
            var handler = new com.astral.job.api.JobHandler() {
                @Override
                public String type() {
                    return "PLANNER_FIXTURE";
                }

                @Override
                public java.util.Map<String, Object> parameterSchema() {
                    return java.util.Map.of();
                }

                @Override
                public java.util.Set<Capability> capabilities() {
                    return java.util.Set.of(Capability.READ_ONLY);
                }

                @Override
                public void validate(java.util.Map<String, Object> parameters) {}

                @Override
                public com.astral.job.api.JobResult reconcile(com.astral.job.api.JobContext context) {
                    return execute(context);
                }

                @Override
                public com.astral.job.api.JobResult execute(com.astral.job.api.JobContext context) {
                    return new com.astral.job.api.JobResult(
                            com.astral.job.api.JobResult.Outcome.SUCCESS,
                            "VERIFIED",
                            null,
                            null,
                            java.util.Map.of(),
                            java.util.Map.of("verified", true));
                }
            };
            var registry = new com.astral.job.api.JobHandlerRegistry(List.of(handler));
            var audit = new com.astral.job.audit.JobAuditService(
                    session.getMapper(com.astral.dao.mapper.JobAuditEventMapper.class),
                    jdbc,
                    json,
                    validation.getValidator());
            var settings = new com.astral.job.config.JobSettingsService(
                    jdbc, session.getMapper(com.astral.dao.mapper.SysConfigMapper.class), json, audit, transaction);
            var service = new com.astral.job.definition.JobDefinitionService(
                    jdbc,
                    transaction,
                    definitions,
                    registry,
                    List.of(),
                    json,
                    validation.getValidator(),
                    audit,
                    settings);
            schedules = new JobScheduleService(
                    jdbc,
                    transaction,
                    session.getMapper(com.astral.dao.mapper.JobTriggerMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobCalendarMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobCalendarDateMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobDependencySubscriptionMapper.class),
                    service,
                    audit,
                    settings,
                    json,
                    validation.getValidator());
            var resources = session.getMapper(com.astral.dao.mapper.JobResourceMapper.class);
            var outbox = session.getMapper(com.astral.dao.mapper.JobOutboxMapper.class);
            var circuits = new com.astral.job.circuit.JobCircuitService(
                    jdbc,
                    session.getMapper(com.astral.dao.mapper.JobCircuitMapper.class),
                    resources,
                    outbox,
                    settings,
                    json);
            var alerts = new com.astral.job.delivery.JobAlertService(
                    jdbc,
                    session.getMapper(com.astral.dao.mapper.JobAlertBucketMapper.class),
                    outbox,
                    json,
                    transaction);
            kernel = new com.astral.job.execution.JobExecutionKernel(
                    jdbc,
                    transaction,
                    json,
                    registry,
                    List.of(),
                    definitions,
                    session.getMapper(com.astral.dao.mapper.JobExecutionMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobDedupMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobAttemptMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobPermitMapper.class),
                    session.getMapper(com.astral.dao.mapper.JobRunLogMapper.class),
                    outbox,
                    settings,
                    schedules,
                    circuits,
                    alerts);
        }

        private long addDefinition(String code) {
            var row = new com.astral.dao.entity.JobDefinition();
            row.setJobCode(code);
            row.setName(code);
            row.setOwnerNamespace("system");
            row.setHandlerType("PLANNER_FIXTURE");
            row.setStatus("ACTIVE");
            definitions.insert(row);
            return row.getId();
        }

        @Override
        public void close() {
            if (kernel != null) kernel.destroy();
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
