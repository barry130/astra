package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.auth.security.PermissionChecker;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageEventMapper;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageFenceMapper;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoveragePlanMapper;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageSettlementMapper;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobResult;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.schedule.JobScheduleService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** All summary domain writes, plan replay, version checks and outbox identities execute against real PostgreSQL. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
class CheckinDailySummaryPostgresTest {
    @Test
    void verifiedCompletedDayCreatesOneReliableEventAndRepeatedAttemptCannotDuplicateIt() throws Exception {
        try (Fixture f = new Fixture(true)) {
            JobContext context = f.context();
            JobResult first = f.handler.execute(context);
            assertEquals(JobResult.Outcome.SUCCESS, first.outcome());
            assertEquals("SUMMARY_ENQUEUED", first.reasonCode());
            assertEquals(1, f.count("job_outbox"));
            assertEquals(1, f.count("checkin_coverage_settlement"));
            var payload = f.json.readTree(f.jdbc.queryForObject("SELECT payload_json FROM job_outbox", String.class));
            assertEquals("1", payload.path("successCount").asString());
            assertEquals("0", payload.path("missedCount").asString());
            assertEquals("PENDING", f.jdbc.queryForObject("SELECT state FROM job_outbox", String.class));
            JobResult again = f.handler.execute(context);
            assertEquals(JobResult.Outcome.ALREADY_DONE, again.outcome());
            assertEquals(1, f.count("job_outbox"));
            assertEquals("QUEUED", first.evidence().get("notificationState"));
        }
    }

    @Test
    void absentHistoricalEvidenceDoesNotPublishAnUnprovenSummary() throws Exception {
        try (Fixture f = new Fixture(false)) {
            assertThrows(RuntimeException.class, () -> f.handler.execute(f.context()));
            assertEquals(0, f.count("job_outbox"));
            assertEquals(0, f.count("checkin_coverage_settlement"));
        }
    }

    @Test
    void notificationInsertFailureRollsBackSettlementPlanAndFenceTogether() throws Exception {
        try (Fixture f = new Fixture(true)) {
            int initialFences = f.count("checkin_coverage_fence");
            f.jdbc.execute(
                    "CREATE FUNCTION reject_summary_outbox() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.event_type='checkinDailySummary' THEN RAISE EXCEPTION 'fixture notification rejected'; END IF; RETURN NEW; END $$");
            f.jdbc.execute(
                    "CREATE TRIGGER reject_summary_outbox BEFORE INSERT ON job_outbox FOR EACH ROW EXECUTE FUNCTION reject_summary_outbox()");
            assertThrows(RuntimeException.class, () -> f.handler.execute(f.context()));
            assertEquals(0, f.count("job_outbox"));
            assertEquals(0, f.count("checkin_coverage_settlement"));
            assertEquals(0, f.count("checkin_coverage_plan"));
            assertEquals(initialFences, f.count("checkin_coverage_fence"));
            f.jdbc.execute("DROP TRIGGER reject_summary_outbox ON job_outbox");
            assertEquals(
                    JobResult.Outcome.SUCCESS, f.handler.execute(f.context()).outcome());
            assertEquals(1, f.count("job_outbox"));
        }
    }

    @Test
    void staleExecutionOwnerCannotCommitASummaryEvenWhenProofExists() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.jdbc.update("UPDATE job_execution SET owner_epoch=2 WHERE id=12");
            assertThrows(RuntimeException.class, () -> f.handler.execute(f.context()));
            assertEquals(0, f.count("job_outbox"));
            assertEquals(0, f.count("checkin_coverage_settlement"));
        }
    }

    @Test
    void plannedFailedWaitingUnknownAndMissedAccountsAreNotDoubleCounted() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.addOtherAccountResult(20, "FAILED");
            f.addOtherAccountResult(21, "WAITING_AUTH");
            f.addOtherAccountResult(22, "UNKNOWN");
            f.addOtherAccountResult(23, null);
            // Added accounts were not in the historical fixture baseline, so they cannot be invented into its
            // denominator.
            JobResult result = f.handler.execute(f.context());
            assertEquals(JobResult.Outcome.SUCCESS, result.outcome());
            var payload = f.json.readTree(f.jdbc.queryForObject("SELECT payload_json FROM job_outbox", String.class));
            assertEquals("0", payload.path("failedCount").asString());
            assertEquals("0", payload.path("waitingAuthCount").asString());
            assertEquals("0", payload.path("missedCount").asString());
        }
    }

    @Test
    void siteResetAndDstFreezeThePreviousCompletedBusinessDayRatherThanTheRetryDate() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.jdbc.update(
                    "UPDATE checkin_site SET business_timezone='America/New_York',day_reset_at='06:00' WHERE id=1");
            var before = f.freeze(Instant.parse("2026-03-09T09:59:59Z"));
            assertEquals(LocalDate.of(2026, 3, 7), before.businessDate());
            var after = f.freeze(Instant.parse("2026-03-09T10:30:00Z"));
            assertEquals(LocalDate.of(2026, 3, 8), after.businessDate());
            assertEquals(
                    Duration.ofHours(23),
                    Duration.between(
                            Instant.parse(before.data().get("businessStartAt").toString()),
                            Instant.parse(before.data().get("businessEndAt").toString())));
            var fall = f.freeze(Instant.parse("2026-11-02T11:30:00Z"));
            assertEquals(LocalDate.of(2026, 11, 1), fall.businessDate());
            var fallTransition = f.freeze(Instant.parse("2026-11-01T11:30:00Z"));
            assertEquals(
                    Duration.ofHours(25),
                    Duration.between(
                            Instant.parse(
                                    fallTransition.data().get("businessStartAt").toString()),
                            Instant.parse(
                                    fallTransition.data().get("businessEndAt").toString())));
        }
    }

    @Test
    void summaryConfigurationUsesOneVersionedDefinitionAndResetPlusThirtyMinuteTrigger() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.jdbc.update("DELETE FROM job_attempt WHERE id=13");
            f.jdbc.update("DELETE FROM job_execution WHERE id=12");
            f.jdbc.update("DELETE FROM job_definition WHERE id=10");
            var config = f.templates.saveDailySummary(41, 1, Map.of("expectedSiteVersion", 1, "enabled", true));
            assertEquals(
                    "checkin-summary",
                    f.jdbc.queryForObject(
                            "SELECT owner_namespace FROM job_definition WHERE id=?",
                            String.class,
                            Long.parseLong(config.definitionId())));
            assertEquals("00:30", config.localTime());
            assertEquals("ACTIVE", config.definitionStatus());
            assertEquals("ACTIVE", config.triggerStatus());
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_definition WHERE handler_type='CHECKIN_DAILY_SUMMARY'",
                            Integer.class));
            assertNotNull(config.nextFireAt());
            var paused = f.templates.saveDailySummary(
                    41,
                    1,
                    Map.of(
                            "expectedSiteVersion",
                            1,
                            "expectedDefinitionVersion",
                            config.definitionVersion(),
                            "expectedTriggerVersion",
                            config.triggerVersion(),
                            "enabled",
                            false));
            assertEquals(config.definitionId(), paused.definitionId());
            assertEquals(config.triggerId(), paused.triggerId());
            assertEquals("PAUSED", paused.definitionStatus());
            assertEquals("PAUSED", paused.triggerStatus());
            assertThrows(
                    RuntimeException.class,
                    () -> f.templates.saveDailySummary(
                            41,
                            1,
                            Map.of(
                                    "expectedSiteVersion",
                                    1,
                                    "expectedDefinitionVersion",
                                    config.definitionVersion(),
                                    "expectedTriggerVersion",
                                    config.triggerVersion(),
                                    "enabled",
                                    true)));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "daily_summary_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final TransactionTemplate tx;
        final LocalDate day = LocalDate.of(2026, 1, 5);
        final JsonMapper json = JsonMapper.builder().build();
        final CheckinDailySummaryHandler handler;
        final CheckinDailySummaryOwnerPolicy owner;
        final CheckinJobTemplateService templates;
        final AutoCloseable validation;

        Fixture(boolean history) throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            var manager = new DataSourceTransactionManager(source);
            tx = new TransactionTemplate(manager);
            Path migrations = Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration");
            try (Connection c = source.getConnection();
                    Statement s = c.createStatement()) {
                for (String file :
                        List.of("V20261119001__job_checkin_tables.sql", "V20261119002__job_checkin_constraints.sql"))
                    s.execute(Files.readString(migrations.resolve(file)));
            }
            seed();
            try (Connection c = source.getConnection();
                    Statement s = c.createStatement()) {
                s.execute(Files.readString(migrations.resolve("V20261120009__checkin_coverage_ledger.sql")));
            }
            jdbc.execute("CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128),config_value TEXT)");
            if (history) historicalBaseline();
            var config = new MybatisConfiguration();
            config.setEnvironment(new Environment("daily-summary", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            AtomicLong ids = new AtomicLong(1_100_000);
            GlobalConfigUtils.setGlobalConfig(
                    config,
                    new GlobalConfig()
                            .setDbConfig(new GlobalConfig.DbConfig())
                            .setMetaObjectHandler(new MetaObjectHandler() {
                                @Override
                                public void insertFill(MetaObject row) {
                                    if (row.hasSetter("id") && row.getValue("id") == null)
                                        row.setValue("id", ids.incrementAndGet());
                                    if (row.hasSetter("createTime") && row.getValue("createTime") == null)
                                        row.setValue("createTime", now());
                                    if (row.hasSetter("updateTime") && row.getValue("updateTime") == null)
                                        row.setValue("updateTime", now());
                                }

                                @Override
                                public void updateFill(MetaObject row) {}
                            }));
            for (Class<?> mapper : List.of(
                    CheckinCoverageEventMapper.class,
                    CheckinCoveragePlanMapper.class,
                    CheckinCoverageSettlementMapper.class,
                    CheckinCoverageFenceMapper.class,
                    CheckinSiteMapper.class,
                    CheckinAccountMapper.class,
                    JobOutboxMapper.class,
                    JobDefinitionMapper.class,
                    JobTriggerMapper.class,
                    JobCalendarMapper.class,
                    JobCalendarDateMapper.class,
                    JobDependencySubscriptionMapper.class,
                    JobCommandReceiptMapper.class,
                    JobAuditEventMapper.class,
                    SysConfigMapper.class)) config.addMapper(mapper);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            var ledger = new CheckinCoverageLedgerService(
                    session.getMapper(CheckinCoverageEventMapper.class),
                    session.getMapper(CheckinCoverageSettlementMapper.class),
                    session.getMapper(CheckinCoveragePlanMapper.class),
                    session.getMapper(CheckinCoverageFenceMapper.class),
                    session.getMapper(CheckinSiteMapper.class),
                    jdbc,
                    manager,
                    json);
            PluginRegistry plugins = mock(PluginRegistry.class);
            when(plugins.isEnabled("checkin")).thenReturn(true);
            handler = new CheckinDailySummaryHandler(
                    ledger, session.getMapper(JobOutboxMapper.class), jdbc, plugins, manager, json);
            owner = new CheckinDailySummaryOwnerPolicy(jdbc, plugins, mock(PermissionChecker.class));
            var factory = Validation.buildDefaultValidatorFactory();
            validation = factory;
            var audit = new JobAuditService(
                    session.getMapper(JobAuditEventMapper.class), jdbc, json, factory.getValidator());
            var settings = new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), json, audit, manager);
            var definitions = new JobDefinitionService(
                    jdbc,
                    manager,
                    session.getMapper(JobDefinitionMapper.class),
                    new JobHandlerRegistry(List.of(handler)),
                    List.of(owner),
                    json,
                    factory.getValidator(),
                    audit,
                    settings);
            var schedules = new JobScheduleService(
                    jdbc,
                    manager,
                    session.getMapper(JobTriggerMapper.class),
                    session.getMapper(JobCalendarMapper.class),
                    session.getMapper(JobCalendarDateMapper.class),
                    session.getMapper(JobDependencySubscriptionMapper.class),
                    definitions,
                    audit,
                    settings,
                    json,
                    factory.getValidator());
            templates = new CheckinJobTemplateService(
                    session.getMapper(CheckinSiteMapper.class),
                    session.getMapper(CheckinAccountMapper.class),
                    jdbc,
                    manager,
                    definitions,
                    schedules,
                    session.getMapper(JobCommandReceiptMapper.class),
                    audit,
                    settings,
                    json);
        }

        void seed() {
            tx.executeWithoutResult(status -> {
                LocalDateTime old = day.minusDays(10).atStartOfDay(), now = now();
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time) VALUES(1,'summary','Summary','https://summary.example','[\"https://summary.example\"]','BUTTON_REWARD','HTTP','UTC','00:00',TRUE,1,?,?)",
                        old,
                        old);
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,version,create_time,update_time) VALUES(3,'account:2','Account','checkin','CHECKIN','ACTIVE','{\"accountId\":\"2\"}',1,?,?),(10,'site:1:daily-summary','Summary','checkin-summary','CHECKIN_DAILY_SUMMARY','ACTIVE','{\"siteId\":\"1\"}',1,?,?)",
                        old,
                        old,
                        old,
                        old);
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,enabled,version,create_time,update_time) VALUES(2,1,'account','subject',3,'COOKIE_IMPORT','HTTP_COOKIE',TRUE,1,?,?)",
                        old,
                        old);
                jdbc.update(
                        "INSERT INTO job_trigger(id,definition_id,name,type,status,expression,timezone,misfire_policy,version,create_time,update_time) VALUES(4,3,'morning','CRON','ACTIVE','0 0 9 * * *','UTC','SKIP',1,?,?)",
                        old,
                        old);
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,deadline_at,business_date,state,definition_version,owner_id,owner_epoch,lease_until,snapshot_json,create_time,update_time) VALUES(12,10,'summary-12','MANUAL','MANUAL',?,?,?,?,'RUNNING',1,'summary-worker',1,?,?,?,?)",
                        now,
                        now,
                        now.plusHours(1),
                        day,
                        now.plusHours(1),
                        "{}",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO job_attempt(id,execution_id,attempt_no,kind,owner_id,owner_epoch,state,create_time,update_time) VALUES(13,12,1,'EXECUTE','summary-worker',1,'RUNNING',?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_daily_result(id,site_id,account_id,business_date,status,execution_ref,remote_subject,verified_at,evidence_json,retention_source,retention_version,create_time) VALUES(5,1,2,?,'VERIFIED_SUCCESS','past-execution','subject',?,'{}','DEFAULT',1,?)",
                        day,
                        old,
                        old);
            });
        }

        void historicalBaseline() {
            // Historical authoritative fixture rows: immutable INSERTs only, full real projection functions and
            // SQL hash canonicalization. No guard is disabled and no existing event timestamp is rewritten.
            tx.executeWithoutResult(status -> {
                String previous = "";
                Long previousId = null;
                long id = 1_000_001;
                LocalDateTime captured = day.minusDays(2).atStartOfDay();
                for (String table : List.of(
                        "checkin_site",
                        "checkin_account",
                        "job_definition",
                        "job_trigger",
                        "job_calendar",
                        "job_calendar_date")) {
                    String after = jdbc.queryForObject(baselineProjectionSql(table), String.class);
                    String hash = jdbc.queryForObject(
                            "SELECT encode(sha256(convert_to(? || '|' || ? || '|B|0|||' || ? || '|' || to_char(?::timestamp,'YYYY-MM-DD HH24:MI:SS.US'),'UTF8')),'hex')",
                            String.class,
                            previous,
                            table,
                            after,
                            captured);
                    jdbc.update(
                            "INSERT INTO checkin_coverage_event(id,table_name,op,row_id,before_json,after_json,occurred_at,tx_id,chain_hash,prev_event_id) VALUES(?,?,'B',0,NULL,?,?,1,?,?)",
                            id,
                            table,
                            after,
                            captured,
                            hash,
                            previousId);
                    previous = hash;
                    previousId = id++;
                }
                jdbc.update(
                        "UPDATE sequence_segment SET max_value=GREATEST(max_value,?),current_max_value=GREATEST(current_max_value,?) WHERE biz_key='checkin_coverage_event_id'",
                        id - 1,
                        id - 1);
                jdbc.update(
                        "INSERT INTO checkin_coverage_fence(id,seen_through,observed_at) VALUES(1,?,?)",
                        id - 1,
                        captured.plusSeconds(1));
            });
        }

        void addOtherAccountResult(long id, String state) {
            // Out-of-cohort execution facts must not change an immutable denominator.
            if (state != null)
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,deadline_at,business_date,state,definition_version,snapshot_json,create_time,update_time) VALUES(?,3,?,'MANUAL','MANUAL',?,?,?, ?,?,1,?, ?,?)",
                        id,
                        "extra-" + id,
                        now(),
                        now(),
                        now().plusHours(1),
                        day,
                        state,
                        json.writeValueAsString(Map.of("siteId", "1", "accountId", Long.toString(id))),
                        now(),
                        now());
        }

        JobOwnerPolicy.Snapshot freeze(Instant scheduled) {
            return tx.execute(status -> owner.freeze(new JobOwnerPolicy.SnapshotRequest(
                    10, CheckinDailySummaryOwnerPolicy.code(1), 1, scheduled, Map.of("siteId", "1"))));
        }

        JobContext context() {
            Map<String, Object> snapshot = new java.util.LinkedHashMap<>(
                    freeze(day.plusDays(1).atTime(0, 30).toInstant(ZoneOffset.UTC))
                            .data());
            JobContext.Control control = mock(JobContext.Control.class);
            return new JobContext(
                    12, 13, 1, Instant.now().plusSeconds(30), Map.of("siteId", "1"), snapshot, false, control);
        }

        private String baselineProjectionSql(String table) {
            return switch (table) {
                case "checkin_site" -> """
                        SELECT COALESCE(jsonb_agg(checkin_coverage_proj_site(r)::jsonb ORDER BY r.id),
                                        '[]'::jsonb)::text
                        FROM checkin_site r
                        """;
                case "checkin_account" -> """
                        SELECT COALESCE(jsonb_agg(checkin_coverage_proj_account(r)::jsonb ORDER BY r.id),
                                        '[]'::jsonb)::text
                        FROM checkin_account r
                        """;
                case "job_definition" -> """
                        SELECT COALESCE(jsonb_agg(checkin_coverage_proj_definition(r)::jsonb ORDER BY r.id),
                                        '[]'::jsonb)::text
                        FROM job_definition r
                        """;
                case "job_trigger" -> """
                        SELECT COALESCE(jsonb_agg(checkin_coverage_proj_trigger(r)::jsonb ORDER BY r.id),
                                        '[]'::jsonb)::text
                        FROM job_trigger r
                        """;
                case "job_calendar" -> """
                        SELECT COALESCE(jsonb_agg(checkin_coverage_proj_calendar(r)::jsonb ORDER BY r.id),
                                        '[]'::jsonb)::text
                        FROM job_calendar r
                        """;
                case "job_calendar_date" -> """
                        SELECT COALESCE(jsonb_agg(checkin_coverage_proj_calendar_date(r)::jsonb ORDER BY r.id),
                                        '[]'::jsonb)::text
                        FROM job_calendar_date r
                        """;
                default -> throw new IllegalArgumentException("Unknown coverage table");
            };
        }

        int count(String table) {
            return jdbc.queryForObject(
                    String.format("SELECT COUNT(*) FROM %s", SqlIdentifiers.requireSafe(table)), Integer.class);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        @Override
        public void close() throws Exception {
            try {
                validation.close();
            } finally {
                admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
            }
        }
    }
}
