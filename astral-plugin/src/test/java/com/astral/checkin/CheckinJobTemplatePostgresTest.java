package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.auth.security.PermissionChecker;
import com.astral.checkin.CheckinJobTemplateService.ApplyConflictException;
import com.astral.checkin.CheckinJobTemplateService.ApplyResult;
import com.astral.checkin.CheckinJobTemplateService.JobTemplateView;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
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
import jakarta.validation.ValidatorFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real-PostgreSQL regression for the site job template: save/view CAS roundtrip, preview KEEP semantics,
 * authoritative apply (including the MyBatis first-level-cache stale-version regression on definition save),
 * whole-batch conflict rollback, requestId replay dedup, and archived same-name trigger recreation.
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class CheckinJobTemplatePostgresTest {
    private Fixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new Fixture();
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    @Test
    void sharedCircuitReadsThePersistedSiteTemplate() {
        long siteId = fixture.site("circuit-policy");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        Map<String, Object> circuit = Map.of("failureThreshold", 7, "openSeconds", 90);
        fixture.jdbc.update(
                "UPDATE checkin_site SET default_job_template_json=? WHERE id=?",
                fixture.json.mapper().writeValueAsString(Map.of("policy", Map.of("circuit", circuit))),
                siteId);
        var owner = new CheckinOwnerPolicy(fixture.jdbc, null, null, null);
        assertThat(owner.circuitPolicy(
                        com.astral.job.api.JobCircuitScope.resource("checkin", "site:" + siteId), null, Map.of()))
                .isEqualTo(circuit);
    }

    @Test
    void saveRoundtripVersionConflictAndUnconfiguredPreviewRejection() {
        long siteId = fixture.site("demo-a");
        JobTemplateView initial = fixture.templates.view(siteId);
        assertThat(initial.siteVersion()).isEqualTo(1);
        assertThat(initial.priority()).isNull();
        assertThat(initial.triggers()).isEmpty();

        JobTemplateView saved = fixture.saveTemplate(siteId, 1, 5, "daily");
        assertThat(saved.siteVersion()).isEqualTo(2);
        assertThat(saved.priority()).isEqualTo(5);
        assertThat(saved.concurrencyPolicy()).isEqualTo("SERIAL");
        assertThat(saved.triggers()).singleElement().satisfies(trigger -> {
            assertThat(trigger.get("status")).isEqualTo("PAUSED");
            assertThat(trigger.get("misfirePolicy")).isEqualTo("SKIP");
            assertThat(trigger.get("expression")).isEqualTo("0 0 9 * * *");
        });

        assertThatThrownBy(() -> fixture.saveTemplate(siteId, 1, 6, "daily"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Check-in version conflict");

        long bare = fixture.site("demo-b");
        assertThatThrownBy(() -> fixture.templates.preview(1L, bare, Map.of("accountIds", List.of("1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Configure the site job template first");
    }

    @Test
    void applyCreatesTriggerWithAuthoritativeVersionAfterCacheWarmup() {
        long siteId = fixture.site("demo-c");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        long accountId = fixture.account(siteId, "acct-cache");
        long definitionId = fixture.definitionOf(accountId);

        ApplyResult result = fixture.transactions.execute(tx -> {
            // Warm the MyBatis first-level cache inside the apply transaction; the definition save must still
            // report the authoritative post-update version, not the cached row.
            fixture.jobDefinitions.get(definitionId);
            return fixture.templates.apply(
                    1L, siteId, fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-cache"));
        });
        assertThat(result.duplicate()).isFalse();
        assertThat(result.applied()).singleElement().satisfies(target -> {
            assertThat(target.newVersion()).isEqualTo(2);
            assertThat(target.appliedTriggers()).isEqualTo(1);
        });
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT version FROM job_definition WHERE id=?", Integer.class, definitionId))
                .isEqualTo(2);
        Map<String, Object> trigger = fixture.jdbc.queryForMap(
                "SELECT status,next_fire_at FROM job_trigger WHERE definition_id=?", definitionId);
        assertThat(trigger.get("status")).isEqualTo("PAUSED");
        assertThat(trigger.get("next_fire_at")).isNotNull();
    }

    @Test
    void keepSemanticsSkipUnchangedTargetWithoutVersionBump() {
        long siteId = fixture.site("demo-d");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        long accountId = fixture.account(siteId, "acct-keep");
        long definitionId = fixture.definitionOf(accountId);
        fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-keep-1"));

        var preview = fixture.templates.preview(1L, siteId, Map.of("accountIds", List.of(Long.toString(accountId))));
        assertThat(preview.targets()).singleElement().satisfies(target -> {
            assertThat(target.triggerChanges()).singleElement().satisfies(change -> {
                assertThat(change.action()).isEqualTo("KEEP");
                assertThat(change.triggerId()).isNotNull();
                assertThat(change.expectedVersion()).isNotNull();
            });
            assertThat(target.changed()).isFalse();
        });

        Map<String, Object> row =
                fixture.jdbc.queryForMap("SELECT id,version FROM job_trigger WHERE definition_id=?", definitionId);
        List<Map<String, Object>> frozen = List.of(Map.of(
                "triggerId", row.get("id").toString(), "expectedVersion", ((Number) row.get("version")).intValue()));
        ApplyResult again = fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 2, frozen, "tpl-keep-2"));
        assertThat(again.applied()).singleElement().satisfies(target -> {
            assertThat(target.newVersion()).isEqualTo(2);
            assertThat(target.appliedTriggers()).isZero();
        });
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT version FROM job_definition WHERE id=?", Integer.class, definitionId))
                .isEqualTo(2);
    }

    @Test
    void staleFrozenVersionConflictsRollBackTheWholeBatch() {
        long siteId = fixture.site("demo-e");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        long firstId = fixture.account(siteId, "acct-ok");
        long firstDefinition = fixture.definitionOf(firstId);
        long secondId = fixture.account(siteId, "acct-stale");
        long secondDefinition = fixture.definitionOf(secondId);

        Map<String, Object> command = new LinkedHashMap<>();
        command.put("expectedSiteVersion", 2);
        command.put(
                "targets",
                List.of(
                        fixture.target(firstId, firstDefinition, 1, List.of()),
                        fixture.target(secondId, secondDefinition, 999, List.of())));
        command.put("reason", "regression");
        command.put("requestId", "tpl-conflict");

        ApplyConflictException error =
                catchThrowableOfType(() -> fixture.templates.apply(1L, siteId, command), ApplyConflictException.class);
        assertThat(error.conflicts())
                .singleElement()
                .satisfies(conflict -> assertThat(conflict).containsEntry("field", "definitionVersion"));
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT version FROM job_definition WHERE id=?", Integer.class, firstDefinition))
                .isEqualTo(1);
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT count(*) FROM job_trigger WHERE definition_id=?", Integer.class, firstDefinition))
                .isZero();
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT count(*) FROM job_command_receipt WHERE request_id=?", Integer.class, "tpl-conflict"))
                .isZero();
    }

    @Test
    void missingDefinitionIsCollectedAsConflictNotThrownEarly() {
        long siteId = fixture.site("demo-h");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        long accountId = fixture.account(siteId, "acct-missing");
        Map<String, Object> command = fixture.command(siteId, accountId, 999_999L, 1, List.of(), "tpl-missing");
        ApplyConflictException error =
                catchThrowableOfType(() -> fixture.templates.apply(1L, siteId, command), ApplyConflictException.class);
        assertThat(error.conflicts())
                .singleElement()
                .satisfies(conflict -> assertThat(conflict)
                        .containsEntry("field", "definitionId")
                        .containsEntry("expected", "999999"));
    }

    @Test
    void requestIdReplaysStoredResultAndRejectsDivergentReuse() {
        long siteId = fixture.site("demo-f");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        long accountId = fixture.account(siteId, "acct-replay");
        long definitionId = fixture.definitionOf(accountId);
        Map<String, Object> command = fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-replay");
        ApplyResult first = fixture.templates.apply(1L, siteId, command);
        assertThat(first.duplicate()).isFalse();

        ApplyResult replay = fixture.templates.apply(1L, siteId, command);
        assertThat(replay.duplicate()).isTrue();
        assertThat(replay.applied()).hasSameSizeAs(first.applied());
        assertThat(replay.applied().getFirst().newVersion())
                .isEqualTo(first.applied().getFirst().newVersion());

        // reason is not part of the request hash: an identical snapshot replays even with a different reason.
        Map<String, Object> otherReason = new LinkedHashMap<>(command);
        otherReason.put("reason", "different intent");
        assertThat(fixture.templates.apply(1L, siteId, otherReason).duplicate()).isTrue();

        Map<String, Object> divergent = new LinkedHashMap<>(command);
        divergent.put("targets", List.of(fixture.target(accountId, definitionId, 2, List.of())));
        BusinessException conflict =
                catchThrowableOfType(() -> fixture.templates.apply(1L, siteId, divergent), BusinessException.class);
        assertThat(conflict.getErrorCode()).isEqualTo("JOB_REQUEST_ID_CONFLICT");
    }

    @Test
    void archivedSameNameTriggerIsRecreatedNotUpdated() {
        long siteId = fixture.site("demo-g");
        fixture.saveTemplate(siteId, 1, 5, "daily");
        long accountId = fixture.account(siteId, "acct-archive");
        long definitionId = fixture.definitionOf(accountId);
        fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-archive-1"));
        fixture.jdbc.update("UPDATE job_trigger SET status='ARCHIVED' WHERE definition_id=?", definitionId);

        var preview = fixture.templates.preview(1L, siteId, Map.of("accountIds", List.of(Long.toString(accountId))));
        assertThat(preview.targets().getFirst().triggerChanges())
                .singleElement()
                .satisfies(change -> assertThat(change.action()).isEqualTo("CREATE"));

        Object frozenRows = preview.targets().getFirst().before().get("triggers");
        assertThat(frozenRows).isInstanceOf(List.class);
        List<?> rowsFromPreview = (List<?>) frozenRows;
        assertThat(rowsFromPreview).hasSize(1);
        Map<?, ?> archived = (Map<?, ?>) rowsFromPreview.getFirst();
        assertThat(archived.get("status")).isEqualTo("ARCHIVED");
        List<Map<String, Object>> frozen = List.of(Map.of(
                "triggerId", archived.get("id").toString(),
                "expectedVersion", ((Number) archived.get("version")).intValue()));
        ApplyResult result = fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 2, frozen, "tpl-archive-2"));
        assertThat(result.applied().getFirst().appliedTriggers()).isEqualTo(1);
        List<Map<String, Object>> rows = fixture.jdbc.queryForList(
                "SELECT status FROM job_trigger WHERE definition_id=? AND name='daily'", definitionId);
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().filter(row -> "PAUSED".equals(row.get("status"))))
                .hasSize(1);
    }

    @Test
    void equalStartAtEndAtKeepWithoutScheduleChurn() {
        long siteId = fixture.site("demo-i");
        fixture.saveValidityTemplate(siteId, 1, "2027-01-01T00:00:00");
        long accountId = fixture.account(siteId, "acct-validity");
        long definitionId = fixture.definitionOf(accountId);
        fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-validity-1"));

        Map<String, Object> row = fixture.jdbc.queryForMap(
                "SELECT id,version,schedule_version,next_fire_at FROM job_trigger WHERE definition_id=?", definitionId);
        int scheduleVersion = ((Number) row.get("schedule_version")).intValue();
        Object nextFireAt = row.get("next_fire_at");

        var preview = fixture.templates.preview(1L, siteId, Map.of("accountIds", List.of(Long.toString(accountId))));
        assertThat(preview.targets().getFirst().triggerChanges())
                .singleElement()
                .satisfies(change -> assertThat(change.action()).isEqualTo("KEEP"));
        assertThat(preview.targets().getFirst().changed()).isFalse();

        List<Map<String, Object>> frozen = List.of(Map.of(
                "triggerId", row.get("id").toString(), "expectedVersion", ((Number) row.get("version")).intValue()));
        ApplyResult again = fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 2, frozen, "tpl-validity-2"));
        assertThat(again.applied().getFirst().appliedTriggers()).isZero();

        Map<String, Object> after = fixture.jdbc.queryForMap(
                "SELECT schedule_version,next_fire_at FROM job_trigger WHERE definition_id=?", definitionId);
        assertThat(after.get("schedule_version")).isEqualTo(scheduleVersion);
        assertThat(after.get("next_fire_at")).isEqualTo(nextFireAt);

        // a changed window must surface as REPLACE, proving the comparison is real rather than always-KEEP.
        fixture.saveValidityTemplate(siteId, 2, "2027-06-01T00:00:00");
        var replaced = fixture.templates.preview(1L, siteId, Map.of("accountIds", List.of(Long.toString(accountId))));
        assertThat(replaced.targets().getFirst().triggerChanges())
                .singleElement()
                .satisfies(change -> assertThat(change.action()).isEqualTo("REPLACE"));
        assertThat(replaced.targets().getFirst().changed()).isTrue();
    }

    @Test
    void offsetTimestampsCompareByInstantAndNormalizeBeforeScheduling() {
        long siteId = fixture.site("demo-offset");
        var initial = fixture.saveValidityTemplate(siteId, 1, "2027-01-01T08:00:00+08:00");
        assertThat(initial.triggers().getFirst().get("endAt")).isEqualTo("2027-01-01T00:00:00Z");
        long accountId = fixture.account(siteId, "acct-offset");
        long definitionId = fixture.definitionOf(accountId);
        fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-offset-1"));
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT end_at FROM job_trigger WHERE definition_id=?", LocalDateTime.class, definitionId))
                .isEqualTo(LocalDateTime.of(2027, 1, 1, 0, 0));
        fixture.saveValidityTemplate(siteId, 2, "2026-12-31T19:00:00-05:00");
        var preview = fixture.templates.preview(1L, siteId, Map.of("accountIds", List.of(Long.toString(accountId))));
        assertThat(preview.targets().getFirst().triggerChanges())
                .singleElement()
                .satisfies(change -> assertThat(change.action()).isEqualTo("KEEP"));
        assertThat(preview.targets().getFirst().changed()).isFalse();
        // Its local clock is later than the UTC start, but the instant is seven hours earlier.
        assertThatThrownBy(() -> fixture.saveValidityTemplate(siteId, 3, "2026-01-01T01:00:00+08:00"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid trigger validity interval");
        assertThat(fixture.templates.view(siteId).siteVersion()).isEqualTo(3);
    }

    @Test
    void implicitFixedRateAnchorIsKeptOnRepeatAndIntervalEdit() {
        long siteId = fixture.site("demo-rate");
        Map<String, Object> trigger = new LinkedHashMap<>(Map.of(
                "name", "rate", "type", "FIXED_RATE", "intervalSeconds", 60, "status", "ACTIVE", "timezone", "UTC"));
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("expectedSiteVersion", 1);
        template.put("priority", null);
        template.put("maxParallel", null);
        template.put("concurrencyPolicy", null);
        template.put("policy", null);
        template.put("triggers", List.of(trigger));
        fixture.templates.save(1L, siteId, template);
        long accountId = fixture.account(siteId, "acct-rate");
        long definitionId = fixture.definitionOf(accountId);
        fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 1, List.of(), "tpl-rate-1"));
        Map<String, Object> before = fixture.jdbc.queryForMap(
                "SELECT id,version,anchor_at,schedule_version,next_fire_at FROM job_trigger WHERE definition_id=?",
                definitionId);
        var preview = fixture.templates.preview(1L, siteId, Map.of("accountIds", List.of(Long.toString(accountId))));
        assertThat(preview.targets().getFirst().changed()).isFalse();
        List<Map<String, Object>> frozen = List.of(Map.of(
                "triggerId",
                before.get("id").toString(),
                "expectedVersion",
                ((Number) before.get("version")).intValue()));
        var repeat = fixture.templates.apply(
                1L, siteId, fixture.command(siteId, accountId, definitionId, 1, frozen, "tpl-rate-2"));
        assertThat(repeat.applied().getFirst().appliedTriggers()).isZero();
        assertThat(fixture.jdbc.queryForMap(
                        "SELECT id,version,anchor_at,schedule_version,next_fire_at FROM job_trigger WHERE definition_id=?",
                        definitionId))
                .isEqualTo(before);
        trigger.put("intervalSeconds", 120);
        template.put("expectedSiteVersion", 2);
        fixture.templates.save(1L, siteId, template);
        var edit = fixture.command(siteId, accountId, definitionId, 1, frozen, "tpl-rate-3");
        edit.put("expectedSiteVersion", 3);
        fixture.templates.apply(1L, siteId, edit);
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT anchor_at FROM job_trigger WHERE definition_id=?",
                        java.sql.Timestamp.class,
                        definitionId))
                .isEqualTo(before.get("anchor_at"));
        assertThat(fixture.jdbc.queryForObject(
                        "SELECT interval_seconds FROM job_trigger WHERE definition_id=?", Integer.class, definitionId))
                .isEqualTo(120);
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_tpl_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        private final JsonBridge json = new JsonBridge();
        private final DataSourceTransactionManager manager;
        private final TransactionTemplate transactions;
        private final CheckinSiteMapper sites;
        private final CheckinAccountMapper accounts;
        private final JobDefinitionService jobDefinitions;
        private final CheckinJobTemplateService templates;

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                manager = new DataSourceTransactionManager(source);
                transactions = new TransactionTemplate(manager);
                transactions.executeWithoutResult(tx -> {
                    for (String script : List.of(
                            "V20261119001__job_checkin_tables.sql", "V20261119002__job_checkin_constraints.sql")) {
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
                                    script)));
                        } catch (IOException missing) {
                            throw new IllegalStateException("Required migration fixture cannot be read", missing);
                        }
                    }
                    jdbc.execute(
                            "CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128),config_value TEXT)");
                });
                var configuration = new MybatisConfiguration();
                configuration.setEnvironment(
                        new Environment("checkin-job-template", new SpringManagedTransactionFactory(), source));
                configuration.setMapUnderscoreToCamelCase(true);
                var ids = new AtomicLong(1_000_000);
                GlobalConfigUtils.setGlobalConfig(
                        configuration,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(org.apache.ibatis.reflection.MetaObject row) {
                                        LocalDateTime now = jdbc.queryForObject(
                                                "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                                        if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                        if (row.hasSetter("createTime")) row.setValue("createTime", now);
                                        if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                                    }

                                    @Override
                                    public void updateFill(org.apache.ibatis.reflection.MetaObject row) {
                                        /* Explicit operations SQL assigns database UTC time. */
                                    }
                                }));
                configuration.addMapper(CheckinSiteMapper.class);
                configuration.addMapper(CheckinAccountMapper.class);
                configuration.addMapper(JobDefinitionMapper.class);
                configuration.addMapper(JobTriggerMapper.class);
                configuration.addMapper(JobCalendarMapper.class);
                configuration.addMapper(JobCalendarDateMapper.class);
                configuration.addMapper(JobDependencySubscriptionMapper.class);
                configuration.addMapper(JobCommandReceiptMapper.class);
                configuration.addMapper(JobAuditEventMapper.class);
                configuration.addMapper(SysConfigMapper.class);
                SqlSessionTemplate session =
                        new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
                sites = session.getMapper(CheckinSiteMapper.class);
                accounts = session.getMapper(CheckinAccountMapper.class);
                PluginRegistry plugins = mock(PluginRegistry.class);
                when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
                PermissionChecker permissionChecker = mock(PermissionChecker.class);
                JobHandlerRegistry registry = new JobHandlerRegistry(List.of(new TestHandler()));
                CheckinOwnerPolicy owner = new CheckinOwnerPolicy(jdbc, plugins, registry, permissionChecker);
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, json.mapper(), validation.getValidator());
                var settings = new JobSettingsService(
                        jdbc, session.getMapper(SysConfigMapper.class), json.mapper(), audit, manager);
                jobDefinitions = new JobDefinitionService(
                        jdbc,
                        manager,
                        session.getMapper(JobDefinitionMapper.class),
                        registry,
                        List.of(owner),
                        json.mapper(),
                        validation.getValidator(),
                        audit,
                        settings);
                var schedules = new JobScheduleService(
                        jdbc,
                        manager,
                        session.getMapper(JobTriggerMapper.class),
                        session.getMapper(JobCalendarMapper.class),
                        session.getMapper(JobCalendarDateMapper.class),
                        session.getMapper(JobDependencySubscriptionMapper.class),
                        jobDefinitions,
                        audit,
                        settings,
                        json.mapper(),
                        validation.getValidator());
                templates = new CheckinJobTemplateService(
                        sites,
                        accounts,
                        jdbc,
                        manager,
                        jobDefinitions,
                        schedules,
                        session.getMapper(JobCommandReceiptMapper.class),
                        audit,
                        settings,
                        json.mapper());
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        long site(String code) {
            CheckinSite site = new CheckinSite();
            site.setSiteCode(code);
            site.setName(code);
            site.setBaseUrl("https://site.example.com/");
            site.setAllowedOriginsJson("[]");
            site.setTemplateType("SIMPLE");
            site.setExecutorType("HTTP");
            site.setBusinessTimezone("UTC");
            site.setDayResetAt("00:00");
            site.setEnabled(true);
            sites.insert(site);
            return site.getId();
        }

        long account(long siteId, String label) {
            return transactions.execute(status -> {
                CheckinAccount account = new CheckinAccount();
                account.setSiteId(siteId);
                account.setLabel(label);
                account.setAuthType("DEVICE_CODE");
                account.setSiteAdapterType("FIXTURE");
                account.setEnabled(true);
                accounts.insert(account);
                JobDefinition definition = jobDefinitions.createOwnedDraft(
                        CheckinPlugin.ID,
                        "account:" + account.getId(),
                        label,
                        "CHECKIN",
                        Map.of("accountId", Long.toString(account.getId()), "workflowSelection", "FOLLOW_PUBLISHED"),
                        1L);
                jdbc.update(
                        "UPDATE checkin_account SET job_definition_id=? WHERE id=?",
                        definition.getId(),
                        account.getId());
                return account.getId();
            });
        }

        long definitionOf(long accountId) {
            return jdbc.queryForObject(
                    "SELECT job_definition_id FROM checkin_account WHERE id=?", Long.class, accountId);
        }

        JobTemplateView saveTemplate(long siteId, int expectedVersion, Integer priority, String triggerName) {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("expectedSiteVersion", expectedVersion);
            input.put("priority", priority);
            input.put("maxParallel", 4);
            input.put("concurrencyPolicy", "SERIAL");
            input.put("policy", null);
            List<Map<String, Object>> triggers = new ArrayList<>();
            if (triggerName != null) {
                Map<String, Object> trigger = new LinkedHashMap<>();
                trigger.put("name", triggerName);
                trigger.put("type", "CRON");
                trigger.put("expression", "0 0 9 * * *");
                trigger.put("timezone", "UTC");
                triggers.add(trigger);
            }
            input.put("triggers", triggers);
            return templates.save(1L, siteId, input);
        }

        JobTemplateView saveValidityTemplate(long siteId, int expectedVersion, String endAt) {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("expectedSiteVersion", expectedVersion);
            input.put("priority", 5);
            input.put("maxParallel", 4);
            input.put("concurrencyPolicy", "SERIAL");
            input.put("policy", null);
            Map<String, Object> trigger = new LinkedHashMap<>();
            trigger.put("name", "windowed");
            trigger.put("type", "CRON");
            trigger.put("expression", "0 0 9 * * *");
            trigger.put("timezone", "UTC");
            trigger.put("startAt", "2026-01-01T00:00:00");
            trigger.put("endAt", endAt);
            input.put("triggers", List.of(trigger));
            return templates.save(1L, siteId, input);
        }

        Map<String, Object> command(
                long siteId,
                long accountId,
                long definitionId,
                int definitionVersion,
                List<Map<String, Object>> triggers,
                String requestId) {
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("expectedSiteVersion", 2);
            command.put("targets", List.of(target(accountId, definitionId, definitionVersion, triggers)));
            command.put("reason", "regression");
            command.put("requestId", requestId);
            return command;
        }

        Map<String, Object> target(long accountId, long definitionId, int version, List<Map<String, Object>> triggers) {
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("accountId", Long.toString(accountId));
            target.put("definitionId", Long.toString(definitionId));
            target.put("expectedVersion", version);
            target.put("triggers", triggers);
            return target;
        }

        @Override
        public void close() {
            validation.close();
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }

    /** Minimal mapper holder so the shared JsonMapper instance is created once per fixture. */
    private static final class JsonBridge {
        private final tools.jackson.databind.json.JsonMapper mapper =
                tools.jackson.databind.json.JsonMapper.builder().build();

        tools.jackson.databind.json.JsonMapper mapper() {
            return mapper;
        }
    }

    private static final class TestHandler implements JobHandler {
        @Override
        public String type() {
            return "CHECKIN";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return Map.of("type", "object");
        }

        @Override
        public Set<Capability> capabilities() {
            return Set.of(Capability.HTTP, Capability.RECONCILABLE);
        }

        @Override
        public void validate(Map<String, Object> parameters) {
            if (!parameters.containsKey("accountId")) throw new IllegalArgumentException("accountId required");
        }

        @Override
        public JobResult execute(com.astral.job.api.JobContext context) {
            return new JobResult(JobResult.Outcome.BLOCKED, "FIXTURE", "TEST", null, Map.of(), Map.of());
        }

        @Override
        public JobResult reconcile(com.astral.job.api.JobContext context) {
            return new JobResult(JobResult.Outcome.UNKNOWN, "FIXTURE", "TEST", null, Map.of(), Map.of());
        }
    }
}
