package com.astral.server.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.SysPlugin;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.SequenceConfigMapper;
import com.astral.dao.mapper.SequenceSegmentMapper;
import com.astral.dao.mapper.SysPluginMapper;
import com.astral.schema.PostgresIndexCatalogValidator.Status;
import com.astral.schema.PostgresSchemaCatalog;
import com.astral.schema.TableSchema;
import com.astral.sequence.config.EntityIdSequenceProvider;
import com.astral.sequence.config.SequenceAutoConfiguration;
import com.astral.sequence.generator.SegmentGenerator;
import com.astral.sequence.service.SequenceAsyncWriter;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.mapping.Environment;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Tests the v5.1 persistence contract against an explicitly selected disposable PostgreSQL. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobSchemaPersistenceTest {
    @Test
    @ResourceLock("java.util.TimeZone.default")
    void utcEntitiesShareDatabaseTransactionTimeAcrossJvmAndSessionZones() throws Exception {
        TimeZone previous = TimeZone.getDefault();
        try (Fixture fixture = new Fixture()) {
            var mapper = fixture.session.getMapper(JobDefinitionMapper.class);
            var legacyMapper = fixture.session.getMapper(SysPluginMapper.class);
            fixture.transaction.executeWithoutResult(status -> {
                fixture.jdbc.execute("SET LOCAL TIME ZONE 'Pacific/Honolulu'");
                LocalDateTime expected =
                        fixture.jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
                JobDefinition first = definition("zone-one");
                mapper.insert(first);
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
                fixture.jdbc.execute("SET LOCAL TIME ZONE 'Asia/Tokyo'");
                JobDefinition second = definition("zone-two");
                mapper.insert(second);
                for (JobDefinition row : new JobDefinition[] {first, second}) {
                    var saved = mapper.selectById(row.getId());
                    assertEquals(expected, saved.getCreateTime());
                    assertEquals(expected, saved.getUpdateTime());
                    assertTrue(saved.getId() > 1_000_000);
                }
                first.setUpdateTime(LocalDateTime.of(2000, 1, 1, 0, 0));
                first.setName("Updated by mapper");
                mapper.updateById(first);
                assertEquals(expected, mapper.selectById(first.getId()).getUpdateTime());

                LocalDateTime localBefore = LocalDateTime.now().minusSeconds(1);
                var legacy = new SysPlugin();
                legacy.setPluginId("legacy-clock");
                legacy.setEnabled(1);
                legacyMapper.insert(legacy);
                LocalDateTime localAfter = LocalDateTime.now().plusSeconds(1);
                var persistedLegacy = legacyMapper.selectById(legacy.getId());
                assertFalse(persistedLegacy.getUpdateTime().isBefore(localBefore));
                assertFalse(persistedLegacy.getUpdateTime().isAfter(localAfter));
            });
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test
    void unboundAccountCannotCommitButCanBeCompletedWithinTheSameTransaction() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection()) {
            connection.createStatement().execute("""
                    INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,
                      executor_type,business_timezone,day_reset_at,create_time,update_time)
                    VALUES(101,'fixture','Fixture','https://fixture.invalid','[]','CUSTOM','HTTP','UTC','00:00:00',
                      CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    """);
            connection.setAutoCommit(false);
            insertAccount(connection);
            SQLException failure = assertThrows(SQLException.class, connection::commit);
            assertEquals("23514", failure.getSQLState());
            connection.rollback();
            insertAccount(connection);
            connection.createStatement().execute("""
                    INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,params_json,
                      create_time,update_time)
                    VALUES(301,'account:201','Fixture','checkin','CHECKIN','{"accountId":"201"}',
                      CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC');
                    UPDATE checkin_account SET job_definition_id=301 WHERE id=201
                    """);
            connection.commit();
            try (var rows = connection
                    .createStatement()
                    .executeQuery("SELECT job_definition_id FROM checkin_account WHERE id=201")) {
                assertTrue(rows.next());
                assertEquals(301, rows.getLong(1));
            }
            connection.createStatement().execute("""
                    UPDATE job_definition SET params_json='{"accountId":"999"}' WHERE id=301
                    """);
            SQLException reverseFailure = assertThrows(SQLException.class, connection::commit);
            assertEquals("23514", reverseFailure.getSQLState());
            connection.rollback();
        }
    }

    @Test
    void catalogVerifiesAllTablesAndDetectsIndexPredicateOrderAndFunctionChanges() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection()) {
            var catalog = new PostgresSchemaCatalog();
            var schemas = new LinkedHashMap<String, TableSchema>();
            var resolver = new PathMatchingResourcePatternResolver();
            var mapper = JsonMapper.builder().build();
            for (String pattern : new String[] {"classpath*:schema/job_*.json", "classpath*:schema/checkin_*.json"}) {
                for (var resource : resolver.getResources(pattern)) {
                    try (var input = resource.getInputStream()) {
                        var schema = mapper.readValue(input, TableSchema.class);
                        assertEquals(null, schemas.putIfAbsent(schema.getTableName(), schema), resource::toString);
                    }
                }
            }
            assertEquals(34, schemas.size());
            assertEquals(
                    schemas.keySet(),
                    Set.copyOf(fixture.jdbc.queryForList(
                            "SELECT table_name FROM information_schema.tables WHERE table_schema=current_schema() AND (table_name LIKE 'job_%' OR table_name LIKE 'checkin_%')",
                            String.class)));
            for (var schema : schemas.values()) {
                var report = catalog.inspect(connection, schema);
                assertTrue(report.conformant(), report::toString);
            }
            assertEquals(6, fixture.jdbc.queryForObject("""
                    SELECT numeric_scale FROM information_schema.columns
                    WHERE table_schema=current_schema() AND table_name='job_resource' AND column_name='tokens'
                    """, Integer.class));
            var execution = schemas.get("job_execution");
            fixture.jdbc.execute("""
                    DROP INDEX idx_job_execution_ready;
                    CREATE INDEX idx_job_execution_ready ON job_execution(effective_priority ASC,scheduled_for,id)
                    WHERE state='RUNNING'
                    """);
            var changed = catalog.inspect(connection, execution);
            assertFalse(changed.conformant());
            assertEquals(
                    Status.MISMATCH,
                    changed.indexes().stream()
                            .filter(f -> f.indexName().equals("idx_job_execution_ready"))
                            .findFirst()
                            .orElseThrow()
                            .status());
            fixture.jdbc.execute("""
                    DROP INDEX idx_job_execution_ready;
                    CREATE INDEX idx_job_execution_ready ON job_execution(effective_priority DESC,scheduled_for,id)
                    WHERE lower(state)='ready'
                    """);
            var unsupported = catalog.inspect(connection, execution).indexes().stream()
                    .filter(f -> f.indexName().equals("idx_job_execution_ready"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(Status.UNSUPPORTED, unsupported.status());
            assertTrue(unsupported.originalPredicate().contains("lower"));
            fixture.jdbc.execute("DROP INDEX idx_job_execution_ready");
            assertEquals(
                    Status.MISSING,
                    catalog.inspect(connection, execution).indexes().stream()
                            .filter(f -> f.indexName().equals("idx_job_execution_ready"))
                            .findFirst()
                            .orElseThrow()
                            .status());
            fixture.jdbc.execute("""
                    CREATE OR REPLACE FUNCTION checkin_assert_definition_binding(definition_key bigint) RETURNS void
                    LANGUAGE plpgsql AS $tampered$ BEGIN RETURN; END; $tampered$
                    """);
            var account = catalog.inspect(connection, schemas.get("checkin_account"));
            assertFalse(account.conformant());
            assertEquals(
                    Status.MISMATCH,
                    account.constraints().stream()
                            .filter(f -> f.name().equals("ct_checkin_account_job_binding"))
                            .findFirst()
                            .orElseThrow()
                            .status());
            var definition = catalog.inspect(connection, schemas.get("job_definition"));
            assertEquals(
                    Status.MISMATCH,
                    definition.constraints().stream()
                            .filter(f -> f.name().equals("ct_job_definition_checkin_binding"))
                            .findFirst()
                            .orElseThrow()
                            .status());
        }
    }

    @Test
    void checkConstraintsRejectProxyMismatchesAndUnverifiedDailyResults() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection()) {
            try (var statement = connection.createStatement()) {
                SQLException proxy = assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,
                          executor_type,business_timezone,day_reset_at,default_use_proxy_pool,create_time,update_time)
                        VALUES(101,'fixture','Fixture','https://fixture.invalid','[]','CUSTOM','HTTP','UTC','00:00:00',
                          true,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                        """));
                assertEquals("23514", proxy.getSQLState());
                SQLException daily = assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO checkin_daily_result(id,site_id,account_id,business_date,verified_at,status,
                          execution_ref,remote_subject,retention_source,retention_version,evidence_json,create_time)
                        VALUES(501,101,201,DATE '2026-11-19',CURRENT_TIMESTAMP AT TIME ZONE 'UTC','FAILED',
                          'fixture','fixture-subject','GLOBAL',1,'{}',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                        """));
                assertEquals("23514", daily.getSQLState());
                SQLException route = assertThrows(SQLException.class, () -> statement.execute("""
                        INSERT INTO checkin_proxy_lease(id,account_id,group_id,node_id,scope,scope_ref,state,
                          session_generation,last_used_at,create_time)
                        VALUES(601,201,701,801,'SESSION','201:wrong','ACTIVE',1,
                          CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                        """));
                assertEquals("23514", route.getSQLState());
            }
        }
    }

    @Test
    void catalogRejectsFunctionExecutionAttributeDriftWithoutBodyChanges() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection();
                var input = getClass().getResourceAsStream("/schema/checkin_account.json")) {
            var schema = JsonMapper.builder().build().readValue(input, TableSchema.class);
            var catalog = new PostgresSchemaCatalog();
            var initial = catalog.inspect(connection, schema);
            assertTrue(initial.conformant(), initial::toString);
            String[][] changes = {
                {
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) SECURITY DEFINER",
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) SECURITY INVOKER"
                },
                {
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) SET search_path TO pg_catalog",
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) RESET search_path"
                },
                {
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) IMMUTABLE",
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) VOLATILE"
                },
                {
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) RETURNS NULL ON NULL INPUT",
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) CALLED ON NULL INPUT"
                },
                {
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) PARALLEL SAFE",
                    "ALTER FUNCTION checkin_assert_definition_binding(bigint) PARALLEL UNSAFE"
                }
            };
            for (String[] change : changes) {
                fixture.jdbc.execute(change[0]);
                var report = catalog.inspect(connection, schema);
                assertEquals(
                        Status.MISMATCH,
                        report.constraints().stream()
                                .filter(f -> f.name().equals("ct_checkin_account_job_binding"))
                                .findFirst()
                                .orElseThrow()
                                .status(),
                        change[0]);
                fixture.jdbc.execute(change[1]);
                assertTrue(catalog.inspect(connection, schema).conformant(), change[1]);
            }
        }
    }

    @Test
    void catalogRejectsCoverageProjectionAppendGuardAndTriggerDrift() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection();
                var input = getClass().getResourceAsStream("/schema/checkin_account.json")) {
            var schema = JsonMapper.builder().build().readValue(input, TableSchema.class);
            var catalog = new PostgresSchemaCatalog();
            var initial = catalog.inspect(connection, schema);
            assertTrue(initial.conformant(), initial::toString);
            String[][] changes = {
                {
                    "ALTER FUNCTION checkin_coverage_proj_account(checkin_account) SECURITY DEFINER",
                    "ALTER FUNCTION checkin_coverage_proj_account(checkin_account) SECURITY INVOKER"
                },
                {
                    "ALTER FUNCTION checkin_coverage_capture_append(text,text,bigint,bigint,text,text) SECURITY DEFINER",
                    "ALTER FUNCTION checkin_coverage_capture_append(text,text,bigint,bigint,text,text) SECURITY INVOKER"
                },
                {
                    "ALTER FUNCTION checkin_coverage_source_guard() SECURITY DEFINER",
                    "ALTER FUNCTION checkin_coverage_source_guard() SECURITY INVOKER"
                }
            };
            for (String[] change : changes) {
                fixture.jdbc.execute(change[0]);
                var changed = catalog.inspect(connection, schema);
                assertFalse(changed.conformant(), change[0]);
                assertTrue(changed.constraints().stream()
                        .anyMatch(finding -> finding.name().startsWith("trg_cov_checkin_account_")
                                && finding.status() == Status.MISMATCH));
                fixture.jdbc.execute(change[1]);
                assertTrue(catalog.inspect(connection, schema).conformant(), change[1]);
            }
            fixture.jdbc.execute("ALTER TABLE checkin_account DISABLE TRIGGER trg_cov_checkin_account_upd");
            assertFalse(catalog.inspect(connection, schema).conformant());
            fixture.jdbc.execute("ALTER TABLE checkin_account ENABLE TRIGGER trg_cov_checkin_account_upd");
            fixture.jdbc.execute("DROP TRIGGER trg_cov_checkin_account_del ON checkin_account");
            assertEquals(
                    Status.MISSING,
                    catalog.inspect(connection, schema).constraints().stream()
                            .filter(finding -> finding.name().equals("trg_cov_checkin_account_del"))
                            .findFirst()
                            .orElseThrow()
                            .status());
        }
    }

    @Test
    void catalogDetectsMissingAndSemanticallyDifferentInlineUniqueConstraints() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection()) {
            var schema = JsonMapper.builder().build().readValue("""
                    {"tableName":"catalog_unique_fixture","fields":[
                      {"columnName":"code","fieldName":"code","jdbcType":"VARCHAR","isUnique":true}
                    ]}
                    """, TableSchema.class);
            var catalog = new PostgresSchemaCatalog();
            fixture.jdbc.execute("CREATE TABLE catalog_unique_fixture(code varchar(255))");
            assertFalse(catalog.inspect(connection, schema).conformant(), "missing field UNIQUE must be reported");
            fixture.jdbc.execute("ALTER TABLE catalog_unique_fixture ADD CONSTRAINT unique_code UNIQUE(code)");
            assertTrue(catalog.inspect(connection, schema).conformant());
            fixture.jdbc.execute("ALTER TABLE catalog_unique_fixture DROP CONSTRAINT unique_code");
            fixture.jdbc.execute(
                    "ALTER TABLE catalog_unique_fixture ADD CONSTRAINT unique_code UNIQUE NULLS NOT DISTINCT(code)");
            assertFalse(catalog.inspect(connection, schema).conformant(), "NULL equality changes the constraint");
            fixture.jdbc.execute("ALTER TABLE catalog_unique_fixture DROP CONSTRAINT unique_code");
            fixture.jdbc.execute(
                    "ALTER TABLE catalog_unique_fixture ADD CONSTRAINT unique_code UNIQUE(code) DEFERRABLE INITIALLY DEFERRED");
            assertFalse(catalog.inspect(connection, schema).conformant(), "deferred checking changes the constraint");
        }
    }

    @Test
    void catalogRejectsIndexCollationThatDiffersFromTheColumn() throws Exception {
        try (Fixture fixture = new Fixture();
                Connection connection = fixture.source.getConnection()) {
            var schema = JsonMapper.builder().build().readValue("""
                    {"tableName":"catalog_collation_fixture","fields":[
                      {"columnName":"code","fieldName":"code","jdbcType":"VARCHAR"}
                    ],"indexes":[{"indexName":"idx_collation_fixture","columns":["code"]}]}
                    """, TableSchema.class);
            var catalog = new PostgresSchemaCatalog();
            fixture.jdbc.execute("CREATE TABLE catalog_collation_fixture(code varchar(255) COLLATE \"C\")");
            fixture.jdbc.execute("CREATE INDEX idx_collation_fixture ON catalog_collation_fixture(code)");
            assertTrue(catalog.inspect(connection, schema).conformant());
            fixture.jdbc.execute("DROP INDEX idx_collation_fixture");
            fixture.jdbc.execute(
                    "CREATE INDEX idx_collation_fixture ON catalog_collation_fixture(code COLLATE \"POSIX\")");
            assertEquals(
                    Status.UNSUPPORTED,
                    catalog.inspect(connection, schema).indexes().getFirst().status());
        }
    }

    private static void insertAccount(Connection connection) throws SQLException {
        connection.createStatement().execute("""
                INSERT INTO checkin_account(id,site_id,label,auth_type,site_adapter_type,create_time,update_time)
                VALUES(201,101,'fixture','COOKIE','CUSTOM',CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                  CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                """);
    }

    private static JobDefinition definition(String code) {
        var row = new JobDefinition();
        row.setJobCode(code);
        row.setName(code);
        row.setOwnerNamespace("fixture");
        row.setHandlerType("READ_ONLY_FIXTURE");
        return row;
    }

    private static MybatisConfiguration configuration(DataSource source) {
        var configuration = new MybatisConfiguration();
        configuration.setEnvironment(new Environment("fixture", new SpringManagedTransactionFactory(), source));
        configuration.setMapUnderscoreToCamelCase(true);
        return configuration;
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema =
                "job_audit_" + UUID.randomUUID().toString().replace("-", "");
        private final JdbcTemplate admin;
        private final DriverManagerDataSource source;
        private final JdbcTemplate jdbc;
        private final TransactionTemplate transaction;
        private final SegmentGenerator generator;
        private final SqlSessionTemplate session;

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            try {
                var flyway = Flyway.configure()
                        .dataSource(url, "astral_audit", "")
                        .locations("classpath:db/migration")
                        .schemas(schema)
                        .defaultSchema(schema)
                        .placeholderReplacement(false)
                        .callbacks(new HistoricalSeedCompatibilityCallback())
                        .load();
                flyway.migrate();
                flyway.validate();
                assertEquals(0, flyway.migrate().migrationsExecuted);
                source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
                var sequenceConfig = configuration(source);
                sequenceConfig.addMapper(SequenceConfigMapper.class);
                sequenceConfig.addMapper(SequenceSegmentMapper.class);
                var sequenceSession =
                        new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(sequenceConfig));
                var ids = new EntityIdSequenceProvider(url);
                generator = new SegmentGenerator(
                        sequenceSession.getMapper(SequenceSegmentMapper.class),
                        sequenceSession.getMapper(SequenceConfigMapper.class),
                        ids);
                var businessConfig = configuration(source);
                GlobalConfigUtils.setGlobalConfig(
                        businessConfig,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new SequenceAutoConfiguration()
                                        .metaObjectHandler(generator, ids, mock(SequenceAsyncWriter.class), jdbc)));
                businessConfig.addMapper(JobDefinitionMapper.class);
                businessConfig.addMapper(SysPluginMapper.class);
                session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(businessConfig));
                assertNotNull(session);
            } catch (RuntimeException | AssertionError failure) {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                throw failure;
            }
        }

        @Override
        public void close() {
            generator.shutdownPreloadExecutor();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
