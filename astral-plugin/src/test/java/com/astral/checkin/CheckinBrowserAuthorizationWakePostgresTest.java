package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.auth.security.PermissionChecker;
import com.astral.checkin.CheckinDtos.CookieImport;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttemptMapper;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.checkin.CheckinService.CredentialVault;
import com.astral.checkin.CheckinService.DeviceProviderCapability;
import com.astral.checkin.CheckinService.SiteSessionVerifier;
import com.astral.checkin.browser.CheckinBrowserAuthorizer;
import com.astral.checkin.browser.CheckinBrowserFixture;
import com.astral.checkin.browser.CheckinBrowserLedger;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.common.util.SqlIdentifiers;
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
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobResult;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.audit.JobAuditService;
import com.astral.job.circuit.JobCircuitService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.delivery.JobAlertService;
import com.astral.job.execution.JobAuthorizationWakeService;
import com.astral.job.execution.JobExecutionKernel;
import com.astral.job.schedule.JobScheduleService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL and real owned Chrome: a browser cookie import probes the local fixture site,
 * verifies, commits the {@code checkinAuthorizationCompleted} outbox row in the activation
 * transaction, and the durable event wakes a WAITING_AUTH execution through the real checkin owner
 * gate. The execution is frozen after the import, mirroring an execution that waits for a usable
 * credential: the wake gate re-validates the live credential snapshot, so a post-wait re-import can
 * never revive it (that stays covered by the kernel-side stale-generation regressions).
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
@EnabledIfSystemProperty(named = "audit.chrome.executable", matches = ".+")
class CheckinBrowserAuthorizationWakePostgresTest {

    @TempDir
    Path profiles;

    @Test
    void apiIdentityCookieImportVerifiesWithoutInvokingTheRewardOperation() throws Exception {
        try (Fixture fixture = new Fixture(profiles, true)) {
            var attempt = fixture.checkins.importCandidate(
                    2, 7002, new CookieImport(fixture.remote.origin, "sid=Alice", null));
            assertEquals("VERIFIED", attempt.state());
            assertEquals(2L, fixture.number("SELECT credential_version FROM checkin_account WHERE id=2"));
            assertEquals(0, fixture.remote.writes.get());
            assertTrue(fixture.remote.requests.stream().anyMatch(request -> request.contains("/api/user/self")));
            assertTrue(fixture.remote.requests.stream().noneMatch(request -> request.contains("/api/user/sign_in")));
        }
    }

    @Test
    void browserImportVerifiesCommitsOutboxAndTheDurableEventWakesTheWaitingExecution() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            var attempt = fixture.checkins.importCandidate(
                    2, 7002, new CookieImport(fixture.remote.origin, "sid=Alice", null));
            assertEquals("VERIFIED", attempt.state());
            assertEquals(2L, fixture.number("SELECT credential_version FROM checkin_account WHERE id=2"));
            assertEquals(2L, fixture.number("SELECT session_generation FROM checkin_account WHERE id=2"));
            assertEquals("VERIFIED", fixture.text("SELECT state FROM checkin_auth_attempt WHERE account_id=2"));

            assertEquals(
                    1,
                    fixture.number("SELECT COUNT(*) FROM job_outbox WHERE event_type='checkinAuthorizationCompleted'"));
            String eventId =
                    fixture.text("SELECT event_id FROM job_outbox WHERE event_type='checkinAuthorizationCompleted'");
            String payloadJson = fixture.text(
                    "SELECT payload_json::text FROM job_outbox WHERE event_type='checkinAuthorizationCompleted'");
            Map<String, Object> payload =
                    fixture.serde.readValue(payloadJson, new TypeReference<Map<String, Object>>() {});
            assertEquals("1", payload.get("siteId"));
            assertEquals("2", payload.get("accountId"));
            assertEquals("Alice", payload.get("subject"));
            assertEquals("VERIFIED", payload.get("result"));
            assertEquals("2", payload.get("credentialVersion"));
            assertEquals(
                    LocalDate.now(ZoneOffset.UTC).toString(),
                    payload.get("businessDate").toString());

            var receipt = fixture.kernel.enqueue(
                    3, new JobExecutionKernel.ManualRequest("browser-wake-1", 1, Map.of(), Map.of(), null));
            long execution = Long.parseLong(receipt.executionId());
            var lease = fixture.kernel
                    .claim("browser-wake-worker")
                    .orElseThrow(() -> new AssertionError(fixture.jdbc.queryForMap(
                            "SELECT state,reason_code FROM job_execution WHERE id=?", execution)));
            assertEquals(execution, lease.executionId());
            fixture.kernel.complete(
                    lease,
                    new JobResult(
                            JobResult.Outcome.AUTH_REQUIRED,
                            "CHECKIN_COOKIES_REQUIRED",
                            null,
                            null,
                            Map.of(),
                            Map.of()));
            assertEquals("WAITING_AUTH", fixture.text("SELECT state FROM job_execution WHERE id=?", execution));
            assertEquals(
                    "CHECKIN:1:2:" + payload.get("businessDate"),
                    fixture.text("SELECT business_key FROM job_execution WHERE id=?", execution));
            int version = fixture.number("SELECT version FROM job_execution WHERE id=?", execution);

            assertEquals(1, fixture.wakes.wake(eventId));
            assertEquals("READY", fixture.text("SELECT state FROM job_execution WHERE id=?", execution));
            assertEquals(version + 1, fixture.number("SELECT version FROM job_execution WHERE id=?", execution));
            assertEquals(
                    1L,
                    fixture.number(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='AUTH_WAKE'",
                            execution));
            assertTrue(fixture.text(
                            "SELECT detail_json FROM job_run_log WHERE execution_id=? AND event_code='AUTH_WAKE'",
                            execution)
                    .contains(eventId));

            assertEquals(0, fixture.wakes.wake(eventId));
            assertEquals("READY", fixture.text("SELECT state FROM job_execution WHERE id=?", execution));
            assertEquals(version + 1, fixture.number("SELECT version FROM job_execution WHERE id=?", execution));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = SqlIdentifiers.requireSafe(
                "browser_wake_" + UUID.randomUUID().toString().replace("-", ""));
        final JdbcTemplate admin;
        final JdbcTemplate jdbc;
        final TransactionTemplate transaction;
        final CheckinBrowserFixture remote;
        final JsonMapper serde = JsonMapper.builder().build();
        final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        final JobExecutionKernel kernel;
        final JobAuthorizationWakeService wakes;
        final CheckinService checkins;

        Fixture(Path profileRoot) throws Exception {
            this(profileRoot, false);
        }

        Fixture(Path profileRoot, boolean responseMode) throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                jdbc.execute("CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code VARCHAR(64));CREATE TABLE"
                        + " sys_dict_data(id BIGINT PRIMARY KEY,dict_type_id BIGINT,dict_value"
                        + " VARCHAR(64),dict_label VARCHAR(128),dict_sort INT,status INT);CREATE TABLE"
                        + " sequence_segment(id BIGSERIAL,biz_key VARCHAR(128) UNIQUE,min_value"
                        + " BIGINT,max_value BIGINT,current_max_value BIGINT,step INT,version INT,update_time"
                        + " TIMESTAMP)");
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
                    connection.setAutoCommit(false);
                    for (String file : List.of(
                            "V20261119001__job_checkin_tables.sql",
                            "V20261119002__job_checkin_constraints.sql",
                            "V20261120004__job_circuit_ownership.sql",
                            "V20261120006__checkin_browser_sessions.sql")) {
                        sql.execute(Files.readString(migration.resolve(file)));
                    }
                    connection.commit();
                }
                jdbc.execute("""
                        CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128) UNIQUE NOT NULL,
                        config_name VARCHAR(128) NOT NULL,config_value TEXT,config_type INTEGER,description VARCHAR(256),
                        create_time TIMESTAMP,update_time TIMESTAMP)
                        """);
                remote = new CheckinBrowserFixture(LocalDate.now(ZoneOffset.UTC), profileRoot.resolve("tls"));
                String workflow = responseMode ? CheckinBrowserFixture.responseWorkflow() : remote.workflow(1500);
                var config = new MybatisConfiguration();
                config.setEnvironment(new Environment("browser-wake", new SpringManagedTransactionFactory(), source));
                config.setMapUnderscoreToCamelCase(true);
                AtomicLong ids = new AtomicLong(100);
                var global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
                global.setMetaObjectHandler(new MetaObjectHandler() {
                    @Override
                    public void insertFill(MetaObject row) {
                        LocalDateTime now =
                                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                        if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                        if (row.hasSetter("createTime")) row.setValue("createTime", now);
                        if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                    }

                    @Override
                    public void updateFill(MetaObject row) {}
                });
                GlobalConfigUtils.setGlobalConfig(config, global);
                config.addMapper(CheckinSiteMapper.class);
                config.addMapper(CheckinAccountMapper.class);
                config.addMapper(CheckinProviderMapper.class);
                config.addMapper(CheckinAuthAttemptMapper.class);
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
                var manager = new DataSourceTransactionManager(source);
                transaction = new TransactionTemplate(manager);
                PluginRegistry plugins = mock(PluginRegistry.class);
                when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
                JobCredentialVault vault = new JobCredentialVault(
                        "fixture", Map.of("fixture", Base64.getEncoder().encodeToString(new byte[32])));
                var proxies = new CheckinProxyService(jdbc, null, null, null, null, vault, plugins, manager);
                var authorizer = new CheckinBrowserAuthorizer(remote.worker(profileRoot), proxies, jdbc);
                var httpHandler = mock(com.astral.job.api.JobHandler.class);
                when(httpHandler.type()).thenReturn("CHECKIN");
                var registry = new JobHandlerRegistry(List.of(new BrowserStubHandler(), httpHandler));
                JobOwnerPolicy owner = new CheckinOwnerPolicy(jdbc, plugins, registry, mock(PermissionChecker.class));
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, serde, validation.getValidator());
                var settings =
                        new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), serde, audit, manager);
                var definitionService = new JobDefinitionService(
                        jdbc,
                        manager,
                        session.getMapper(JobDefinitionMapper.class),
                        registry,
                        List.of(owner),
                        serde,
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
                        definitionService,
                        audit,
                        settings,
                        serde,
                        validation.getValidator());
                var circuits = new JobCircuitService(
                        jdbc,
                        session.getMapper(JobCircuitMapper.class),
                        session.getMapper(JobResourceMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        settings,
                        serde);
                var alerts = new JobAlertService(
                        jdbc,
                        session.getMapper(JobAlertBucketMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        serde,
                        manager);
                kernel = new JobExecutionKernel(
                        jdbc,
                        manager,
                        serde,
                        registry,
                        List.of(owner),
                        session.getMapper(JobDefinitionMapper.class),
                        session.getMapper(JobExecutionMapper.class),
                        session.getMapper(JobDedupMapper.class),
                        session.getMapper(JobAttemptMapper.class),
                        session.getMapper(JobPermitMapper.class),
                        session.getMapper(JobRunLogMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        settings,
                        schedules,
                        circuits,
                        alerts);
                wakes = new JobAuthorizationWakeService(
                        jdbc, serde, kernel, List.of(new CheckinAuthorizationWakePolicy()));
                StaticListableBeanFactory beans = new StaticListableBeanFactory();
                beans.addBean("testVault", (CredentialVault)
                        (namespace, owner2, field, revision, plaintext) -> "v1|" + plaintext);
                checkins = new CheckinService(
                        plugins,
                        session.getMapper(CheckinSiteMapper.class),
                        session.getMapper(CheckinAccountMapper.class),
                        session.getMapper(CheckinProviderMapper.class),
                        session.getMapper(CheckinAuthAttemptMapper.class),
                        jdbc,
                        manager,
                        beans.getBeanProvider(CredentialVault.class),
                        beans.getBeanProvider(SiteSessionVerifier.class),
                        beans.getBeanProvider(DeviceProviderCapability.class),
                        beans.getBeanProvider(com.astral.checkin.CheckinHttpTransport.class),
                        proxies,
                        session.getMapper(JobAuditEventMapper.class),
                        session.getMapper(JobResourceMapper.class),
                        definitionService,
                        session.getMapper(JobOutboxMapper.class));
                DefaultListableBeanFactory spring = new DefaultListableBeanFactory();
                spring.registerSingleton("checkinBrowserAuthorizer", authorizer);
                AutowiredAnnotationBeanPostProcessor injection = new AutowiredAnnotationBeanPostProcessor();
                injection.setBeanFactory(spring);
                spring.addBeanPostProcessor(injection);
                spring.autowireBean(checkins);
                seed(workflow);
            } catch (Exception | AssertionError failure) {
                close();
                throw failure;
            }
        }

        void seed(String workflow) {
            transaction.executeWithoutResult(status -> {
                LocalDateTime now =
                        jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,"
                                + "executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time)"
                                + " VALUES(1,'wake','Wake',?,?,'BUTTON_REWARD','BROWSER','UTC','00:00',TRUE,1,?,?)",
                        remote.origin + "/",
                        serde.writeValueAsString(List.of(remote.origin)),
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,"
                                + "input_schema_json,capabilities_json,content_hash,version,create_time,update_time)"
                                + " VALUES(6,1,1,'PUBLISHED','BROWSER',?,'{}','[]',?,1,?,?)",
                        workflow,
                        CheckinBrowserLedger.hash(workflow),
                        now,
                        now);
                jdbc.update("UPDATE checkin_site SET published_workflow_id=6 WHERE id=1");
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,"
                                + "policy_json,version,create_time,update_time)"
                                + " VALUES(3,'account:2','Wake','checkin','CHECKIN_BROWSER','ACTIVE',"
                                + "'{\"accountId\":\"2\"}','{}',1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,"
                                + "site_adapter_type,cookie_jar_cipher,credential_version,session_generation,"
                                + "auth_generation,session_health,enabled,version,create_time,update_time)"
                                + " VALUES(2,1,'Wake','Alice',3,'COOKIE_IMPORT','BROWSER_COOKIE',NULL,1,1,1,'VALID',TRUE,1,?,?)",
                        now,
                        now);
                long resourceId = 10;
                for (String resourceKey : List.of(
                        "checkin:account:2", "checkin:site:1", "origin:" + CheckinBrowserLedger.hash(remote.origin))) {
                    jdbc.update(
                            "INSERT INTO job_resource(id,resource_key,kind,max_concurrent,enabled,version,"
                                    + "create_time,update_time) VALUES(?,?,'ACCOUNT',1,TRUE,1,?,?)",
                            resourceId++,
                            resourceKey,
                            now,
                            now);
                }
            });
        }

        String text(String sql, Object... args) {
            return jdbc.queryForObject(sql, String.class, args);
        }

        int number(String sql, Object... args) {
            return jdbc.queryForObject(sql, Integer.class, args);
        }

        @Override
        public void close() {
            if (remote != null) remote.close();
            if (kernel != null) kernel.destroy();
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }

    private static final class BrowserStubHandler implements JobHandler {
        @Override
        public String type() {
            return "CHECKIN_BROWSER";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return Map.of();
        }

        @Override
        public Set<JobHandler.Capability> capabilities() {
            return Set.of();
        }

        @Override
        public void validate(Map<String, Object> parameters) {}

        @Override
        public com.astral.job.api.JobResult execute(com.astral.job.api.JobContext context) {
            throw new UnsupportedOperationException("The wake vertical never executes the browser handler");
        }

        @Override
        public com.astral.job.api.JobResult reconcile(com.astral.job.api.JobContext context) {
            throw new UnsupportedOperationException("The wake vertical never reconciles the browser handler");
        }
    }
}
