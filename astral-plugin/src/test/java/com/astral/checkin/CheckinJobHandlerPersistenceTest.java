package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperationMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobResult;
import com.astral.job.api.JobResult.Outcome;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
class CheckinJobHandlerPersistenceTest {
    private static final String CONTENT =
            "{\"schemaVersion\":1,\"identity\":{\"path\":\"/profile/me\",\"subjectPointer\":\"/subject\"},\"today\":{\"path\":\"/today\",\"subjectPointer\":\"/subject\",\"datePointer\":\"/date\",\"donePointer\":\"/done\"},\"steps\":[{\"id\":\"submit\",\"name\":\"Submit\",\"type\":\"REQUEST\",\"timeoutMs\":1000,\"effect\":\"NON_IDEMPOTENT_WRITE\",\"onFailure\":\"ABORT\",\"method\":\"POST\",\"url\":\"/checkin\",\"role\":\"ACTION\",\"resultPointer\":\"/ok\",\"resultValue\":true}]}";

    @Test
    void bearerAlreadyDonePersistsVerifiedStatusAndDoesNotExtendExpiryOnDuplicate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            JobContext context = fixture.context();
            JobResult result = fixture.handler.execute(context);
            assertEquals(Outcome.ALREADY_DONE, result.outcome());
            assertTrue(fixture.authorizationHeaders.stream().allMatch(value -> "Bearer TOKEN".equals(value)));
            fixture.handler.persistResult(context, result);
            LocalDateTime firstExpiry = fixture.jdbc.queryForObject(
                    "SELECT expires_at FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                    LocalDateTime.class,
                    fixture.date);
            assertEquals(
                    "VERIFIED_ALREADY_DONE",
                    fixture.jdbc.queryForObject(
                            "SELECT status FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            String.class,
                            fixture.date));
            assertNullReward(fixture);
            fixture.handler.persistResult(context, result);
            assertEquals(
                    1,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            Integer.class,
                            fixture.date));
            assertEquals(
                    firstExpiry,
                    fixture.jdbc.queryForObject(
                            "SELECT expires_at FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            LocalDateTime.class,
                            fixture.date));
        }
    }

    private static void assertNullReward(Fixture fixture) {
        assertNull(fixture.jdbc.queryForObject(
                "SELECT reward_summary_json FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                String.class,
                fixture.date));
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = "handler_" + UUID.randomUUID().toString().replace("-", "");
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final AtomicLong ids = new AtomicLong(100);
        private final CheckinHttpTransport.Connector connector;
        private final List<String> authorizationHeaders = new java.util.ArrayList<>();
        private final CheckinHttpTransport transport;
        private final JobCredentialVault vault = mock(JobCredentialVault.class);
        private final PluginRegistry plugins = mock(PluginRegistry.class);
        private final CheckinJobHandler handler;
        private final long siteId = 1;
        private final long accountId = 2;
        private final LocalDate date;
        private final TransactionTemplate transaction;

        Fixture() throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            DriverManagerDataSource source =
                    new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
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
                statement.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
            }
            MybatisConfiguration config = new MybatisConfiguration();
            config.setEnvironment(new Environment("handler", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            GlobalConfig global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject meta) {
                    if (meta.hasSetter("id") && meta.getValue("id") == null) meta.setValue("id", ids.incrementAndGet());
                    if (meta.hasSetter("createTime") && meta.getValue("createTime") == null)
                        meta.setValue("createTime", utc());
                    if (meta.hasSetter("updateTime") && meta.getValue("updateTime") == null)
                        meta.setValue("updateTime", utc());
                }

                @Override
                public void updateFill(MetaObject meta) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            config.addMapper(CheckinDailyResultMapper.class);
            config.addMapper(CheckinOperationMapper.class);
            config.addMapper(CheckinProxyGroupMapper.class);
            config.addMapper(CheckinProxyNodeMapper.class);
            config.addMapper(CheckinProxyLeaseMapper.class);
            SqlSessionTemplate session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            CheckinDailyResultMapper daily = session.getMapper(CheckinDailyResultMapper.class);
            CheckinOperationMapper operations = session.getMapper(CheckinOperationMapper.class);
            CheckinProxyGroupMapper proxyGroups = session.getMapper(CheckinProxyGroupMapper.class);
            CheckinProxyNodeMapper proxyNodes = session.getMapper(CheckinProxyNodeMapper.class);
            CheckinProxyLeaseMapper proxyLeases = session.getMapper(CheckinProxyLeaseMapper.class);
            when(vault.open(anyString(), anyLong(), anyString(), anyString())).thenReturn("TOKEN");
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
            date = utc().toLocalDate();
            transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
            connector = (uri, method, headers, body, deadline, beforeSend) -> {
                beforeSend.run();
                // The transport lowercases header names before the connector sees them.
                authorizationHeaders.add(headers.getOrDefault("authorization", ""));
                String payload = switch (uri.getPath()) {
                    case "/profile/me" -> "{\"subject\":\"subject-1\"}";
                    case "/today" -> "{\"subject\":\"subject-1\",\"date\":\"" + date + "\",\"done\":true}";
                    default -> throw new java.io.IOException("unexpected path " + uri.getPath());
                };
                return new CheckinHttpTransport.Response(
                        200,
                        Map.of("Content-Type", List.of("application/json")),
                        payload.getBytes(StandardCharsets.UTF_8));
            };
            transport = new CheckinHttpTransport(connector);
            CheckinProxyService proxies = new CheckinProxyService(
                    jdbc,
                    proxyGroups,
                    proxyNodes,
                    proxyLeases,
                    mock(JobAuditEventMapper.class),
                    vault,
                    plugins,
                    new DataSourceTransactionManager(source));
            handler = new CheckinJobHandler(jdbc, transport, operations, daily, vault, plugins, proxies);
            seed();
        }

        private void seed() {
            transaction.execute(status -> {
                LocalDateTime now = utc();
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time) VALUES(1,'site','Site','https://site.example.com/','[\"https://site.example.com\"]','BUTTON_REWARD','HTTP','UTC','00:00',TRUE,1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,input_schema_json,capabilities_json,content_hash,published_by,version,create_time,update_time) VALUES(5,1,1,'PUBLISHED','HTTP',?,'{}','{}',?,41,1,?,?)",
                        CONTENT,
                        sha256(CONTENT),
                        now,
                        now);
                jdbc.update("UPDATE checkin_site SET published_workflow_id=5 WHERE id=1");
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,version,create_time,update_time) VALUES(3,'account:2','Account','checkin','CHECKIN','ACTIVE','{\"accountId\":\"2\"}','{}',1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,access_token_cipher,credential_version,session_generation,auth_generation,token_expires_at,session_health,enabled,version,create_time,update_time) VALUES(2,1,'account','subject-1',3,'DEVICE_CODE','HTTP_BEARER','v1|TOKEN',1,0,1,?,'VALID',TRUE,1,?,?)",
                        now.plusHours(1),
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,deadline_at,business_date,state,definition_version,create_time,update_time) VALUES(4,3,'exec-4','MANUAL','MANUAL',?,?,?,?,'READY',1,?,?)",
                        now,
                        now,
                        now.plusHours(1),
                        date,
                        now,
                        now);
                return null;
            });
        }

        JobContext context() {
            JobContext.Control control = mock(JobContext.Control.class);
            when(control.pendingEffects(any())).thenReturn(List.of());
            return new JobContext(
                    4,
                    5,
                    1,
                    Instant.now().plusSeconds(60),
                    Map.of(),
                    Map.ofEntries(
                            Map.entry("definitionId", "3"),
                            Map.entry("accountId", "2"),
                            Map.entry("siteId", "1"),
                            Map.entry("workflowContent", CONTENT),
                            Map.entry("contentHash", sha256(CONTENT)),
                            Map.entry("executorType", "HTTP"),
                            Map.entry("templateType", "BUTTON_REWARD"),
                            Map.entry("baseUrl", "https://site.example.com/"),
                            Map.entry("allowedOrigins", List.of("https://site.example.com")),
                            Map.entry("expectedSubject", "subject-1"),
                            Map.entry("businessDate", date.toString()),
                            Map.entry("credentialVersion", "1"),
                            Map.entry("authGeneration", "1"),
                            Map.entry("proxyGroupId", ""),
                            Map.entry("sessionGeneration", "0")),
                    false,
                    control);
        }

        private LocalDateTime utc() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        private static String sha256(String value) {
            try {
                return java.util.HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
