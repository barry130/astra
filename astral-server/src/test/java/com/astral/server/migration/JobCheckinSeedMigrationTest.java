package com.astral.server.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.job.execution.ExecutionState;
import com.astral.job.schedule.ConcurrencyPolicy;
import com.astral.job.schedule.MisfirePolicy;
import com.astral.job.schedule.TriggerType;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Executes the actual migration against disposable PostgreSQL schemas, never an application database. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobCheckinSeedMigrationTest {
    private static final String SCRIPT = "db/migration/V20261120001__job_checkin_seeds.sql";
    private static final List<String> TABLES = List.of("sys_dict_type", "sys_dict_data", "sys_permission", "sys_menu");

    private static String maxIdSql(String table) {
        return switch (table) {
            case "sys_dict_type" -> "SELECT max(id) FROM sys_dict_type";
            case "sys_dict_data" -> "SELECT max(id) FROM sys_dict_data";
            case "sys_permission" -> "SELECT max(id) FROM sys_permission";
            case "sys_menu" -> "SELECT max(id) FROM sys_menu";
            default -> throw new IllegalArgumentException("Unknown seeded table");
        };
    }

    @Test
    void freshMigrationCoversRuntimeEnumsAndIndependentNavigation() throws Exception {
        try (Fixture f = new Fixture()) {
            f.flyway(null).migrate();
            f.flyway(null).validate();
            assertEquals(0, f.flyway(null).migrate().migrationsExecuted);
            assertValues(f, "job_execution_state", ExecutionState.values());
            assertValues(f, "job_trigger_type", TriggerType.values());
            assertValues(f, "job_concurrency_policy", ConcurrencyPolicy.values());
            assertValues(f, "job_misfire_policy", MisfirePolicy.values());
            assertEquals(
                    50,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_dict_type WHERE dict_code LIKE 'job_%' OR dict_code LIKE 'checkin_%'",
                            Integer.class));
            assertEquals(
                    Set.of("HTTP", "HTTPS", "SOCKS5", "VLESS", "HYSTERIA2"),
                    Set.copyOf(f.jdbc.queryForList(
                            "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code='checkin_proxy_scheme'",
                            String.class)));
            assertEquals(
                    Set.of("ROUND_ROBIN", "WEIGHTED_RANDOM", "LOWEST_LATENCY"),
                    Set.copyOf(f.jdbc.queryForList(
                            "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code='checkin_proxy_strategy'",
                            String.class)));
            assertEquals(
                    Set.of("SYSTEM_RETENTION", "QT_RECOMMEND_EMPTY_TAG_CLEANUP"),
                    Set.copyOf(f.jdbc.queryForList(
                            "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code='job_handler_type'",
                            String.class)));
            assertEquals(
                    32,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_permission WHERE domain IN ('job','checkin')", Integer.class));
            assertEquals(
                    "admin:job:definition:view",
                    f.jdbc.queryForObject("SELECT permission FROM sys_menu WHERE path='/dashboard/job'", String.class));
            assertEquals(
                    "定时任务",
                    f.jdbc.queryForObject("SELECT name FROM sys_menu WHERE path='/dashboard/job'", String.class));
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_menu WHERE path='/dashboard/plugin/checkin'", Integer.class));
            assertEquals(
                    0,
                    f.jdbc.queryForObject("SELECT count(*) FROM sys_plugin WHERE plugin_id='checkin'", Integer.class));
            assertEquals(
                    Set.of("ALLOW", "DENY"),
                    Set.copyOf(f.jdbc.queryForList(
                            "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code='job_calendar_date_action'",
                            String.class)));
            assertEquals(
                    Set.of("HTTP", "BROWSER", "ACCOUNT", "SITE", "ORIGIN", "CIRCUIT"),
                    Set.copyOf(f.jdbc.queryForList(
                            "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code='job_resource_kind'",
                            String.class)));
            assertEquals(
                    24,
                    f.jdbc.queryForObject(
                            "SELECT max_concurrent FROM job_resource WHERE resource_key='global:http'", Integer.class));
            assertEquals(
                    4,
                    f.jdbc.queryForObject(
                            "SELECT max_concurrent FROM job_resource WHERE resource_key='global:browser'",
                            Integer.class));
            assertEquals(
                    4,
                    f.jdbc.queryForObject(
                            "SELECT max_concurrent FROM job_resource WHERE resource_key='global:reconcile:http'",
                            Integer.class));
            assertEquals(
                    2,
                    f.jdbc.queryForObject(
                            "SELECT max_concurrent FROM job_resource WHERE resource_key='global:reconcile:browser'",
                            Integer.class));
            assertTrue(f.jdbc.queryForObject(
                            "SELECT max_value FROM sequence_segment WHERE biz_key='job_resource_id'", Long.class)
                    > f.jdbc.queryForObject("SELECT max(id) FROM job_resource", Long.class));
            assertHighWater(f);
        }
    }

    @Test
    void upgradePreservesCustomizationsAndRolesAndSkipsAllPreviouslyLeasedIds() throws Exception {
        try (Fixture f = new Fixture()) {
            f.jdbc.execute(
                    "INSERT INTO sys_dict_type(id,dict_code,dict_name,status) VALUES(800001,'job_execution_state','Custom type',0)");
            f.jdbc.execute(
                    "INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status) VALUES(800001,800001,'READY','Custom ready',99,0)");
            f.jdbc.execute(
                    "INSERT INTO sys_permission(id,permission_code,permission_name,domain,type,status) VALUES(800001,'admin:checkin:site:view','Custom permission','checkin',4,0)");
            f.jdbc.execute(
                    "INSERT INTO sys_menu(id,parent_id,name,path,visible,type) VALUES(800001,0,'Custom jobs','/dashboard/job',0,1)");
            f.jdbc.execute("INSERT INTO sys_plugin(id,plugin_id,enabled) VALUES(800001,'checkin',0)");
            List<Map<String, Object>> roles = f.jdbc.queryForList("SELECT * FROM sys_role_permission ORDER BY id");
            for (String table : TABLES) {
                f.jdbc.update(
                        "INSERT INTO sequence_segment(biz_key,min_value,max_value,current_max_value,step,version) VALUES(?,1,9000000,9000000,1000,41) ON CONFLICT(biz_key) DO UPDATE SET max_value=9000000,version=41",
                        table + "_id");
            }
            f.replay();
            assertEquals(
                    "Custom ready",
                    f.jdbc.queryForObject("SELECT dict_label FROM sys_dict_data WHERE id=800001", String.class));
            assertEquals(0, f.jdbc.queryForObject("SELECT status FROM sys_dict_type WHERE id=800001", Integer.class));
            assertEquals(
                    "Custom permission",
                    f.jdbc.queryForObject("SELECT permission_name FROM sys_permission WHERE id=800001", String.class));
            assertEquals(
                    "Custom jobs", f.jdbc.queryForObject("SELECT name FROM sys_menu WHERE id=800001", String.class));
            assertEquals(
                    0,
                    f.jdbc.queryForObject("SELECT enabled FROM sys_plugin WHERE plugin_id='checkin'", Integer.class));
            assertEquals(roles, f.jdbc.queryForList("SELECT * FROM sys_role_permission ORDER BY id"));
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_dict_type WHERE (dict_code LIKE 'job_%' OR dict_code LIKE 'checkin_%') AND id<>800001 AND id<=9000000",
                            Integer.class));
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE (t.dict_code LIKE 'job_%' OR t.dict_code LIKE 'checkin_%') AND d.id<>800001 AND d.id<=9000000",
                            Integer.class));
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_permission WHERE domain IN ('job','checkin') AND id<>800001 AND id<=9000000",
                            Integer.class));
            // Same optimistic allocation predicate as SequenceSegmentMapper: stale readers must lose.
            assertEquals(
                    0,
                    f.jdbc.update(
                            "UPDATE sequence_segment SET max_value=max_value+1000,version=version+1 WHERE biz_key='sys_dict_data_id' AND version=41"));
            long nextStart = f.jdbc.queryForObject(
                    "SELECT max_value+1 FROM sequence_segment WHERE biz_key='sys_dict_data_id'", Long.class);
            assertTrue(nextStart > f.jdbc.queryForObject("SELECT max(id) FROM sys_dict_data", Long.class));
            // A node may still insert any previously leased ID after the migration commits.
            f.jdbc.execute(
                    "INSERT INTO sys_dict_type(id,dict_code,dict_name) VALUES(8999999,'leased_fixture','Cached segment insert')");
            List<Map<String, Object>> before = snapshot(f);
            f.replay();
            assertEquals(before, snapshot(f));
            assertHighWater(f);
        }
    }

    @Test
    void targetAndSequenceLocksAreTransactionalAndRollbackLeavesNoSeeds() throws Exception {
        try (Fixture f = new Fixture();
                Connection migration = f.source.getConnection();
                Connection writer = f.source.getConnection()) {
            migration.setAutoCommit(false);
            migration.createStatement().execute(f.sql);
            writer.createStatement().execute("SET lock_timeout='150ms'");
            for (String table : TABLES) {
                String safeTable = SqlIdentifiers.requireSafe(table);
                SQLException targetLock = assertThrows(
                        SQLException.class,
                        () -> writer.createStatement()
                                .execute(String.format("LOCK TABLE %s IN ROW EXCLUSIVE MODE", safeTable)));
                // LOCK TABLE needs an explicit transaction, so use an UPDATE for the actual writer below.
                assertEquals("25P01", targetLock.getSQLState());
                SQLException blocked = assertThrows(
                        SQLException.class,
                        () -> writer.createStatement()
                                .execute(String.format("UPDATE %s SET id=id WHERE false", safeTable)));
                assertEquals("55P03", blocked.getSQLState());
            }
            SQLException segmentBlocked = assertThrows(
                    SQLException.class,
                    () -> writer.createStatement()
                            .execute(
                                    "UPDATE sequence_segment SET max_value=max_value+1000 WHERE biz_key='sys_dict_data_id'"));
            assertEquals("55P03", segmentBlocked.getSQLState());
            migration.rollback();
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT count(*) FROM sys_dict_type WHERE dict_code='job_execution_state'", Integer.class));
            // Reverse ordering: allocator owns the row first, migration cannot bypass it.
            writer.setAutoCommit(false);
            writer.createStatement()
                    .execute("SELECT id FROM sequence_segment WHERE biz_key='sys_dict_data_id' FOR UPDATE");
            migration.createStatement().execute("SET LOCAL lock_timeout='150ms'");
            SQLException blockedMigration = assertThrows(
                    SQLException.class, () -> migration.createStatement().execute(f.sql));
            assertEquals("55P03", blockedMigration.getSQLState());
            migration.rollback();
            writer.rollback();
            f.replay();
            assertHighWater(f);
        }
    }

    @Test
    void additiveRuntimeSeedsPreserveCustomResourcesAndSkipCachedSegments() throws Exception {
        try (Fixture f = new Fixture()) {
            f.flyway("20261120001").migrate();
            f.jdbc.execute(
                    "INSERT INTO sys_dict_type(id,dict_code,dict_name,status) VALUES(800002,'job_actor_type','Custom actors',0)");
            f.jdbc.execute(
                    "INSERT INTO sys_dict_data(id,dict_type_id,dict_value,dict_label,dict_sort,status) VALUES(800002,800002,'ADMIN','Custom admin',99,0)");
            f.jdbc.execute(
                    "INSERT INTO job_resource(id,resource_key,kind,max_concurrent,enabled,version,create_time,update_time) VALUES(800002,'global:http','HTTP',7,false,8,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')");
            for (String table : List.of("sys_dict_type", "sys_dict_data", "job_resource")) {
                f.jdbc.update(
                        "INSERT INTO sequence_segment(biz_key,min_value,max_value,current_max_value,step,version) VALUES(?,1,12000000,12000000,1000,67) ON CONFLICT(biz_key) DO UPDATE SET max_value=12000000,version=67",
                        table + "_id");
            }
            assertEquals(1, f.flyway("20261120002").migrate().migrationsExecuted);
            assertEquals(
                    "Custom admin",
                    f.jdbc.queryForObject("SELECT dict_label FROM sys_dict_data WHERE id=800002", String.class));
            assertEquals(0, f.jdbc.queryForObject("SELECT status FROM sys_dict_type WHERE id=800002", Integer.class));
            assertEquals(
                    7, f.jdbc.queryForObject("SELECT max_concurrent FROM job_resource WHERE id=800002", Integer.class));
            assertFalse(f.jdbc.queryForObject("SELECT enabled FROM job_resource WHERE id=800002", Boolean.class));
            assertEquals(8, f.jdbc.queryForObject("SELECT version FROM job_resource WHERE id=800002", Integer.class));
            assertTrue(
                    f.jdbc.queryForObject("SELECT id FROM job_resource WHERE resource_key='global:browser'", Long.class)
                            > 12000000);
            for (String table : List.of("sys_dict_type", "sys_dict_data", "job_resource")) {
                assertEquals(
                        0,
                        f.jdbc.update(
                                "UPDATE sequence_segment SET max_value=max_value+1000,version=version+1 WHERE biz_key=? AND version=67",
                                table + "_id"));
            }
            f.jdbc.execute(
                    "INSERT INTO job_resource(id,resource_key,kind,max_concurrent,create_time,update_time) VALUES(11999999,'cached:resource','HTTP',1,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')");
            var before = snapshot(f);
            var resources = f.jdbc.queryForList("SELECT * FROM job_resource ORDER BY id");
            try (var input = new ClassPathResource(
                            "db/migration/V20261120002__job_runtime_resources_and_dictionaries.sql")
                    .getInputStream()) {
                f.jdbc.execute(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            assertEquals(before, snapshot(f));
            assertEquals(resources, f.jdbc.queryForList("SELECT * FROM job_resource ORDER BY id"));
        }
    }

    @Test
    void circuitUpgradePreservesLegacyOwnershipAndAllocatesBeyondLeasedDictionaryIds() throws Exception {
        try (Fixture f = new Fixture()) {
            f.flyway("20261120003").migrate();
            f.jdbc.execute("""
                    INSERT INTO job_circuit(id,circuit_key,policy_version,create_time,update_time)
                    VALUES(800003,'legacy:unbound',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            f.jdbc.update(
                    "UPDATE sequence_segment SET max_value=15000000,current_max_value=15000000,version=90 WHERE biz_key='sys_dict_data_id'");
            assertEquals(1, f.flyway("20261120004").migrate().migrationsExecuted);
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM job_circuit WHERE id=800003 AND owner_namespace IS NULL AND scope_kind IS NULL AND scope_ref IS NULL AND definition_id IS NULL AND cycle_epoch=1",
                            Integer.class));
            Long circuitValue = f.jdbc.queryForObject(
                    "SELECT d.id FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code='job_resource_kind' AND d.dict_value='CIRCUIT'",
                    Long.class);
            assertTrue(circuitValue > 15000000);
            assertTrue(f.jdbc.queryForObject(
                            "SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id'", Long.class)
                    > circuitValue);
            try (var connection = f.source.getConnection()) {
                SQLException partial = assertThrows(
                        SQLException.class,
                        () -> connection
                                .createStatement()
                                .execute("UPDATE job_circuit SET owner_namespace='system' WHERE id=800003"));
                assertEquals("23514", partial.getSQLState());
                SQLException forgedHost = assertThrows(
                        SQLException.class,
                        () -> connection
                                .createStatement()
                                .execute(
                                        "UPDATE job_circuit SET owner_namespace='checkin',scope_kind='HOST',scope_ref='plugin-owned' WHERE id=800003"));
                assertEquals("23514", forgedHost.getSQLState());
                connection
                        .createStatement()
                        .execute(
                                "UPDATE job_circuit SET owner_namespace='system',scope_kind='HOST',scope_ref='host-owned' WHERE id=800003");
            }
            assertEquals(0, f.flyway("20261120004").migrate().migrationsExecuted);
        }
    }

    @Test
    void protocolUpgradePreservesExistingNodesAndGeneratesMatchingConfigurationField() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.flyway("20261128001").migrate();
            fixture.jdbc.update("""
                    INSERT INTO checkin_proxy_group(id,name,strategy,sticky_scope,enabled,health_policy_json,version,create_time,update_time)
                    VALUES(800001,'protocol-upgrade','ROUND_ROBIN','EXECUTION',FALSE,'{}',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            fixture.jdbc.update("""
                    INSERT INTO checkin_proxy_node(id,group_id,scheme,host,port,weight,enabled,health_state,version,create_time,update_time)
                    VALUES(800002,800001,'HTTP','127.0.0.1',8080,1,FALSE,'DISABLED',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            assertEquals(1, fixture.flyway("20261129001").migrate().migrationsExecuted);
            fixture.flyway("20261129001").validate();
            assertEquals(
                    "HTTP",
                    fixture.jdbc.queryForObject("SELECT scheme FROM checkin_proxy_node WHERE id=800002", String.class));
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM checkin_proxy_node WHERE protocol_config_cipher IS NOT NULL",
                            Integer.class));
            try (var input = getClass().getResourceAsStream("/schema/checkin_proxy_node.json")) {
                var schema = tools.jackson.databind.json.JsonMapper.builder()
                        .build()
                        .readValue(input, com.astral.schema.TableSchema.class);
                String generated = com.astral.schema.SchemaCodeGenerator.generateEntity(schema);
                assertTrue(generated.contains("private String protocolConfigCipher;"));
                java.nio.file.Path output =
                        java.nio.file.Path.of("target", "protocol-codegen", "CheckinProxyNode.java");
                java.nio.file.Files.createDirectories(output.getParent());
                java.nio.file.Files.writeString(output, generated);
            }
            assertEquals(1, fixture.flyway("20261129002").migrate().migrationsExecuted);
            fixture.flyway("20261129002").validate();
            assertEquals(
                    0,
                    fixture.jdbc.queryForObject(
                            "SELECT count(*) FROM checkin_proxy_group WHERE subscription_url_cipher IS NOT NULL OR subscription_preview_cipher IS NOT NULL OR subscription_updated_at IS NOT NULL",
                            Integer.class));
            try (var input = getClass().getResourceAsStream("/schema/checkin_proxy_group.json")) {
                var schema = tools.jackson.databind.json.JsonMapper.builder()
                        .build()
                        .readValue(input, com.astral.schema.TableSchema.class);
                String generated = com.astral.schema.SchemaCodeGenerator.generateEntity(schema);
                assertTrue(generated.contains("private String subscriptionUrlCipher;"));
                assertTrue(generated.contains("private String subscriptionPreviewCipher;"));
                assertTrue(generated.contains("private LocalDateTime subscriptionUpdatedAt;"));
                java.nio.file.Path output =
                        java.nio.file.Path.of("target", "subscription-codegen", "CheckinProxyGroup.java");
                java.nio.file.Files.createDirectories(output.getParent());
                java.nio.file.Files.writeString(output, generated);
            }
            assertEquals(3, fixture.flyway("20261129005").migrate().migrationsExecuted);
            fixture.flyway(null).migrate();
            fixture.flyway(null).validate();
            assertEquals(
                    "HTTP",
                    fixture.jdbc.queryForObject("SELECT scheme FROM checkin_proxy_node WHERE id=800002", String.class));
            assertEquals(1, fixture.jdbc.queryForObject("""
                            SELECT count(*)
                            FROM sys_dict_data d
                            JOIN sys_dict_type t ON t.id=d.dict_type_id
                            WHERE t.dict_code='checkin_proxy_scheme' AND d.dict_value='HYSTERIA2'
                            """, Integer.class));
            assertEquals(0, fixture.flyway(null).migrate().migrationsExecuted);
            for (String table : List.of("checkin_proxy_group", "checkin_proxy_node")) {
                try (var input = getClass().getResourceAsStream("/schema/" + table + ".json")) {
                    var schema = tools.jackson.databind.json.JsonMapper.builder()
                            .build()
                            .readValue(input, com.astral.schema.TableSchema.class);
                    String generated = com.astral.schema.SchemaCodeGenerator.generateEntity(schema);
                    assertTrue(generated.contains("private LocalDateTime deletedAt;"));
                    java.nio.file.Path output =
                            java.nio.file.Path.of("target", "proxy-codegen", schema.getClassName() + ".java");
                    java.nio.file.Files.createDirectories(output.getParent());
                    java.nio.file.Files.writeString(output, generated);
                }
            }
        }
    }

    private static void assertValues(Fixture f, String code, Enum<?>[] values) {
        Set<String> actual = Set.copyOf(f.jdbc.queryForList(
                "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id WHERE t.dict_code=?",
                String.class,
                code));
        assertEquals(Arrays.stream(values).map(Enum::name).collect(Collectors.toSet()), actual);
        assertFalse(actual.isEmpty());
    }

    private static void assertHighWater(Fixture f) {
        for (String table : TABLES) {
            long maximum = f.jdbc.queryForObject(maxIdSql(table), Long.class);
            long boundary = f.jdbc.queryForObject(
                    "SELECT max_value FROM sequence_segment WHERE biz_key=?", Long.class, table + "_id");
            assertTrue(boundary > maximum, table);
        }
    }

    private static List<Map<String, Object>> snapshot(Fixture f) {
        return f.jdbc.queryForList(
                "SELECT 'types' AS kind, to_jsonb(t)::text AS payload FROM sys_dict_type t UNION ALL SELECT 'data',to_jsonb(d)::text FROM sys_dict_data d UNION ALL SELECT 'permissions',to_jsonb(p)::text FROM sys_permission p UNION ALL SELECT 'menus',to_jsonb(m)::text FROM sys_menu m UNION ALL SELECT 'sequences',to_jsonb(s)::text FROM sequence_segment s ORDER BY kind,payload");
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = "job_seed_" + UUID.randomUUID().toString().replace("-", "");
        private final String url =
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
        private final JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
        private final DriverManagerDataSource source =
                new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
        private final JdbcTemplate jdbc = new JdbcTemplate(source);
        private final String sql;

        private Fixture() throws Exception {
            try (var input = new ClassPathResource(SCRIPT).getInputStream()) {
                sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
            try {
                flyway("20261119002").migrate();
                // Exercise the migration with existing segment rows so row-lock assertions do not
                // depend on whether historical fixtures initialized entity sequences.
                for (String table : TABLES) {
                    jdbc.update(
                            "INSERT INTO sequence_segment(biz_key,min_value,max_value,current_max_value,step,version) VALUES(?,1,1000000,1000000,1000,0) ON CONFLICT(biz_key) DO NOTHING",
                            table + "_id");
                }
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        private Flyway flyway(String target) {
            var config = Flyway.configure()
                    .dataSource(url, "astral_audit", "")
                    .locations("classpath:db/migration")
                    .schemas(schema)
                    .defaultSchema(schema)
                    .placeholderReplacement(false)
                    .callbacks(new HistoricalSeedCompatibilityCallback());
            if (target != null) {
                config.target(target);
            }
            return config.load();
        }

        private void replay() {
            jdbc.execute(sql);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
