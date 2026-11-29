package com.astral.server.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.astral.common.util.SqlIdentifiers;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class SqlIdentifiersPostgresTest {
    @Test
    void validatedSchemaLifecycleRejectsInjectionWithoutDroppingExistingSchema() {
        String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
        var database = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
        String schema = "sql_guard_" + UUID.randomUUID().toString().replace("-", "");
        database.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
        try {
            String hostile = schema + " CASCADE; SELECT 1; --";
            for (String candidate : List.of(hostile, schema + "--", "\"" + schema + "\"", schema + ".public")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> database.execute(
                                String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(candidate))));
                assertEquals(
                        1,
                        database.queryForObject(
                                "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?",
                                Integer.class,
                                schema));
            }
        } finally {
            database.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
        assertEquals(
                0,
                database.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?", Integer.class, schema));
    }
}
