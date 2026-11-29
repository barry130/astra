package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperationMapper;
import com.astral.checkin.browser.CheckinBrowserCredentials;
import com.astral.checkin.browser.CheckinBrowserFixture;
import com.astral.checkin.browser.CheckinBrowserLedger;
import com.astral.checkin.browser.CheckinBrowserRetentionExtension;
import com.astral.checkin.browser.CheckinBrowserSessionCandidate;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.common.util.SqlIdentifiers;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobResult;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.artifact.JobArtifactService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
@EnabledIfSystemProperty(named = "audit.chrome.executable", matches = ".+")
class CheckinBrowserJobHandlerPostgresTest {
    @TempDir
    Path profiles;

    @Test
    void apiReceiptChecksIdentityHeadersAndBusinessResponseAndDoesNotResubmitToday() throws Exception {
        try (Fixture fixture = new Fixture(profiles, true)) {
            JobContext context = fixture.context(false);
            JobResult result = fixture.handler.execute(context);
            assertEquals(JobResult.Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            assertEquals("browser-response", result.evidence().get("source"));
            assertEquals(1, fixture.remote.writes.get());
            assertEquals(
                    2,
                    fixture.remote.requests.stream()
                            .filter(value -> value.contains("/api/user/self"))
                            .count());
            fixture.complete(context, result);
            assertEquals(
                    "CONFIRMED_SUCCESS",
                    fixture.jdbc.queryForObject("SELECT state FROM checkin_operation", String.class));
            JobResult repeated = fixture.handler.execute(fixture.context(false));
            assertEquals(JobResult.Outcome.ALREADY_DONE, repeated.outcome(), fixture.control.lastError.toString());
            assertEquals(1, fixture.remote.writes.get());
        }
    }

    @Test
    void http200WithRejectedOrHtmlResponseNeverCountsAsSuccess() throws Exception {
        for (String reply : List.of("{\"success\":false}", "{\"success\":\"true\"}", "<html>login</html>")) {
            try (Fixture fixture = new Fixture(profiles, true)) {
                fixture.remote.apiReply = reply;
                if (reply.startsWith("<")) fixture.remote.apiMime = "text/html";
                JobResult result = fixture.handler.execute(fixture.context(false));
                assertEquals(JobResult.Outcome.UNKNOWN, result.outcome(), reply);
                assertEquals(1, fixture.remote.writes.get());
                assertEquals(0, fixture.count("checkin_daily_result"));
                assertEquals(
                        JobResult.Outcome.UNKNOWN,
                        fixture.handler.reconcile(fixture.context(true)).outcome());
                assertEquals(1, fixture.remote.writes.get());
            }
        }
    }

    @Test
    void responseModeRejectsWrongIdentityAndLostResponsesAreNeverReplayed() throws Exception {
        try (Fixture fixture = new Fixture(profiles, true)) {
            fixture.remote.apiSubject = "Bob";
            assertEquals(
                    JobResult.Outcome.AUTH_REQUIRED,
                    fixture.handler.execute(fixture.context(false)).outcome());
            assertEquals(0, fixture.remote.writes.get());
            fixture.remote.apiSubject = null;
            fixture.remote.loseWriteResponse = true;
            assertEquals(
                    JobResult.Outcome.UNKNOWN,
                    fixture.handler.execute(fixture.context(false)).outcome());
            fixture.remote.loseWriteResponse = false;
            assertEquals(
                    JobResult.Outcome.UNKNOWN,
                    fixture.handler.reconcile(fixture.context(true)).outcome());
            assertEquals(1, fixture.remote.writes.get());
        }
    }

    @Test
    void successfulResponseCannotBeAttributedToChangedIdentity() throws Exception {
        try (Fixture fixture = new Fixture(profiles, true)) {
            fixture.remote.apiSubjectAfterWrite = "Bob";
            JobResult result = fixture.handler.execute(fixture.context(false));
            assertEquals(JobResult.Outcome.UNKNOWN, result.outcome());
            assertEquals(1, fixture.remote.writes.get());
            assertEquals(0, fixture.count("checkin_daily_result"));
            assertEquals("UNKNOWN", fixture.jdbc.queryForObject("SELECT state FROM checkin_operation", String.class));
        }
    }

    @Test
    void realDomSuccessAtomicallyPersistsOperationDailyAndRotatedSession() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            JobContext context = fixture.context(false);
            JobResult result = fixture.handler.execute(context);
            assertEquals(JobResult.Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            assertEquals(1, fixture.remote.writes.get());
            assertEquals(
                    "CONFIRMED_SUCCESS",
                    fixture.jdbc.queryForObject("SELECT state FROM checkin_operation", String.class));
            assertEquals(1, fixture.count("checkin_browser_session_candidate"));
            assertEquals(1L, fixture.version());
            fixture.complete(context, result);
            assertEquals(2L, fixture.version());
            assertEquals(0, fixture.count("checkin_browser_session_candidate"));
            assertEquals(
                    "VERIFIED_SUCCESS",
                    fixture.jdbc.queryForObject("SELECT status FROM checkin_daily_result", String.class));
            assertFalse(fixture.jdbc
                    .queryForObject("SELECT cookie_jar_cipher FROM checkin_account WHERE id=2", String.class)
                    .contains("Alice"));
            assertTrue(fixture.control.stopped);
        }
    }

    @Test
    void alreadyDoneProvesRemoteDateAndSubjectWithoutSubmitting() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            fixture.remote.done.add("Alice");
            JobContext context = fixture.context(false);
            JobResult result = fixture.handler.execute(context);
            assertEquals(JobResult.Outcome.ALREADY_DONE, result.outcome(), fixture.control.lastError.toString());
            fixture.complete(context, result);
            assertEquals(0, fixture.remote.writes.get());
            assertEquals(
                    "VERIFIED_ALREADY_DONE",
                    fixture.jdbc.queryForObject("SELECT status FROM checkin_daily_result", String.class));
            assertEquals(0, fixture.count("checkin_operation"));
        }
    }

    @Test
    void unknownNeverResubmitsAndReadonlyReconcileConfirmsDurableOperation() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            fixture.remote.loseWriteResponse = true;
            JobResult unknown = fixture.handler.execute(fixture.context(false));
            assertEquals(JobResult.Outcome.UNKNOWN, unknown.outcome(), fixture.control.lastError.toString());
            assertEquals(1, fixture.remote.writes.get());
            assertEquals("UNKNOWN", fixture.jdbc.queryForObject("SELECT state FROM checkin_operation", String.class));
            assertEquals(
                    JobResult.Outcome.UNKNOWN,
                    fixture.handler.execute(fixture.context(false)).outcome());
            assertEquals(1, fixture.remote.writes.get());
            fixture.remote.loseWriteResponse = false;
            fixture.jdbc.update("UPDATE job_execution SET reconcile_epoch=1 WHERE id=4");
            JobContext reconcile = fixture.context(true);
            JobResult result = fixture.handler.reconcile(reconcile);
            assertEquals(JobResult.Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            fixture.complete(reconcile, result);
            assertEquals(1, fixture.remote.writes.get());
            assertEquals(0, fixture.control.pending.size());
            assertEquals(
                    "CONFIRMED_SUCCESS",
                    fixture.jdbc.queryForObject("SELECT state FROM checkin_operation", String.class));
        }
    }

    @Test
    void newerCredentialImportCannotBeOverwrittenByOldBrowserCompletion() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            JobContext context = fixture.context(false);
            JobResult result = fixture.handler.execute(context);
            assertEquals(JobResult.Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            String newer = fixture.vault.seal("checkin", 2, "cookie_jar_cipher", 9, "newer-manual-cookie");
            fixture.jdbc.update(
                    "UPDATE checkin_account SET credential_version=9,auth_generation=2,cookie_jar_cipher=? WHERE id=2",
                    newer);
            fixture.complete(context, result);
            assertEquals(9L, fixture.version());
            assertEquals(
                    newer,
                    fixture.jdbc.queryForObject(
                            "SELECT cookie_jar_cipher FROM checkin_account WHERE id=2", String.class));
        }
    }

    @Test
    void staleOwnerEpochCannotActivateCandidateEvenWithMatchingCredentialVersion() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            JobContext context = fixture.context(false);
            JobResult result = fixture.handler.execute(context);
            fixture.jdbc.update("UPDATE job_execution SET owner_epoch=2 WHERE id=4");
            assertThrows(RuntimeException.class, () -> fixture.complete(context, result));
            assertEquals(1L, fixture.version());
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void unknownAndLiveAttemptsProtectExpiredCandidateFromRetention() throws Exception {
        try (Fixture fixture = new Fixture(profiles)) {
            JobResult result = fixture.handler.execute(fixture.context(false));
            assertEquals(JobResult.Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            fixture.jdbc.update(
                    "UPDATE checkin_browser_session_candidate SET expires_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - INTERVAL '1 day'");
            fixture.jdbc.update("UPDATE job_execution SET state='UNKNOWN',has_pending_effects=TRUE WHERE id=4");
            var retention = new CheckinBrowserRetentionExtension(fixture.jdbc, fixture.manager);
            assertEquals(1, retention.cleanup(null, 10, false, () -> {}).protectedCount());
            fixture.jdbc.update("UPDATE job_execution SET state='SUCCEEDED',has_pending_effects=FALSE WHERE id=4");
            assertEquals(1, retention.cleanup(null, 10, false, () -> {}).protectedCount());
            fixture.jdbc.update("UPDATE job_attempt SET state='SUCCEEDED' WHERE id=5");
            assertEquals(1, retention.cleanup(null, 10, false, () -> {}).deleted());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "browser_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final DataSourceTransactionManager manager;
        final TransactionTemplate transaction;
        final CheckinBrowserFixture remote;
        final JobCredentialVault vault = new JobCredentialVault(
                "fixture", Map.of("fixture", Base64.getEncoder().encodeToString(new byte[32])));
        final CheckinBrowserJobHandler handler;
        final Control control = new Control();
        final String workflow;
        final LocalDate date;
        final boolean responseMode;

        Fixture(Path profiles) throws Exception {
            this(profiles, false);
        }

        Fixture(Path profiles, boolean responseMode) throws Exception {
            this.responseMode = responseMode;
            date = responseMode ? LocalDate.now(java.time.ZoneOffset.UTC) : LocalDate.of(2026, 11, 20);
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            manager = new DataSourceTransactionManager(source);
            transaction = new TransactionTemplate(manager);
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
                for (String file : List.of(
                        "V20261119001__job_checkin_tables.sql",
                        "V20261119002__job_checkin_constraints.sql",
                        "V20261120006__checkin_browser_sessions.sql"))
                    sql.execute(Files.readString(migration.resolve(file)));
            }
            remote = new CheckinBrowserFixture(date);
            workflow = responseMode ? CheckinBrowserFixture.responseWorkflow() : remote.workflow(1500);
            var config = new MybatisConfiguration();
            config.setEnvironment(new Environment("browser", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            AtomicLong ids = new AtomicLong(100);
            var global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            global.setMetaObjectHandler(new MetaObjectHandler() {
                public void insertFill(MetaObject meta) {
                    if (meta.hasSetter("id") && meta.getValue("id") == null) meta.setValue("id", ids.incrementAndGet());
                    if (meta.hasSetter("createTime") && meta.getValue("createTime") == null)
                        meta.setValue("createTime", now());
                }

                public void updateFill(MetaObject meta) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            config.addMapper(CheckinOperationMapper.class);
            config.addMapper(CheckinDailyResultMapper.class);
            config.addMapper(CheckinBrowserSessionCandidate.CandidateMapper.class);
            var sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            var credentials = new CheckinBrowserCredentials(
                    jdbc, vault, sqlSession.getMapper(CheckinBrowserSessionCandidate.CandidateMapper.class));
            var ledger = new CheckinBrowserLedger(
                    jdbc,
                    sqlSession.getMapper(CheckinOperationMapper.class),
                    sqlSession.getMapper(CheckinDailyResultMapper.class));
            PluginRegistry plugins = mock(PluginRegistry.class);
            when(plugins.isEnabled("checkin")).thenReturn(true);
            var proxies = new CheckinProxyService(jdbc, null, null, null, null, vault, plugins, manager);
            handler = new CheckinBrowserJobHandler(
                    remote.worker(profiles),
                    credentials,
                    ledger,
                    proxies,
                    new org.springframework.beans.factory.support.StaticListableBeanFactory(
                                    Map.of("artifacts", mock(JobArtifactService.class)))
                            .getBeanProvider(JobArtifactService.class));
            seed();
        }

        void seed() {
            transaction.executeWithoutResult(status -> {
                LocalDateTime now = now();
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time) VALUES(1,'browser','Browser',?,?,'BUTTON_REWARD','BROWSER','UTC','00:00',TRUE,1,?,?)",
                        remote.origin + "/",
                        JsonMapper.builder().build().writeValueAsString(List.of(remote.origin)),
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,input_schema_json,capabilities_json,content_hash,version,create_time,update_time) VALUES(6,1,1,'PUBLISHED','BROWSER',?,'{}','[]',?,1,?,?)",
                        workflow,
                        CheckinBrowserLedger.hash(workflow),
                        now,
                        now);
                jdbc.update("UPDATE checkin_site SET published_workflow_id=6 WHERE id=1");
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,version,create_time,update_time) VALUES(3,'account:2','Browser','checkin','CHECKIN_BROWSER','ACTIVE','{\"accountId\":\"2\"}','{}',1,?,?)",
                        now,
                        now);
                String jar = JsonMapper.builder()
                        .build()
                        .writeValueAsString(Map.of(
                                "origin",
                                remote.origin,
                                "cookies",
                                List.of(Map.of(
                                        "name",
                                        "sid",
                                        "value",
                                        "Alice",
                                        "domain",
                                        "fixture.example",
                                        "path",
                                        "/",
                                        "hostOnly",
                                        true,
                                        "secure",
                                        false,
                                        "httpOnly",
                                        true))));
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,cookie_jar_cipher,credential_version,session_generation,auth_generation,session_health,enabled,version,create_time,update_time) VALUES(2,1,'Browser','Alice',3,'COOKIE_IMPORT','BROWSER_COOKIE',?,1,1,1,'VALID',TRUE,1,?,?)",
                        vault.seal("checkin", 2, "cookie_jar_cipher", 1, jar),
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,deadline_at,business_date,state,definition_version,owner_epoch,create_time,update_time) VALUES(4,3,'browser-4','MANUAL','MANUAL',?,?,?,?,'RUNNING',1,1,?,?)",
                        now,
                        now,
                        now.plusHours(1),
                        date,
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO job_attempt(id,execution_id,attempt_no,kind,owner_id,owner_epoch,state,create_time,update_time) VALUES(5,4,1,'EXECUTE','browser-fixture',1,'RUNNING',?,?)",
                        now,
                        now);
            });
        }

        long version() {
            return jdbc.queryForObject("SELECT credential_version FROM checkin_account WHERE id=2", Long.class);
        }

        int count(String table) {
            return jdbc.queryForObject(
                    String.format("SELECT COUNT(*) FROM %s", SqlIdentifiers.requireSafe(table)), Integer.class);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        JobContext context(boolean reconcile) {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("definitionId", "3");
            snapshot.put("siteId", "1");
            snapshot.put("accountId", "2");
            snapshot.put("workflowVersionId", "6");
            snapshot.put("workflowContent", workflow);
            snapshot.put("contentHash", CheckinBrowserLedger.hash(workflow));
            snapshot.put("executorType", "BROWSER");
            snapshot.put("templateType", "BUTTON_REWARD");
            snapshot.put("baseUrl", remote.origin + "/");
            snapshot.put("allowedOrigins", List.of(remote.origin));
            snapshot.put("expectedSubject", "Alice");
            snapshot.put("businessDate", date.toString());
            snapshot.put(
                    "businessStartAt",
                    date.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toString());
            snapshot.put(
                    "businessEndAt",
                    date.plusDays(1)
                            .atStartOfDay(java.time.ZoneOffset.UTC)
                            .toInstant()
                            .toString());
            snapshot.put("credentialVersion", Long.toString(version()));
            snapshot.put("authGeneration", "1");
            snapshot.put("sessionGeneration", "1");
            snapshot.put("proxyGroupId", "");
            return new JobContext(
                    4, 5, 1, Instant.now().plusSeconds(50), Map.of("accountId", "2"), snapshot, reconcile, control);
        }

        void complete(JobContext context, JobResult result) {
            transaction.executeWithoutResult(status -> handler.persistResult(context, result));
        }

        @Override
        public void close() {
            remote.close();
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }

        final class Control implements JobContext.Control {
            final List<JobContext.PendingEffect> pending = new ArrayList<>();
            boolean stopped;
            Map<String, Object> lastError = Map.of();

            public void checkActive(JobContext context) {}

            public void beforeRead(JobContext context) {}

            public void reportStopped(JobContext context) {
                stopped = true;
            }

            public JobContext.Scope manage(JobContext context, AutoCloseable resource) {
                return () -> {};
            }

            public JobContext.EffectHandle prepareEffect(
                    JobContext context,
                    String step,
                    JobContext.EffectKind kind,
                    Map<String, Object> reference,
                    Consumer<JobContext.EffectHandle> callback) {
                var handle = new JobContext.EffectHandle(
                        UUID.randomUUID().toString(), context.executionId(), context.attemptId(), context.ownerEpoch());
                transaction.executeWithoutResult(status -> callback.accept(handle));
                pending.add(new JobContext.PendingEffect(handle, step, kind, reference));
                return handle;
            }

            public void markEffectSent(JobContext context, JobContext.EffectHandle handle, Runnable callback) {
                transaction.executeWithoutResult(status -> callback.run());
            }

            public void confirmEffect(
                    JobContext context,
                    JobContext.EffectHandle handle,
                    JobContext.EffectOutcome outcome,
                    Map<String, Object> evidence,
                    Runnable callback) {
                transaction.executeWithoutResult(status -> callback.run());
                if (outcome != JobContext.EffectOutcome.UNKNOWN)
                    pending.removeIf(effect -> effect.handle().effectId().equals(handle.effectId()));
            }

            public List<JobContext.PendingEffect> pendingEffects(JobContext context) {
                return List.copyOf(pending);
            }

            public void log(JobContext context, String event, String level, Map<String, Object> details) {
                if ("BROWSER_EXECUTION_ERROR".equals(event)) lastError = Map.copyOf(details);
            }
        }
    }
}
