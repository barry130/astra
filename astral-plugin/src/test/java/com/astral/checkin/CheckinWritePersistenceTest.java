package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.context.SaTokenContextForThreadLocal;
import cn.dev33.satoken.context.SaTokenContextForThreadLocalStaff;
import cn.dev33.satoken.context.mock.SaTokenContextMockUtil;
import cn.dev33.satoken.stp.StpInterface;
import cn.dev33.satoken.stp.StpUtil;
import com.astral.auth.security.PermissionAspect;
import com.astral.auth.security.PermissionChecker;
import com.astral.checkin.CheckinDtos.AccountView;
import com.astral.checkin.CheckinDtos.CookieImport;
import com.astral.checkin.CheckinDtos.CreateAccount;
import com.astral.checkin.CheckinDtos.CreateSite;
import com.astral.checkin.CheckinDtos.ExecutorType;
import com.astral.checkin.CheckinDtos.SiteTemplate;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttemptMapper;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.checkin.CheckinService.CredentialVault;
import com.astral.checkin.CheckinService.DeviceProviderCapability;
import com.astral.checkin.CheckinService.SiteSessionVerifier;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobResourceMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobResult;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class CheckinWritePersistenceTest {
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;
    private PlatformTransactionManager transactions;
    private CheckinService checkins;
    private JobDefinitionService definitions;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
        admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
        schema = "checkin_write_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
        try {
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            String base = System.getProperty("basedir");
            Path migrations = Path.of(base, "..", "astral-server", "src", "main", "resources", "db", "migration");
            try (var connection = source.getConnection();
                    var statement = connection.createStatement()) {
                connection.setAutoCommit(false);
                statement.execute(Files.readString(migrations.resolve("V20260914001__init.sql")));
                statement.execute(Files.readString(migrations.resolve("V20260930001__permission_model_refactor.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261120006__checkin_browser_sessions.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261120007__checkin_proxy_lifecycle.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261129001__checkin_proxy_protocols.sql")));
                statement.execute(
                        Files.readString(migrations.resolve("V20261129002__checkin_proxy_subscriptions.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261129005__checkin_proxy_deletion.sql")));
                connection.commit();
            }
            ValidatorFactory validatorFactory = Validation.buildDefaultValidatorFactory();
            Validator validator = validatorFactory.getValidator();
            var configuration = new MybatisConfiguration();
            configuration.setEnvironment(
                    new Environment("checkin-write", new SpringManagedTransactionFactory(), source));
            configuration.setMapUnderscoreToCamelCase(true);
            AtomicLong ids = new AtomicLong(10_000);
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
                                public void updateFill(org.apache.ibatis.reflection.MetaObject row) {}
                            }));
            configuration.addMapper(CheckinSiteMapper.class);
            configuration.addMapper(CheckinAccountMapper.class);
            configuration.addMapper(CheckinProviderMapper.class);
            configuration.addMapper(CheckinAuthAttemptMapper.class);
            configuration.addMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinWorkflowVersionMapper.class);
            configuration.addMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinOperationMapper.class);
            configuration.addMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper.class);
            configuration.addMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper.class);
            configuration.addMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper.class);
            configuration.addMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper.class);
            configuration.addMapper(JobDefinitionMapper.class);
            configuration.addMapper(JobOutboxMapper.class);
            configuration.addMapper(JobResourceMapper.class);
            configuration.addMapper(JobAuditEventMapper.class);
            configuration.addMapper(SysConfigMapper.class);
            SqlSessionTemplate session =
                    new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
            transactions = new DataSourceTransactionManager(source);
            JsonMapper json = JsonMapper.builder().build();
            PluginRegistry plugins = mock(PluginRegistry.class);
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
            JobCredentialVault proxyVault = new JobCredentialVault(
                    "fixture", Map.of("fixture", java.util.Base64.getEncoder().encodeToString(new byte[32])));
            CheckinProxyService proxies = new CheckinProxyService(
                    jdbc,
                    session.getMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper.class),
                    session.getMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper.class),
                    session.getMapper(com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper.class),
                    session.getMapper(JobAuditEventMapper.class),
                    proxyVault,
                    plugins,
                    transactions);
            PermissionChecker permissionChecker = mock(PermissionChecker.class);
            JobHandlerRegistry registry =
                    new JobHandlerRegistry(List.of(new TestHandler("CHECKIN"), new TestHandler("CHECKIN_BROWSER")));
            CheckinOwnerPolicy owner = new CheckinOwnerPolicy(jdbc, plugins, registry, permissionChecker);
            JobAuditService audit =
                    new JobAuditService(session.getMapper(JobAuditEventMapper.class), jdbc, json, validator);
            JobSettingsService settings =
                    new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), json, audit, transactions);
            definitions = new JobDefinitionService(
                    jdbc,
                    transactions,
                    session.getMapper(JobDefinitionMapper.class),
                    registry,
                    List.of(owner),
                    json,
                    validator,
                    audit,
                    settings);
            StaticListableBeanFactory beans = new StaticListableBeanFactory();
            beans.addBean("testCookieVerifier", new TestVerifier());
            beans.addBean("testVault", (CheckinService.CredentialVault)
                    (namespace, ownerId, field, revision, plaintext) -> "v1|" + plaintext);
            checkins = new CheckinService(
                    plugins,
                    session.getMapper(CheckinSiteMapper.class),
                    session.getMapper(CheckinAccountMapper.class),
                    session.getMapper(CheckinProviderMapper.class),
                    session.getMapper(CheckinAuthAttemptMapper.class),
                    jdbc,
                    transactions,
                    beans.getBeanProvider(CredentialVault.class),
                    beans.getBeanProvider(SiteSessionVerifier.class),
                    beans.getBeanProvider(DeviceProviderCapability.class),
                    beans.getBeanProvider(CheckinHttpTransport.class),
                    proxies,
                    session.getMapper(JobAuditEventMapper.class),
                    session.getMapper(JobResourceMapper.class),
                    definitions,
                    session.getMapper(JobOutboxMapper.class));
        } catch (RuntimeException | Error failure) {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
            schema = null;
            throw failure;
        }
    }

    @AfterEach
    void clean() {
        if (schema != null) admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
    }

    @Test
    void siteCreationDefaultsToItsOwnOriginAndNormalizesMinutePrecision() {
        for (int index = 0; index < 2; index++) {
            var site = checkins.createSite(
                    7001,
                    new CreateSite(
                            "default-site-" + index,
                            "Default site",
                            "https://Signin.example.test:443/community/",
                            index == 0 ? null : List.of(),
                            SiteTemplate.LOGIN_REWARD,
                            ExecutorType.HTTP,
                            "Asia/Shanghai",
                            "04:00"));
            assertThat(site.allowedOrigins()).containsExactly("https://signin.example.test");
            assertThat(site.dayResetAt()).isEqualTo("04:00:00");
            assertThat(site.enabled()).isFalse();
            assertThat(jdbc.queryForObject(
                            "SELECT allowed_origins_json FROM checkin_site WHERE id=?",
                            String.class,
                            Long.parseLong(site.id())))
                    .isEqualTo("[\"https://signin.example.test\"]");
            assertThat(jdbc.queryForObject(
                            "SELECT day_reset_at FROM checkin_site WHERE id=?",
                            String.class,
                            Long.parseLong(site.id())))
                    .isEqualTo("04:00:00");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_resource WHERE kind='ORIGIN'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void siteCreationAddsItsOwnOriginToExtraOriginsAndRetainsSeconds() {
        var site = checkins.createSite(
                7001,
                siteInput(
                        "extra-site",
                        List.of("https://api.example.test", "https://API.example.test:443/"),
                        "04:15:30"));
        assertThat(site.allowedOrigins()).containsExactly("https://signin.example.test", "https://api.example.test");
        assertThat(site.dayResetAt()).isEqualTo("04:15:30");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_resource WHERE kind='ORIGIN'", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void siteUpdatePreservesOmittedExtrasAndExplicitEmptyClearsOnlyExtras() {
        var site = checkins.createSite(
                7001,
                siteInput("edit-site", List.of("https://signin.example.test", "https://api.example.test"), "04:00:00"));
        long siteId = Long.parseLong(site.id());
        var preserved =
                checkins.updateSite(7001, siteId, siteUpdate("Renamed", site.baseUrl(), null, "05:00", site.version()));
        assertThat(preserved.allowedOrigins()).containsExactlyElementsOf(site.allowedOrigins());
        assertThat(preserved.dayResetAt()).isEqualTo("05:00:00");
        var moved = checkins.updateSite(
                7001,
                siteId,
                siteUpdate("Moved", "https://next.example.test/path", null, "05:00", preserved.version()));
        assertThat(moved.allowedOrigins()).containsExactly("https://next.example.test", "https://api.example.test");
        var cleared = checkins.updateSite(
                7001, siteId, siteUpdate("Cleared", moved.baseUrl(), List.of(), "05:00:45", moved.version()));
        assertThat(cleared.allowedOrigins()).containsExactly("https://next.example.test");
        assertThat(cleared.dayResetAt()).isEqualTo("05:00:45");
        var patched = checkins.patchSite(7001, siteId, new CheckinDtos.PatchSite(cleared.version(), false));
        assertThat(patched.allowedOrigins()).containsExactlyElementsOf(cleared.allowedOrigins());
        assertThat(patched.dayResetAt()).isEqualTo(cleared.dayResetAt());
        assertThat(jdbc.queryForObject(
                        "SELECT allowed_origins_json FROM checkin_site WHERE id=?", String.class, siteId))
                .isEqualTo("[\"https://next.example.test\"]");
    }

    @Test
    void originLimitIncludesBaseAndRejectedSiteWritesLeaveNoChanges() {
        var extras = java.util.stream.IntStream.range(0, 31)
                .mapToObj(index -> "https://extra-" + index + ".example.test")
                .toList();
        var site = checkins.createSite(7001, siteInput("limit-site", extras, "04:00"));
        assertThat(site.allowedOrigins()).hasSize(32);
        var excessive = new java.util.ArrayList<>(extras);
        excessive.add("https://overflow.example.test");
        assertThatThrownBy(() -> checkins.createSite(7001, siteInput("too-many", excessive, "04:00")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32");
        for (String invalid : List.of(
                "",
                " ",
                "http://api.example.test",
                "https://api.example.test/path",
                "https://api.example.test?key=value",
                "https://name:fixture@api.example.test",
                "https://127.0.0.1")) {
            assertThatThrownBy(() -> checkins.updateSite(
                            7001,
                            Long.parseLong(site.id()),
                            siteUpdate("Rejected", site.baseUrl(), List.of(invalid), "04:00", site.version())))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String invalid : List.of("", "4:00", "24:00", "04:60", "04:00:60", "04:00:00.1")) {
            assertThatThrownBy(() -> checkins.createSite(
                            7001, siteInput("bad-time", List.of("https://signin.example.test"), invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM checkin_site", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT version FROM checkin_site WHERE id=?", Integer.class, Long.parseLong(site.id())))
                .isEqualTo(site.version());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event WHERE target_type='SITE'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void equivalentOriginOrderCanBeSavedWithAccountsButRoutingChangesRemainBlocked() {
        var site = checkins.createSite(
                7001,
                siteInput(
                        "ordered-site",
                        List.of("https://api.example.test", "https://signin.example.test"),
                        "04:00:00"));
        long siteId = Long.parseLong(site.id());
        checkins.createAccount(7001, createAccount(site.id(), site.version(), "primary"));
        jdbc.update(
                "UPDATE checkin_site SET allowed_origins_json=? WHERE id=?",
                "[\"https://api.example.test\",\"https://signin.example.test\"]",
                siteId);
        var saved = checkins.updateSite(
                7001,
                siteId,
                siteUpdate(
                        "Renamed safely",
                        site.baseUrl(),
                        List.of("https://signin.example.test", "https://api.example.test"),
                        "04:00",
                        site.version()));
        assertThat(saved.name()).isEqualTo("Renamed safely");
        assertThatThrownBy(() -> checkins.updateSite(
                        7001, siteId, siteUpdate("Unsafe change", site.baseUrl(), List.of(), "04:00", saved.version())))
                .isInstanceOf(com.astral.common.exception.BusinessException.class)
                .hasMessageContaining("accounts");
        assertThat(jdbc.queryForObject("SELECT name FROM checkin_site WHERE id=?", String.class, siteId))
                .isEqualTo("Renamed safely");
        assertThat(jdbc.queryForObject("SELECT version FROM checkin_site WHERE id=?", Integer.class, siteId))
                .isEqualTo(saved.version());
    }

    @Test
    void createsDisabledAccountWithExactlyOneOwnedDraftAndAccountResource() {
        long actor = 7001;
        var site = checkins.createSite(actor, createSite("owned-site"));
        var account = checkins.createAccount(actor, createAccount(site.id(), 1, "primary"));

        assertThat(account.enabled()).isFalse();
        assertThat(account.sessionHealth()).isEqualTo("UNVERIFIED");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_definition WHERE owner_namespace='checkin'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT job_code FROM job_definition WHERE owner_namespace='checkin'", String.class))
                .isEqualTo("account:" + account.id());
        assertThat(jdbc.queryForObject(
                        "SELECT params_json::jsonb ->> 'accountId' FROM job_definition WHERE owner_namespace='checkin'",
                        String.class))
                .isEqualTo(account.id());
        assertThat(jdbc.queryForObject(
                        "SELECT max_concurrent FROM job_resource WHERE resource_key=?",
                        Integer.class,
                        "checkin:account:" + account.id()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_audit_event WHERE namespace='checkin' AND target_type='ACCOUNT'",
                        Integer.class))
                .isEqualTo(1);
    }

    @Test
    void accountAuditFailureRollsBackAccountDefinitionAndResourceTogether() {
        long actor = 7002;
        var site = checkins.createSite(actor, createSite("rollback-site"));
        jdbc.execute(
                "ALTER TABLE job_audit_event ADD CONSTRAINT reject_checkin_account_audit CHECK (target_type <> 'ACCOUNT')");

        assertThatThrownBy(() -> checkins.createAccount(actor, createAccount(site.id(), 1, "rollback")))
                .isInstanceOf(RuntimeException.class);

        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_account WHERE site_id=?",
                        Integer.class,
                        Long.parseLong(site.id())))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_definition WHERE owner_namespace='checkin'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_resource WHERE resource_key LIKE 'checkin:account:%'", Integer.class))
                .isZero();
    }

    @Test
    void browserCookieAccountCanBeCreatedAndEditedWithoutAnHttpVerifier() {
        var site = checkins.createSite(
                7001,
                new CreateSite(
                        "browser-account",
                        "Browser",
                        "https://signin.example.test",
                        List.of(),
                        SiteTemplate.BUTTON_REWARD,
                        ExecutorType.BROWSER,
                        "Asia/Shanghai",
                        "00:00"));
        var account = checkins.createAccount(
                7001,
                new CreateAccount(
                        site.id(),
                        "Browser account",
                        "fixture-subject",
                        "COOKIE_IMPORT",
                        null,
                        "BROWSER_COOKIE",
                        false,
                        null,
                        null,
                        false,
                        site.version()));
        assertThat(checkins.account(Long.parseLong(account.id())).siteAdapterType())
                .isEqualTo("BROWSER_COOKIE");
        assertThat(account.enabled()).isFalse();
        assertThat(account.sessionHealth()).isEqualTo("UNVERIFIED");
        assertThat(jdbc.queryForObject(
                        "SELECT handler_type FROM job_definition WHERE id=?",
                        String.class,
                        Long.parseLong(account.jobDefinitionId())))
                .isEqualTo("CHECKIN_BROWSER");
        var saved = checkins.updateAccount(
                7001,
                Long.parseLong(account.id()),
                new CheckinDtos.UpdateAccount(
                        "Renamed",
                        "fixture-subject",
                        "COOKIE_IMPORT",
                        null,
                        "BROWSER_COOKIE",
                        false,
                        null,
                        null,
                        false,
                        account.version()));
        assertThat(checkins.account(Long.parseLong(saved.id())).label()).isEqualTo("Renamed");
        assertThat(saved.siteAdapterType()).isEqualTo("BROWSER_COOKIE");
        assertThat(saved.version()).isEqualTo(account.version() + 1);
        assertThatThrownBy(() -> checkins.updateAccount(
                        7001,
                        Long.parseLong(account.id()),
                        new CheckinDtos.UpdateAccount(
                                "Rejected",
                                "fixture-subject",
                                "COOKIE_IMPORT",
                                null,
                                "session=fixture",
                                false,
                                null,
                                null,
                                false,
                                saved.version())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(checkins.account(Long.parseLong(account.id())).label()).isEqualTo("Renamed");
        assertThat(checkins.account(Long.parseLong(account.id())).version()).isEqualTo(saved.version());
    }

    @Test
    void httpSiteStillRejectsBrowserAndCookieTextAdaptersWithoutWritingAccounts() {
        var site = checkins.createSite(7001, createSite("invalid-adapter"));
        for (String adapter : List.of("BROWSER_COOKIE", "session=fixture")) {
            assertThatThrownBy(() -> checkins.createAccount(
                            7001,
                            new CreateAccount(
                                    site.id(),
                                    "Invalid",
                                    "fixture-subject",
                                    "COOKIE_IMPORT",
                                    null,
                                    adapter,
                                    false,
                                    null,
                                    null,
                                    false,
                                    site.version())))
                    .isInstanceOf(com.astral.common.exception.BusinessException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM checkin_account", Integer.class))
                .isZero();
        var account = checkins.createAccount(7001, createAccount(site.id(), site.version(), "HTTP account"));
        assertThatThrownBy(() -> checkins.updateAccount(
                        7001,
                        Long.parseLong(account.id()),
                        new CheckinDtos.UpdateAccount(
                                "Rejected",
                                "fixture-subject",
                                "COOKIE_IMPORT",
                                null,
                                "BROWSER_COOKIE",
                                false,
                                null,
                                null,
                                false,
                                account.version())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(checkins.account(Long.parseLong(account.id())).siteAdapterType())
                .isEqualTo("HTTP_COOKIE");
        assertThat(checkins.account(Long.parseLong(account.id())).version()).isEqualTo(account.version());
    }

    @Test
    void staleSiteVersionRejectsAccountBeforeCreatingAnyChildRows() {
        long actor = 7003;
        var site = checkins.createSite(actor, createSite("stale-site"));
        checkins.patchSite(actor, Long.parseLong(site.id()), new CheckinDtos.PatchSite(1, false));

        assertThatThrownBy(() -> checkins.createAccount(actor, createAccount(site.id(), 1, "stale")))
                .isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_account WHERE site_id=?",
                        Integer.class,
                        Long.parseLong(site.id())))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_definition WHERE owner_namespace='checkin'", Integer.class))
                .isZero();
    }

    @Test
    void concurrentDuplicateLabelsLeaveOnlyOneAccountDefinitionPair() throws Exception {
        long actor = 7004;
        var site = checkins.createSite(actor, createSite("race-site"));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> createAfterBarrier(actor, site, "same", ready, start));
            var second = pool.submit(() -> createAfterBarrier(actor, site, "same", ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int success = 0;
            int failed = 0;
            for (var result : List.of(first, second)) {
                try {
                    result.get();
                    success++;
                } catch (java.util.concurrent.ExecutionException expected) {
                    failed++;
                }
            }
            assertThat(success).isEqualTo(1);
            assertThat(failed).isEqualTo(1);
        }
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_account WHERE site_id=?",
                        Integer.class,
                        Long.parseLong(site.id())))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_definition WHERE owner_namespace='checkin'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void changingIdentityAndEnablingInTheSameSaveIsRejectedWithoutLosingTheOldSession() {
        var site = checkins.createSite(7005, createSite("merged-site"));
        var account = checkins.createAccount(7005, createAccount(site.id(), 1, "merged"));
        seedValidSession(site.id(), account.id());
        var update = new CheckinDtos.UpdateAccount(
                "merged", "different-subject", "COOKIE_IMPORT", null, "HTTP_COOKIE", false, null, null, true, 1);
        assertThatThrownBy(() -> checkins.updateAccount(7005, Long.parseLong(account.id()), update))
                .isInstanceOf(com.astral.common.exception.BusinessException.class);
        var unchanged = checkins.account(Long.parseLong(account.id()));
        assertThat(unchanged.expectedSubject()).isEqualTo("fixture-subject");
        assertThat(unchanged.enabled()).isFalse();
        assertThat(unchanged.hasCookie()).isTrue();
        assertThat(unchanged.sessionHealth()).isEqualTo("VALID");
        assertThat(unchanged.version()).isEqualTo(1);
    }

    @Test
    void changedIdentityClearsCredentialsAndRefreshStateBeforeItCanBeEnabled() {
        var site = checkins.createSite(7006, createSite("invalidate-site"));
        var account = checkins.createAccount(7006, createAccount(site.id(), 1, "invalidate"));
        seedValidSession(site.id(), account.id());
        var update = new CheckinDtos.UpdateAccount(
                "invalidate", "new-subject", "COOKIE_IMPORT", null, "HTTP_COOKIE", false, null, null, false, 1);
        var saved = checkins.updateAccount(7006, Long.parseLong(account.id()), update);
        assertThat(saved.hasCookie()).isFalse();
        assertThat(saved.hasAccessToken()).isFalse();
        assertThat(saved.hasRefreshToken()).isFalse();
        assertThat(saved.enabled()).isFalse();
        assertThat(saved.sessionHealth()).isEqualTo("UNVERIFIED");
        assertThat(saved.credentialVersion()).isEqualTo("2");
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT token_expires_at,next_refresh_at,refresh_owner,refresh_lease_until,last_verified_at,
                    refresh_epoch,session_generation
                FROM checkin_account
                WHERE id=?
                """, Long.parseLong(account.id()));
        assertThat(row)
                .containsEntry("token_expires_at", null)
                .containsEntry("next_refresh_at", null)
                .containsEntry("refresh_owner", null)
                .containsEntry("refresh_lease_until", null)
                .containsEntry("last_verified_at", null)
                .containsEntry("refresh_epoch", 2L)
                .containsEntry("session_generation", 2L);
        assertThatThrownBy(() -> checkins.patchAccount(
                        7006, Long.parseLong(account.id()), new CheckinDtos.PatchAccount(2, true, null, null)))
                .isInstanceOf(com.astral.common.exception.BusinessException.class);
    }

    @Test
    void archiveWaitsForGraphBeforeLockingTheDefinition() throws Exception {
        var site = checkins.createSite(7007, createSite("archive-order-site"));
        var account = checkins.createAccount(7007, createAccount(site.id(), 1, "archive-order"));
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<AccountView>> future =
                new java.util.concurrent.atomic.AtomicReference<>();
        try (var pool = Executors.newSingleThreadExecutor()) {
            new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "astral:job:graph:checkin");
                future.set(pool.submit(() -> checkins.archiveAccount(
                        7007, Long.parseLong(account.id()), new CheckinDtos.ArchiveAccount(1, "fixture archive"))));
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean waiter = false;
                while (System.nanoTime() < limit) {
                    waiter = Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype='advisory' AND NOT granted
                              AND classid=((hashtextextended('astral:job:graph:checkin',0) >> 32) & 4294967295)::oid
                              AND objid=(hashtextextended('astral:job:graph:checkin',0) & 4294967295)::oid)
                            """, Boolean.class));
                    if (waiter) break;
                    Thread.yield();
                }
                assertThat(waiter)
                        .as("archive contender reached the graph lock")
                        .isTrue();
                assertThat(jdbc.queryForObject(
                                "SELECT id FROM job_definition WHERE id=? FOR UPDATE NOWAIT",
                                Long.class,
                                Long.parseLong(account.jobDefinitionId())))
                        .isEqualTo(Long.parseLong(account.jobDefinitionId()));
                return null;
            });
            var archived = future.get().get(5, TimeUnit.SECONDS);
            assertThat(archived.enabled()).isFalse();
            assertThat(archived.sessionHealth()).isEqualTo("REVOKED");
            assertThat(jdbc.queryForObject(
                            "SELECT status FROM job_definition WHERE id=?",
                            String.class,
                            Long.parseLong(account.jobDefinitionId())))
                    .isEqualTo("ARCHIVED");
        }
    }

    @Test
    void explicitSessionRevokeIsAuditedAndReplayDoesNotAdvanceGeneration() {
        var site = checkins.createSite(7008, createSite("revoke-site"));
        var account = checkins.createAccount(7008, createAccount(site.id(), 1, "revoke-account"));
        seedValidSession(site.id(), account.id());
        long id = Long.parseLong(account.id());
        jdbc.update("UPDATE checkin_account SET refresh_owner=NULL,refresh_lease_until=NULL WHERE id=?", id);
        var command = new CheckinService.RevokeSession(1, "revoke-retry", "Replace route");
        var revoked = checkins.revokeSession(7008, id, command);
        assertThat(revoked.hasCookie()).isFalse();
        assertThat(revoked.hasAccessToken()).isFalse();
        assertThat(revoked.sessionHealth()).isEqualTo("REVOKED");
        assertThat(checkins.revokeSession(7008, id, command).credentialVersion())
                .isEqualTo(revoked.credentialVersion());
        assertThatThrownBy(() -> checkins.revokeSession(
                        7008, id, new CheckinService.RevokeSession(1, "revoke-retry", "Different payload")))
                .isInstanceOf(com.astral.common.exception.BusinessException.class)
                .hasMessage("REQUEST_ID_CONFLICT");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_audit_event WHERE request_id='revoke-retry'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void revokeRefusesUnknownAndPreservesCredentialsAndVersion() {
        var site = checkins.createSite(7009, createSite("revoke-unknown-site"));
        var account = checkins.createAccount(7009, createAccount(site.id(), 1, "revoke-unknown"));
        long id = Long.parseLong(account.id());
        seedValidSession(site.id(), account.id());
        jdbc.update("UPDATE checkin_account SET refresh_owner=NULL,refresh_lease_until=NULL WHERE id=?", id);
        jdbc.update("""
                INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,
                    deadline_at,state,definition_version,create_time,update_time,has_pending_effects)
                VALUES(906,?,'revoke-unknown','MANUAL','MANUAL',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,'UNKNOWN',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,TRUE)
                """, Long.parseLong(account.jobDefinitionId()));
        assertThatThrownBy(() -> checkins.revokeSession(
                        7009, id, new CheckinService.RevokeSession(1, "refuse-unknown", "Must not erase")))
                .isInstanceOf(com.astral.common.exception.BusinessException.class)
                .hasMessage("ACCOUNT_ROUTE_IN_USE");
        assertThat(checkins.account(id).hasCookie()).isTrue();
        assertThat(checkins.account(id).version()).isEqualTo(1);
    }

    @Test
    void accountRouteRequiresHealthyPoolAndExplicitFalseClearsTheGroup() {
        var site = checkins.createSite(7010, createSite("route-write-site"));
        var account = checkins.createAccount(7010, createAccount(site.id(), 1, "route-write"));
        long id = Long.parseLong(account.id());
        jdbc.update("""
                INSERT INTO checkin_proxy_group(id,name,strategy,sticky_scope,enabled,health_policy_json,create_time,update_time)
                VALUES(907,'test-group','ROUND_ROBIN','EXECUTION',TRUE,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        assertThatThrownBy(() -> checkins.patchAccount(7010, id, new CheckinDtos.PatchAccount(1, false, true, "907")))
                .isInstanceOf(com.astral.common.exception.BusinessException.class)
                .hasMessage("PROXY_UNAVAILABLE");
        jdbc.update("""
                INSERT INTO checkin_proxy_node(id,group_id,scheme,host,port,weight,enabled,health_state,create_time,update_time)
                VALUES(908,907,'HTTP','127.0.0.1',8080,1,TRUE,'HEALTHY',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        var configured = checkins.patchAccount(7010, id, new CheckinDtos.PatchAccount(1, false, true, "907"));
        assertThat(configured.proxyGroupId()).isEqualTo("907");
        assertThat(checkins.patchAccount(7010, id, new CheckinDtos.PatchAccount(2, null, false, null))
                        .proxyGroupId())
                .isNull();
    }

    @Test
    void cookieImportHttpRouteVerifiesPersistsAndEnforcesCredentialPermission() throws Exception {
        var site = checkins.createSite(7002, createSite("cookie-route"));
        var account = checkins.createAccount(7002, createAccount(site.id(), site.version(), "cookie-route"));
        seedPublishedWorkflow(site.id());
        var held = new AtomicReference<>(List.of("admin:checkin:credential:edit"));
        var permissions = mock(StpInterface.class);
        when(permissions.getPermissionList(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(ignored -> held.get());
        var previousContext = SaManager.getSaTokenContext();
        var previousPermissions = SaManager.getStpInterface();
        var previousBox = SaTokenContextForThreadLocalStaff.getModelBoxOrNull();
        SaManager.setSaTokenContext(new SaTokenContextForThreadLocal());
        SaManager.setStpInterface(permissions);
        try {
            SaTokenContextMockUtil.setMockContext();
            StpUtil.login(7002L);
            var secured = new AspectJProxyFactory(new CheckinSessionController(checkins));
            secured.addAspect(new PermissionAspect(new PermissionChecker(permissions)));
            var mvc =
                    MockMvcBuilders.standaloneSetup((Object) secured.getProxy()).build();
            String route = "/api/v1/admin/plugin/checkin/accounts/" + account.id() + "/cookie-imports";
            String payload = """
                    {"targetOrigin":"https://signin.example.test","header":"session=fixture-session","actorId":999}
                    """;
            var response = mvc.perform(MockMvcRequestBuilders.post(route)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andReturn()
                    .getResponse();
            assertThat(response.getStatus()).isEqualTo(200);
            var body = JsonMapper.builder().build().readTree(response.getContentAsString());
            assertThat(body.path("code").asInt()).isEqualTo(200);
            assertThat(body.path("data").path("state").asString()).isEqualTo("VERIFIED");
            assertThat(response.getContentAsString()).doesNotContain("fixture-session", "cookie_jar_cipher");
            assertThat(checkins.account(Long.parseLong(account.id())).hasCookie())
                    .isTrue();
            assertThat(jdbc.queryForObject(
                            "SELECT requested_by FROM checkin_auth_attempt WHERE account_id=?",
                            Long.class,
                            Long.parseLong(account.id())))
                    .isEqualTo(7002L);
            held.set(List.of("admin:checkin:account:edit"));
            assertThatThrownBy(() -> mvc.perform(MockMvcRequestBuilders.post(route)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload)))
                    .hasRootCauseInstanceOf(com.astral.common.exception.BusinessException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM checkin_auth_attempt", Long.class))
                    .isEqualTo(1L);
        } finally {
            try {
                if (StpUtil.isLogin()) StpUtil.logout();
            } finally {
                if (previousBox == null) SaTokenContextForThreadLocalStaff.modelBoxThreadLocal.remove();
                else SaTokenContextForThreadLocalStaff.modelBoxThreadLocal.set(previousBox);
                SaManager.setStpInterface(previousPermissions);
                SaManager.setSaTokenContext(previousContext);
            }
        }
    }

    @Test
    void cookieImportWithoutPublishedWorkflowExplainsPrerequisiteAndDoesNotStageCredentials() {
        for (ExecutorType executor : List.of(ExecutorType.HTTP, ExecutorType.BROWSER)) {
            var site = checkins.createSite(
                    7002,
                    new CreateSite(
                            "cookie-prerequisite-" + executor.name().toLowerCase(java.util.Locale.ROOT),
                            "Cookie prerequisite",
                            "https://signin.example.test",
                            null,
                            SiteTemplate.LOGIN_REWARD,
                            executor,
                            "Asia/Shanghai",
                            "00:00"));
            var account = checkins.createAccount(
                    7002,
                    new CreateAccount(
                            site.id(),
                            "Fixture",
                            "fixture-subject",
                            "COOKIE_IMPORT",
                            null,
                            executor == ExecutorType.BROWSER ? "BROWSER_COOKIE" : "HTTP_COOKIE",
                            false,
                            null,
                            null,
                            false,
                            site.version()));
            assertThatThrownBy(() -> checkins.importCandidate(
                            Long.parseLong(account.id()),
                            7002,
                            new CookieImport("https://signin.example.test", "session=fixture-session", null)))
                    .isInstanceOf(com.astral.common.exception.BusinessException.class)
                    .hasMessageContaining("请先发布站点的操作流程");
            var unchanged = checkins.account(Long.parseLong(account.id()));
            assertThat(unchanged.hasCookie()).isFalse();
            assertThat(unchanged.version()).isEqualTo(account.version());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM checkin_auth_attempt", Long.class))
                    .isZero();
        }
    }

    private void seedValidSession(String siteId, String accountId) {
        seedPublishedWorkflow(siteId);
        jdbc.update("UPDATE checkin_site SET enabled=TRUE WHERE id=?", Long.parseLong(siteId));
        jdbc.update("""
                UPDATE checkin_account SET cookie_jar_cipher='fixture-cookie',access_token_cipher='fixture-access',
                  refresh_token_cipher='fixture-refresh',session_health='VALID',credential_version=1,
                  refresh_epoch=1,session_generation=1,auth_generation=1,token_expires_at=CURRENT_TIMESTAMP,
                  next_refresh_at=CURRENT_TIMESTAMP,refresh_owner='fixture-owner',refresh_lease_until=CURRENT_TIMESTAMP,
                  last_verified_at=CURRENT_TIMESTAMP WHERE id=?
                """, Long.parseLong(accountId));
    }

    private void seedPublishedWorkflow(String siteId) {
        jdbc.update("""
                INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,
                  input_schema_json,capabilities_json,content_hash,version,create_time,update_time)
                VALUES(42,?,1,'PUBLISHED','HTTP','{}','{}','[]',?,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, Long.parseLong(siteId), "0".repeat(64));
        jdbc.update("UPDATE checkin_site SET published_workflow_id=42 WHERE id=?", Long.parseLong(siteId));
    }

    private AccountView createAfterBarrier(
            long actor, CheckinDtos.SiteView site, String label, CountDownLatch ready, CountDownLatch start)
            throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("latch timeout");
        return checkins.createAccount(actor, createAccount(site.id(), site.version(), label));
    }

    @Test
    void cookieImportVerificationEmitsAuthorizationCompletedOutboxForWaitingAuthWake() {
        long actor = 7002;
        var site = checkins.createSite(actor, createSite("wake-site"));
        var account = checkins.createAccount(actor, createAccount(site.id(), site.version(), "wake-account"));
        seedPublishedWorkflow(site.id());
        var attempt = checkins.importCandidate(
                Long.parseLong(account.id()),
                actor,
                new CookieImport("https://signin.example.test", "session=fixture-session", null));
        assertThat(attempt.state()).isEqualTo("VERIFIED");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_outbox WHERE event_type='checkinAuthorizationCompleted'", Long.class))
                .isEqualTo(1L);
        String payloadJson = jdbc.queryForObject(
                "SELECT payload_json::text FROM job_outbox WHERE event_type='checkinAuthorizationCompleted'",
                String.class);
        java.util.Map<String, Object> payload = new tools.jackson.databind.json.JsonMapper()
                .readValue(payloadJson, new tools.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {});
        assertThat(payload.get("siteId")).isEqualTo(site.id());
        assertThat(payload.get("accountId")).isEqualTo(account.id());
        assertThat(payload.get("subject")).isEqualTo("fixture-subject");
        assertThat(payload.get("result")).isEqualTo("VERIFIED");
        assertThat(payload.get("credentialVersion"))
                .isEqualTo(Long.toString(jdbc.queryForObject(
                        "SELECT credential_version FROM checkin_account WHERE id=?",
                        Long.class,
                        Long.parseLong(account.id()))));
        assertThat(payload.get("businessDate"))
                .isEqualTo(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
                        .toString());
        var wake = new CheckinAuthorizationWakePolicy().resolve("checkinAuthorizationCompleted", payload);
        assertThat(wake).isPresent();
        assertThat(wake.get().businessKey())
                .isEqualTo("CHECKIN:" + site.id() + ":" + account.id() + ":" + payload.get("businessDate"));
    }

    private static CreateSite createSite(String code) {
        return siteInput(code, List.of("https://signin.example.test"), "00:00:00");
    }

    private static CreateSite siteInput(String code, List<String> origins, String resetAt) {
        return new CreateSite(
                code,
                "Fixture site",
                "https://signin.example.test",
                origins,
                SiteTemplate.BUTTON_REWARD,
                ExecutorType.HTTP,
                "Asia/Shanghai",
                resetAt);
    }

    private static CheckinDtos.UpdateSite siteUpdate(
            String name, String baseUrl, List<String> origins, String resetAt, int version) {
        return new CheckinDtos.UpdateSite(
                name,
                baseUrl,
                origins,
                SiteTemplate.BUTTON_REWARD,
                ExecutorType.HTTP,
                "Asia/Shanghai",
                resetAt,
                version);
    }

    private static CreateAccount createAccount(String siteId, int expectedVersion, String label) {
        return new CreateAccount(
                siteId,
                label,
                "fixture-subject",
                "COOKIE_IMPORT",
                null,
                "HTTP_COOKIE",
                false,
                null,
                null,
                false,
                expectedVersion);
    }

    private static final class TestVerifier implements SiteSessionVerifier {
        @Override
        public String type() {
            return "HTTP_COOKIE";
        }

        @Override
        public String verifySubject(
                CheckinPersistence.CheckinSite site,
                java.net.URI origin,
                List<CheckinDtos.CookieEntry> candidate,
                ProxyRoute route,
                Runnable beforeNetwork,
                Duration timeout) {
            beforeNetwork.run();
            return "fixture-subject";
        }
    }

    private static final class TestHandler implements JobHandler {
        private final String handlerType;

        private TestHandler(String handlerType) {
            this.handlerType = handlerType;
        }

        @Override
        public String type() {
            return handlerType;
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
