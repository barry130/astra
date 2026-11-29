package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinProviderService.CreateProvider;
import com.astral.checkin.CheckinProviderService.ProviderDetailView;
import com.astral.checkin.CheckinProviderService.UpdateProvider;
import com.astral.checkin.CheckinService.CredentialVault;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PostgreSQL persistence fixture for check-in provider writes: real schema with both migrations loaded via
 * statement, the mocked credential vault, and only public service behavior. The provider suite asserts the
 * full create/update/clear lifecycle, optimistic versioning and the enablement gate.
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class CheckinProviderPostgresTest {

    private static final long ACTOR = 41L;

    @Test
    void createPersistsFullConfigurationAuditAndHonorsEnabled() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ProviderDetailView view = fixture.service.create(ACTOR, createInput("demo-oauth"));

            assertNotNull(view.id());
            assertEquals("demo-oauth", view.providerCode());
            assertEquals("Demo OAuth", view.name());
            assertEquals("RFC8628", view.adapterType());
            assertEquals(List.of("read:checkin", "offline_access"), view.scopes());
            assertTrue(view.deviceFlow());
            assertTrue(view.enabled());
            assertTrue(view.hasClientSecret());
            assertEquals(1, view.version());

            assertEquals("v1|s3cr3t-value", fixture.text("SELECT client_secret_cipher FROM checkin_provider"));
            assertEquals("{\"deviceFlow\":true}", fixture.text("SELECT capabilities_json FROM checkin_provider"));
            assertEquals(
                    "[\"read:checkin\",\"offline_access\"]", fixture.text("SELECT scopes_json FROM checkin_provider"));
            assertEquals(1, fixture.integer("SELECT version FROM checkin_provider"));
            assertEquals(ACTOR, fixture.integer("SELECT create_by FROM checkin_provider"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='CREATE'"));
        }
    }

    @Test
    void detailRoundTripsConfigurationWithoutSecretMaterial() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ProviderDetailView created = fixture.service.create(ACTOR, createInput("demo-oauth"));

            ProviderDetailView detail = fixture.service.detail(Long.parseLong(created.id()));

            assertEquals(created.id(), detail.id());
            assertEquals("https://provider.example.com", detail.issuer());
            assertEquals("https://provider.example.com/oauth/device/code", detail.deviceEndpoint());
            assertEquals("https://provider.example.com/oauth/token", detail.tokenEndpoint());
            assertNull(detail.revokeEndpoint());
            assertEquals("client-1", detail.clientId());
            assertTrue(detail.hasClientSecret());
            assertTrue(detail.deviceFlow());

            BusinessException missing = assertThrows(BusinessException.class, () -> fixture.service.detail(999_999L));
            assertEquals("Check-in record not found", missing.getMessage());
        }
    }

    @Test
    void createStagesDisabledWithoutDeviceFlowAndRejectsEnabledWithoutDeviceFlow() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CreateProvider staged = new CreateProvider(
                    "staged",
                    "Staged",
                    "RFC8628",
                    null,
                    "https://provider.example.com/oauth/device/code",
                    "https://provider.example.com/oauth/token",
                    null,
                    "client-1",
                    null,
                    List.of(),
                    false,
                    false);
            ProviderDetailView view = fixture.service.create(ACTOR, staged);
            assertFalse(view.enabled());
            assertFalse(view.deviceFlow());
            assertFalse(view.hasClientSecret());
            assertEquals("[]", fixture.text("SELECT scopes_json FROM checkin_provider"));

            CreateProvider invalid = new CreateProvider(
                    "invalid",
                    "Invalid",
                    "RFC8628",
                    null,
                    "https://provider.example.com/oauth/device/code",
                    "https://provider.example.com/oauth/token",
                    null,
                    "client-1",
                    null,
                    List.of(),
                    false,
                    true);
            assertThrows(IllegalArgumentException.class, () -> fixture.service.create(ACTOR, invalid));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_provider"));
        }
    }

    @Test
    void createRejectsInvalidPayloadFamily() throws Exception {
        try (Fixture fixture = new Fixture()) {
            assertThrows(IllegalArgumentException.class, () -> fixture.service.create(ACTOR, createInput("UPPER")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.service.create(
                            ACTOR, withDeviceEndpoint(createInput("http-code"), "http://provider.example.com/code")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.service.create(ACTOR, withClientId(createInput("blank-client"), " ")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.service.create(ACTOR, withAdapterType(createInput("ghost-adapter"), "GHOST")));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.service.create(
                            ACTOR,
                            withScopes(
                                    createInput("too-many-scopes"),
                                    IntStream.rangeClosed(1, 17)
                                            .mapToObj(i -> "scope-" + i)
                                            .toList())));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.service.create(
                            ACTOR, withScopes(createInput("long-scope"), List.of("x".repeat(257)))));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.service.create(ACTOR, withSecret(createInput("long-secret"), "x".repeat(2049))));
            assertEquals(0, fixture.count("SELECT COUNT(*) FROM checkin_provider"));
        }
    }

    @Test
    void createRejectsDuplicateProviderCode() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.service.create(ACTOR, createInput("demo-oauth"));
            BusinessException conflict = assertThrows(
                    BusinessException.class, () -> fixture.service.create(ACTOR, createInput("demo-oauth")));
            assertEquals("Provider code already exists", conflict.getMessage());
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM checkin_provider"));
        }
    }

    @Test
    void updateKeepsBlankSecretAndBumpsVersionWithAudit() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.service.create(ACTOR, createInput("demo-oauth"));

            ProviderDetailView view = fixture.service.update(
                    ACTOR,
                    0L + Long.parseLong(fixture.text("SELECT id FROM checkin_provider")),
                    updateInput("client-1", null, true, true, 1));

            assertEquals(2, view.version());
            assertTrue(view.hasClientSecret());
            assertEquals("v1|s3cr3t-value", fixture.text("SELECT client_secret_cipher FROM checkin_provider"));
            assertEquals(
                    1,
                    fixture.count(
                            "SELECT COUNT(*) FROM job_audit_event WHERE action='UPDATE' AND old_version=1 AND new_version=2"));
        }
    }

    @Test
    void updateRejectsStaleExpectedVersion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ProviderDetailView created = fixture.service.create(ACTOR, createInput("demo-oauth"));
            long id = Long.parseLong(created.id());

            BusinessException conflict = assertThrows(
                    BusinessException.class,
                    () -> fixture.service.update(ACTOR, id, updateInput("client-1", null, true, true, 99)));
            assertEquals("Check-in version conflict", conflict.getMessage());
            assertEquals(1, fixture.integer("SELECT version FROM checkin_provider"));
        }
    }

    @Test
    void updateRotatesSecretThroughVault() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ProviderDetailView created = fixture.service.create(ACTOR, createInput("demo-oauth"));
            long id = Long.parseLong(created.id());

            ProviderDetailView view =
                    fixture.service.update(ACTOR, id, updateInput("client-2", "rotated-secret", true, true, 1));

            assertEquals("v1|rotated-secret", fixture.text("SELECT client_secret_cipher FROM checkin_provider"));
            assertEquals("client-2", view.clientId());
            assertTrue(view.hasClientSecret());
            assertEquals(2, view.version());
        }
    }

    @Test
    void clearSecretNullsCipherBumpsVersionAndAudits() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ProviderDetailView created = fixture.service.create(ACTOR, createInput("demo-oauth"));
            long id = Long.parseLong(created.id());

            ProviderDetailView cleared = fixture.service.clearClientSecret(ACTOR, id, 1);

            assertFalse(cleared.hasClientSecret());
            assertEquals(2, cleared.version());
            assertNull(fixture.text("SELECT client_secret_cipher FROM checkin_provider"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='CLEAR_SECRET'"));

            BusinessException stale =
                    assertThrows(BusinessException.class, () -> fixture.service.clearClientSecret(ACTOR, id, 1));
            assertEquals("Check-in version conflict", stale.getMessage());
        }
    }

    @Test
    void updateCanEnableAStagedProviderWithFullConfiguration() throws Exception {
        try (Fixture fixture = new Fixture()) {
            CreateProvider staged = new CreateProvider(
                    "staged",
                    "Staged",
                    "RFC8628",
                    null,
                    "https://provider.example.com/oauth/device/code",
                    "https://provider.example.com/oauth/token",
                    null,
                    "client-1",
                    null,
                    List.of(),
                    false,
                    false);
            ProviderDetailView created = fixture.service.create(ACTOR, staged);

            ProviderDetailView enabled = fixture.service.update(
                    ACTOR, Long.parseLong(created.id()), updateInput("client-1", null, true, true, 1));

            assertTrue(enabled.enabled());
            assertTrue(enabled.deviceFlow());
            assertEquals(2, enabled.version());
        }
    }

    @Test
    void competingUpdatesCommitExactlyOneVersionAndAudit() throws Exception {
        try (Fixture fixture = new Fixture();
                var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            long id = Long.parseLong(
                    fixture.service.create(ACTOR, createInput("concurrent")).id());
            var start = new java.util.concurrent.CountDownLatch(1);
            var ready = new java.util.concurrent.CountDownLatch(2);
            java.util.concurrent.Callable<Boolean> update = () -> {
                ready.countDown();
                assertTrue(start.await(10, java.util.concurrent.TimeUnit.SECONDS));
                try {
                    fixture.service.update(ACTOR, id, updateInput("concurrent-client", null, true, true, 1));
                    return true;
                } catch (BusinessException conflict) {
                    assertEquals("Check-in version conflict", conflict.getMessage());
                    return false;
                }
            };
            var first = workers.submit(update);
            var second = workers.submit(update);
            assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            int successes = (first.get(10, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0)
                    + (second.get(10, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0);
            assertEquals(1, successes);
            assertEquals(2, fixture.service.detail(id).version());
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='UPDATE'"));
        }
    }

    @Test
    void auditFailureRollsBackConfigurationVersionAndSecretRotation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long id = Long.parseLong(
                    fixture.service.create(ACTOR, createInput("rollback")).id());
            ProviderDetailView original = fixture.service.detail(id);
            String originalCipher = fixture.text("SELECT client_secret_cipher FROM checkin_provider");
            fixture.jdbc.execute(
                    "ALTER TABLE job_audit_event ADD CONSTRAINT reject_fixture_update CHECK (action <> 'UPDATE')");
            assertThrows(
                    org.springframework.dao.DataIntegrityViolationException.class,
                    () -> fixture.service.update(
                            ACTOR,
                            id,
                            updateInput("rotated-client", UUID.randomUUID().toString(), true, true, 1)));
            assertEquals(original, fixture.service.detail(id));
            assertEquals(originalCipher, fixture.text("SELECT client_secret_cipher FROM checkin_provider"));
            assertEquals(0, fixture.count("SELECT COUNT(*) FROM job_audit_event WHERE action='UPDATE'"));
        }
    }

    private static CreateProvider createInput(String providerCode) {
        return new CreateProvider(
                providerCode,
                "Demo OAuth",
                "RFC8628",
                "https://provider.example.com",
                "https://provider.example.com/oauth/device/code",
                "https://provider.example.com/oauth/token",
                null,
                "client-1",
                "s3cr3t-value",
                List.of("read:checkin", "offline_access"),
                true,
                true);
    }

    private static CreateProvider withDeviceEndpoint(CreateProvider base, String deviceEndpoint) {
        return new CreateProvider(
                base.providerCode(),
                base.name(),
                base.adapterType(),
                base.issuer(),
                deviceEndpoint,
                base.tokenEndpoint(),
                base.revokeEndpoint(),
                base.clientId(),
                base.clientSecret(),
                base.scopes(),
                base.deviceFlow(),
                base.enabled());
    }

    private static CreateProvider withClientId(CreateProvider base, String clientId) {
        return new CreateProvider(
                base.providerCode(),
                base.name(),
                base.adapterType(),
                base.issuer(),
                base.deviceEndpoint(),
                base.tokenEndpoint(),
                base.revokeEndpoint(),
                clientId,
                base.clientSecret(),
                base.scopes(),
                base.deviceFlow(),
                base.enabled());
    }

    private static CreateProvider withAdapterType(CreateProvider base, String adapterType) {
        return new CreateProvider(
                base.providerCode(),
                base.name(),
                adapterType,
                base.issuer(),
                base.deviceEndpoint(),
                base.tokenEndpoint(),
                base.revokeEndpoint(),
                base.clientId(),
                base.clientSecret(),
                base.scopes(),
                base.deviceFlow(),
                base.enabled());
    }

    private static CreateProvider withScopes(CreateProvider base, List<String> scopes) {
        return new CreateProvider(
                base.providerCode(),
                base.name(),
                base.adapterType(),
                base.issuer(),
                base.deviceEndpoint(),
                base.tokenEndpoint(),
                base.revokeEndpoint(),
                base.clientId(),
                base.clientSecret(),
                scopes,
                base.deviceFlow(),
                base.enabled());
    }

    private static CreateProvider withSecret(CreateProvider base, String clientSecret) {
        return new CreateProvider(
                base.providerCode(),
                base.name(),
                base.adapterType(),
                base.issuer(),
                base.deviceEndpoint(),
                base.tokenEndpoint(),
                base.revokeEndpoint(),
                base.clientId(),
                clientSecret,
                base.scopes(),
                base.deviceFlow(),
                base.enabled());
    }

    private static UpdateProvider updateInput(
            String clientId, String secret, boolean deviceFlow, boolean enabled, int expectedVersion) {
        return new UpdateProvider(
                "Demo OAuth",
                "RFC8628",
                "https://provider.example.com",
                "https://provider.example.com/oauth/device/code",
                "https://provider.example.com/oauth/token",
                null,
                clientId,
                secret,
                List.of("read:checkin"),
                deviceFlow,
                enabled,
                expectedVersion);
    }

    private final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "provider_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final CheckinProviderMapper providers;
        private final JobAuditEventMapper audits;
        private final PlatformTransactionManager transactions;
        private final TransactionTemplate tx;
        private final PluginRegistry plugins = mock(PluginRegistry.class);
        private final CredentialVault vault = mock(CredentialVault.class);
        private final ObjectProvider<CredentialVault> vaults;
        private final ObjectProvider<CheckinDeviceProviderAdapter> adapters;
        private final CheckinProviderService service;
        private final AtomicLong ids = new AtomicLong(1_000_000);

        private Fixture() throws Exception {
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
            when(vault.seal(anyString(), anyLong(), anyString(), anyLong(), anyString()))
                    .thenAnswer(invocation -> "v1|" + invocation.getArgument(4));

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
            config.setEnvironment(new Environment("provider", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            GlobalConfig global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject metaObject) {
                    if (metaObject.hasSetter("id") && metaObject.getValue("id") == null) {
                        metaObject.setValue("id", ids.incrementAndGet());
                    }
                    if (metaObject.hasSetter("createTime") && metaObject.getValue("createTime") == null) {
                        metaObject.setValue("createTime", utc());
                    }
                    if (metaObject.hasSetter("updateTime") && metaObject.getValue("updateTime") == null) {
                        metaObject.setValue("updateTime", utc());
                    }
                }

                @Override
                public void updateFill(MetaObject metaObject) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            config.addMapper(CheckinProviderMapper.class);
            config.addMapper(JobAuditEventMapper.class);
            SqlSessionTemplate session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            providers = session.getMapper(CheckinProviderMapper.class);
            audits = session.getMapper(JobAuditEventMapper.class);
            transactions = new DataSourceTransactionManager(source);
            tx = new TransactionTemplate(transactions);

            StaticListableBeanFactory beans = new StaticListableBeanFactory();
            beans.addBean("vault", vault);
            CheckinDeviceProviderAdapter rfc8628 = mock(CheckinDeviceProviderAdapter.class);
            when(rfc8628.type()).thenReturn("RFC8628");
            beans.addBean("rfc8628", rfc8628);
            vaults = beans.getBeanProvider(CredentialVault.class);
            adapters = beans.getBeanProvider(CheckinDeviceProviderAdapter.class);
            service = new CheckinProviderService(plugins, providers, jdbc, transactions, vaults, adapters, audits);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }

        private LocalDateTime utc() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        private int count(String sql) {
            return jdbc.queryForObject(sql, Integer.class);
        }

        private int integer(String sql) {
            return jdbc.queryForObject(sql, Integer.class);
        }

        private String text(String sql) {
            return jdbc.queryForObject(sql, String.class);
        }
    }
}
