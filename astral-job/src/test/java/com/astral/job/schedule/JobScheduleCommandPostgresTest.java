package com.astral.job.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobCalendar;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.entity.JobTrigger;
import com.astral.dao.mapper.JobAlertBucketMapper;
import com.astral.dao.mapper.JobAttemptMapper;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobCircuitMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDedupMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobPermitMapper;
import com.astral.dao.mapper.JobResourceMapper;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobResult;
import com.astral.job.audit.JobAuditService;
import com.astral.job.circuit.JobCircuitService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.delivery.JobAlertService;
import com.astral.job.execution.JobExecutionKernel;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL regression for the schedule command surface: an event replay enqueues exactly one
 * manual generation under the global lock order and its command receipt makes repeats idempotent,
 * while a calendar cancel only ever touches the exact previewed set bound by version plus content hash.
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobScheduleCommandPostgresTest {

    @Test
    void replayEnqueuesOneGenerationUnderTheGlobalLockOrderAndItsReceiptMakesRepeatsIdempotent() {
        try (Fixture f = new Fixture()) {
            long upstream = f.definition("replay-upstream");
            long downstream = f.definition("replay-downstream");
            long trigger = f.dependencyTrigger(downstream, upstream);
            String event = f.event("EXECUTION_SUCCEEDED", upstream);

            Map<String, Object> response = f.commands.replayTrigger(
                    trigger, new JobScheduleCommandService.Replay("replay-once", 1, 1, event, null), 1001L);
            assertEquals(Long.toString(trigger), response.get("triggerId"));
            assertEquals(event, response.get("eventId"));
            long execution = Long.parseLong((String) response.get("executionId"));
            assertEquals("READY", f.text("SELECT state FROM job_execution WHERE id=?", execution));
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE definition_id=?", downstream));

            Map<String, Object> repeated = f.commands.replayTrigger(
                    trigger, new JobScheduleCommandService.Replay("replay-once", 1, 1, event, null), 1001L);
            assertEquals(response, repeated);
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE definition_id=?", downstream));

            BusinessException actor = assertThrows(
                    BusinessException.class,
                    () -> f.commands.replayTrigger(
                            trigger, new JobScheduleCommandService.Replay("replay-once", 1, 1, event, null), 1002L));
            assertEquals("JOB_REQUEST_ID_CONFLICT", actor.getErrorCode());

            BusinessException stale = assertThrows(
                    BusinessException.class,
                    () -> f.commands.replayTrigger(
                            trigger, new JobScheduleCommandService.Replay("replay-stale", 2, 1, event, null), 1001L));
            assertEquals("JOB_VERSION_CONFLICT", stale.getErrorCode());

            BusinessException unretained = assertThrows(
                    BusinessException.class,
                    () -> f.commands.replayTrigger(
                            trigger,
                            new JobScheduleCommandService.Replay("replay-missing", 1, 1, "no-such-event", null),
                            1001L));
            assertEquals("JOB_EVENT_NOT_RETAINED", unretained.getErrorCode());

            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.commands.replayTrigger(
                            f.cronTrigger(downstream),
                            new JobScheduleCommandService.Replay("replay-cron", 1, 1, event, null),
                            1001L));

            long otherUpstream = f.definition("replay-other-upstream");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.commands.replayTrigger(
                            trigger,
                            new JobScheduleCommandService.Replay(
                                    "replay-foreign", 1, 1, f.event("EXECUTION_SUCCEEDED", otherUpstream), null),
                            1001L));

            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.commands.replayTrigger(
                            trigger,
                            new JobScheduleCommandService.Replay(
                                    "replay-failed", 1, 1, f.event("EXECUTION_FAILED", upstream), null),
                            1001L));

            f.jdbc.update("UPDATE job_trigger SET version=version+? WHERE id=?", 1, trigger);
            f.jdbc.update("DELETE FROM job_outbox WHERE event_id=?", event);
            assertEquals(
                    response,
                    f.commands.replayTrigger(
                            trigger, new JobScheduleCommandService.Replay("replay-once", 1, 1, event, null), 1001L));
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE definition_id=?", downstream));
        }
    }

    @Test
    void aCalendarCancelTouchesOnlyTheExactPreviewedSetBoundByVersionAndContentHash() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition("cancel-definition");
            long calendar = f.calendar();
            long trigger = f.calendarTrigger(definition, calendar);
            long done = f.execution(definition, "cancel-done");
            f.kernel.complete(
                    f.kernel.claim("cancel-fixture").orElseThrow(),
                    new JobResult(
                            JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true)));
            long waiting = f.execution(definition, "cancel-waiting");
            long scheduled = f.execution(definition, "cancel-scheduled");
            f.jdbc.update(
                    "UPDATE job_execution SET trigger_id=? WHERE id IN (?,?,?)", trigger, done, waiting, scheduled);
            f.jdbc.update("UPDATE job_execution SET state='SCHEDULED' WHERE id=?", scheduled);

            Map<String, Object> preview = f.commands.previewCalendarCancel(calendar);
            assertEquals(1, preview.get("calendarVersion"));
            assertEquals(2L, preview.get("total"));
            assertEquals(Boolean.FALSE, preview.get("truncated"));
            List<Map<String, Object>> affected = (List<Map<String, Object>>) preview.get("affected");
            assertEquals(2, affected.size());
            String hash = (String) preview.get("contentHash");
            assertEquals(64, hash.length());

            BusinessException staleVersion = assertThrows(
                    BusinessException.class,
                    () -> f.commands.cancelCalendarExecutions(
                            calendar,
                            new JobScheduleCommandService.CalendarCancel("cancel-stale", 2, hash, null),
                            1001L));
            assertEquals("JOB_VERSION_CONFLICT", staleVersion.getErrorCode());

            BusinessException wrongHash = assertThrows(
                    BusinessException.class,
                    () -> f.commands.cancelCalendarExecutions(
                            calendar,
                            new JobScheduleCommandService.CalendarCancel("cancel-wrong-hash", 1, "0".repeat(64), null),
                            1001L));
            assertEquals("JOB_VERSION_CONFLICT", wrongHash.getErrorCode());

            Map<String, Object> cancelled = f.commands.cancelCalendarExecutions(
                    calendar,
                    new JobScheduleCommandService.CalendarCancel("cancel-once", 1, hash, "calendar replaced"),
                    1001L);
            assertEquals(2, cancelled.get("cancelled"));
            assertEquals(0, cancelled.get("skipped"));
            assertEquals("CANCELLED", f.text("SELECT state FROM job_execution WHERE id=?", waiting));
            assertEquals("CANCELLED", f.text("SELECT state FROM job_execution WHERE id=?", scheduled));
            assertEquals("SUCCEEDED", f.text("SELECT state FROM job_execution WHERE id=?", done));

            f.jdbc.update("UPDATE job_calendar SET version=version+? WHERE id=?", 1, calendar);
            Map<String, Object> repeated = f.commands.cancelCalendarExecutions(
                    calendar,
                    new JobScheduleCommandService.CalendarCancel("cancel-once", 1, hash, "calendar replaced"),
                    1001L);
            assertEquals(cancelled, repeated);

            BusinessException actor = assertThrows(
                    BusinessException.class,
                    () -> f.commands.cancelCalendarExecutions(
                            calendar,
                            new JobScheduleCommandService.CalendarCancel("cancel-once", 1, hash, "calendar replaced"),
                            1002L));
            assertEquals("JOB_REQUEST_ID_CONFLICT", actor.getErrorCode());

            Map<String, Object> after = f.commands.previewCalendarCancel(calendar);
            assertEquals(0L, after.get("total"));
            List<Map<String, Object>> empty = (List<Map<String, Object>>) after.get("affected");
            assertTrue(empty.isEmpty());
        }
    }

    @SuppressWarnings("unchecked")
    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_command_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JobExecutionKernel kernel;
        private final JobScheduleCommandService commands;
        private final JobDefinitionMapper definitions;
        private final JobTriggerMapper triggers;
        private final JobCalendarMapper calendars;
        private final JobOutboxMapper outboxes;
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        private final JsonMapper serde = JsonMapper.builder().build();

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                new ResourceDatabasePopulator(new FileSystemResource(Path.of(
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
                jdbc.execute("""
                        CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128) UNIQUE NOT NULL,
                        config_name VARCHAR(128) NOT NULL,config_value TEXT,config_type INTEGER,description VARCHAR(256),
                        create_time TIMESTAMP,update_time TIMESTAMP)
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
                try {
                    jdbc.execute(java.nio.file.Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261119002__job_checkin_constraints.sql")));
                    jdbc.execute(java.nio.file.Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261120004__job_circuit_ownership.sql")));
                } catch (java.io.IOException missing) {
                    throw new IllegalStateException("Circuit migration missing", missing);
                }
                var config = new MybatisConfiguration();
                config.setEnvironment(
                        new Environment("job-command-test", new SpringManagedTransactionFactory(), source));
                config.setMapUnderscoreToCamelCase(true);
                var ids = new AtomicLong(1_000_000);
                GlobalConfigUtils.setGlobalConfig(
                        config,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(MetaObject row) {
                                        LocalDateTime now = jdbc.queryForObject(
                                                "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                                        if (row.getValue("id") == null) {
                                            row.setValue("id", ids.incrementAndGet());
                                        }
                                        if (row.hasSetter("createTime")) {
                                            row.setValue("createTime", now);
                                        }
                                        if (row.hasSetter("updateTime")) {
                                            row.setValue("updateTime", now);
                                        }
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {
                                        // The kernel's explicit UPDATEs use database time directly.
                                    }
                                }));
                config.addMapper(JobDefinitionMapper.class);
                config.addMapper(JobExecutionMapper.class);
                config.addMapper(JobDedupMapper.class);
                config.addMapper(JobAttemptMapper.class);
                config.addMapper(JobCircuitMapper.class);
                config.addMapper(JobAlertBucketMapper.class);
                config.addMapper(JobPermitMapper.class);
                config.addMapper(JobRunLogMapper.class);
                config.addMapper(JobOutboxMapper.class);
                config.addMapper(JobResourceMapper.class);
                config.addMapper(JobAuditEventMapper.class);
                config.addMapper(JobCommandReceiptMapper.class);
                config.addMapper(SysConfigMapper.class);
                config.addMapper(JobTriggerMapper.class);
                config.addMapper(JobCalendarMapper.class);
                config.addMapper(JobCalendarDateMapper.class);
                config.addMapper(JobDependencySubscriptionMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                definitions = session.getMapper(JobDefinitionMapper.class);
                triggers = session.getMapper(JobTriggerMapper.class);
                calendars = session.getMapper(JobCalendarMapper.class);
                outboxes = session.getMapper(JobOutboxMapper.class);
                var tx = new DataSourceTransactionManager(source);
                var handler = new FixtureHandler();
                var registry = new JobHandlerRegistry(List.of(handler));
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, serde, validation.getValidator());
                var settings = new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), serde, audit, tx);
                var definitionService = new JobDefinitionService(
                        jdbc, tx, definitions, registry, List.of(), serde, validation.getValidator(), audit, settings);
                var schedules = new JobScheduleService(
                        jdbc,
                        tx,
                        triggers,
                        calendars,
                        session.getMapper(JobCalendarDateMapper.class),
                        session.getMapper(JobDependencySubscriptionMapper.class),
                        definitionService,
                        audit,
                        settings,
                        serde,
                        validation.getValidator());
                var circuits = new JobCircuitService(
                        jdbc,
                        session.getMapper(JobCircuitMapper.class),
                        session.getMapper(JobResourceMapper.class),
                        outboxes,
                        settings,
                        serde);
                var alerts =
                        new JobAlertService(jdbc, session.getMapper(JobAlertBucketMapper.class), outboxes, serde, tx);
                kernel = new JobExecutionKernel(
                        jdbc,
                        tx,
                        serde,
                        registry,
                        List.of(),
                        definitions,
                        session.getMapper(JobExecutionMapper.class),
                        session.getMapper(JobDedupMapper.class),
                        session.getMapper(JobAttemptMapper.class),
                        session.getMapper(JobPermitMapper.class),
                        session.getMapper(JobRunLogMapper.class),
                        outboxes,
                        settings,
                        schedules,
                        circuits,
                        alerts);
                commands = new JobScheduleCommandService(
                        jdbc,
                        tx,
                        schedules,
                        kernel,
                        session.getMapper(JobCommandReceiptMapper.class),
                        audit,
                        settings,
                        serde);
            } catch (RuntimeException | AssertionError e) {
                close();
                throw e;
            }
        }

        long definition(String code) {
            var d = new JobDefinition();
            d.setJobCode(code);
            d.setName(code);
            d.setOwnerNamespace("system");
            d.setHandlerType("FIXTURE");
            d.setStatus("ACTIVE");
            definitions.insert(d);
            return d.getId();
        }

        long dependencyTrigger(long definition, long upstream) {
            var t = new JobTrigger();
            t.setDefinitionId(definition);
            t.setName("dependency-fixture");
            t.setType("DEPENDENCY");
            t.setStatus("ACTIVE");
            t.setTimezone("UTC");
            t.setUpstreamDefinitionId(upstream);
            t.setSubscriptionVersion(1);
            triggers.insert(t);
            return t.getId();
        }

        long cronTrigger(long definition) {
            var t = new JobTrigger();
            t.setDefinitionId(definition);
            t.setName("cron-fixture");
            t.setType("CRON");
            t.setStatus("ACTIVE");
            t.setTimezone("UTC");
            t.setExpression("0 0 9 * * *");
            triggers.insert(t);
            return t.getId();
        }

        long calendarTrigger(long definition, long calendar) {
            var t = new JobTrigger();
            t.setDefinitionId(definition);
            t.setName("calendar-fixture");
            t.setType("CRON");
            t.setStatus("ACTIVE");
            t.setTimezone("UTC");
            t.setExpression("0 0 9 * * *");
            t.setCalendarId(calendar);
            t.setCalendarVersion(1);
            triggers.insert(t);
            return t.getId();
        }

        long calendar() {
            var c = new JobCalendar();
            c.setName("cancel-calendar-" + UUID.randomUUID());
            c.setTimezone("UTC");
            calendars.insert(c);
            return c.getId();
        }

        String event(String eventType, long upstreamDefinition) {
            JobOutbox row = new JobOutbox();
            row.setEventId(UUID.randomUUID().toString());
            row.setAggregateType("JOB_EXECUTION");
            row.setAggregateId(1001L);
            row.setEventType(eventType);
            LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
            row.setOccurredAt(now);
            row.setNextAttemptAt(now);
            row.setPayloadJson(serde.writeValueAsString(Map.of("definitionId", Long.toString(upstreamDefinition))));
            row.setState("SENT");
            row.setAttemptCount(1);
            row.setVersion(1);
            outboxes.insert(row);
            return row.getEventId();
        }

        long execution(long definition, String requestId) {
            var receipt = kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest(requestId, 1, Map.of(), Map.of(), null));
            return Long.parseLong(receipt.executionId());
        }

        String text(String sql, Object... args) {
            return jdbc.queryForObject(sql, String.class, args);
        }

        int number(String sql, Object... args) {
            return jdbc.queryForObject(sql, Integer.class, args);
        }

        @Override
        public void close() {
            if (kernel != null) kernel.destroy();
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }

        private static final class FixtureHandler implements JobHandler {
            @Override
            public String type() {
                return "FIXTURE";
            }

            @Override
            public Map<String, Object> parameterSchema() {
                return Map.of();
            }

            @Override
            public Set<JobHandler.Capability> capabilities() {
                return Set.of(JobHandler.Capability.RECONCILABLE);
            }

            @Override
            public void validate(Map<String, Object> parameters) {}

            @Override
            public JobResult execute(JobContext context) {
                return new JobResult(
                        JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true));
            }

            @Override
            public JobResult reconcile(JobContext context) {
                return new JobResult(
                        JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true));
            }
        }
    }
}
