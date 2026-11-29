package com.astral.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SchemaPredicateTest {
    @Test
    void jsonRoundTripPreservesTypedPredicateOrderingAndClockPolicy() {
        TableSchema schema = table();
        schema.setClockPolicy(TableSchema.ClockPolicy.UTC_DATABASE);
        IndexSchema index = schema.getIndexes().getFirst();
        index.setColumnOrders(Map.of("id", IndexSchema.SortOrder.DESC));
        index.setPredicate(eq("state", IndexPredicate.LiteralType.STRING, "READY"));
        JsonMapper mapper = JsonMapper.builder().build();
        TableSchema copy = mapper.readValue(mapper.writeValueAsString(schema), TableSchema.class);
        assertEquals(schema.getIndexes(), copy.getIndexes());
        assertEquals(TableSchema.ClockPolicy.UTC_DATABASE, copy.getClockPolicy());
        SchemaRegistry.validateForSave(copy);
        assertEquals(
                TableSchema.ClockPolicy.LEGACY,
                mapper.readValue("{}", TableSchema.class).getClockPolicy());
    }

    @Test
    void postgresCreateAndAlterIncludePredicateAndDescendingOrder() {
        TableSchema oldSchema = table();
        TableSchema schema = table();
        IndexSchema index = schema.getIndexes().getFirst();
        index.setColumnOrders(Map.of("id", IndexSchema.SortOrder.DESC));
        index.setPredicate(eq("state", IndexPredicate.LiteralType.STRING, "READY"));
        String create = SchemaCodeGenerator.generateCreateSql(schema, SqlDialect.POSTGRESQL);
        assertTrue(create.contains("ON \"predicate_demo\"(\"id\" DESC) WHERE \"state\" = 'READY';"), create);
        String alter = SchemaCodeGenerator.generateAlterSql(oldSchema, schema, SqlDialect.POSTGRESQL);
        assertTrue(alter.contains("DROP INDEX IF EXISTS \"idx_predicate_demo\";"), alter);
        assertTrue(alter.contains("WHERE \"state\" = 'READY'"), alter);
        index.setPredicate(eq("state", IndexPredicate.LiteralType.STRING, "RUNNING"));
        assertTrue(SchemaCodeGenerator.generateAlterSql(oldSchema, schema).contains("'RUNNING'"));
    }

    @Test
    void mysqlRejectsPartialIndexesOnBothSidesOfAlterEvenWhenUnchanged() {
        TableSchema schema = table();
        schema.getIndexes().getFirst().setPredicate(eq("state", IndexPredicate.LiteralType.STRING, "READY"));
        assertTrue(assertThrows(
                        IllegalArgumentException.class,
                        () -> SchemaCodeGenerator.generateCreateSql(schema, SqlDialect.MYSQL))
                .getMessage()
                .contains("DIALECT_UNSUPPORTED"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SchemaCodeGenerator.generateAlterSql(schema, schema, SqlDialect.MYSQL));
        assertThrows(
                IllegalArgumentException.class,
                () -> SchemaCodeGenerator.generateAlterSql(schema, table(), SqlDialect.MYSQL));
    }

    @Test
    void rejectsUnknownColumnsWrongTypesUnknownRawSqlAndSortKeys() {
        TableSchema schema = table();
        IndexSchema index = schema.getIndexes().getFirst();
        index.setPredicate(eq("missing", IndexPredicate.LiteralType.STRING, "READY"));
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(schema));
        index.setPredicate(eq("state", IndexPredicate.LiteralType.BOOLEAN, "true"));
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(schema));
        index.setPredicate(eq("state", IndexPredicate.LiteralType.STRING, "x'; DROP TABLE x; --"));
        assertTrue(SchemaCodeGenerator.generateCreateSql(schema).contains("'x''; DROP TABLE x; --'"));
        index.setColumnOrders(Map.of("state", IndexSchema.SortOrder.DESC));
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(schema));
        JsonMapper mapper = JsonMapper.builder().build();
        assertThrows(
                RuntimeException.class,
                () -> mapper.readValue(
                        "{\"op\":\"EQ\",\"column\":\"state\",\"sql\":\"state='READY'\"}", IndexPredicate.class));
    }

    @Test
    void boundsTreeDepthAndTotalItemsAndInLiterals() {
        TableSchema schema = table();
        IndexPredicate predicate = eq("state", IndexPredicate.LiteralType.STRING, "READY");
        for (int depth = 0; depth < 4; depth++) {
            IndexPredicate parent = new IndexPredicate();
            parent.setOp(IndexPredicate.Operator.AND);
            parent.setItems(List.of(predicate, eq("state", IndexPredicate.LiteralType.STRING, "READY")));
            predicate = parent;
        }
        schema.getIndexes().getFirst().setPredicate(predicate);
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(schema));
        IndexPredicate in = new IndexPredicate();
        in.setOp(IndexPredicate.Operator.IN);
        in.setColumn("state");
        List<IndexPredicate.Literal> values = new ArrayList<>();
        for (int index = 0; index < 32; index++) {
            values.add(
                    eq("state", IndexPredicate.LiteralType.STRING, "S" + index).getLiteral());
        }
        in.setLiterals(values);
        schema.getIndexes().getFirst().setPredicate(in);
        SchemaRegistry.validateForSave(schema);
        values.add(eq("state", IndexPredicate.LiteralType.STRING, "S32").getLiteral());
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(schema));
    }

    @Test
    void managedConstraintsAcceptLegacyAliasAndRejectSqlMetadata() {
        JsonMapper mapper = JsonMapper.builder().build();
        TableSchema.ManagedConstraint constraint = mapper.readValue(
                "{\"name\":\"ck_demo\",\"kind\":\"CHECK\",\"columns\":[\"state\"],"
                        + "\"validator\":\"checkin.proxyPair\"}",
                TableSchema.ManagedConstraint.class);
        TableSchema schema = table();
        schema.setManagedConstraints(List.of(constraint));
        SchemaRegistry.validateForSave(schema);
        String serialized = mapper.writeValueAsString(schema);
        assertTrue(serialized.contains("\"validatorId\""));
        assertFalse(serialized.contains("\"validator\":"));
        assertTrue(SchemaCodeGenerator.generateCreateSql(schema).contains("MANAGED_CONSTRAINTS_EXTERNAL"));
        assertTrue(SchemaCodeGenerator.generateAlterSql(schema, schema).contains("MANAGED_CONSTRAINTS_EXTERNAL"));
        assertThrows(
                RuntimeException.class,
                () -> mapper.readValue(
                        "{\"name\":\"ck_demo\",\"kind\":\"CHECK\",\"columns\":[\"state\"],\"sql\":\"DROP TABLE users\"}",
                        TableSchema.ManagedConstraint.class));
        constraint.setValidatorId("SELECT * FROM secret");
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(schema));
    }

    @Test
    void decimalPrecisionSurvivesImportExportAndChangesAlterTheDatabaseType() {
        JsonMapper mapper = JsonMapper.builder().build();
        String json = """
                {"tableName":"token_bucket","fields":[
                  {"columnName":"tokens","fieldName":"tokens","jdbcType":"DECIMAL","precision":20,"scale":6}
                ]}
                """;
        TableSchema precise = mapper.readValue(json, TableSchema.class);
        SchemaRegistry.validateForSave(precise);
        assertTrue(SchemaCodeGenerator.generateCreateSql(precise).contains("NUMERIC(20,6)"));
        assertTrue(
                SchemaCodeGenerator.generateCreateSql(precise, SqlDialect.MYSQL).contains("DECIMAL(20,6)"));
        TableSchema legacy = mapper.readValue(json.replace(",\"precision\":20,\"scale\":6", ""), TableSchema.class);
        assertTrue(SchemaCodeGenerator.generateCreateSql(legacy).contains("NUMERIC(10,2)"));
        assertTrue(SchemaCodeGenerator.generateAlterSql(legacy, precise).contains("TYPE NUMERIC(20,6)"));
        TableSchema invalid = mapper.readValue(json.replace("\"scale\":6", "\"scale\":21"), TableSchema.class);
        assertThrows(IllegalArgumentException.class, () -> SchemaRegistry.validateForSave(invalid));
    }

    @Test
    void managedConstraintNoticesEndBeforeExecutableSql() {
        TableSchema schema = table();
        var constraint = new TableSchema.ManagedConstraint();
        constraint.setName("ck_demo");
        constraint.setKind(TableSchema.ConstraintKind.CHECK);
        constraint.setColumns(List.of("state"));
        constraint.setValidatorId("demo.state");
        schema.setManagedConstraints(List.of(constraint));
        String create = SchemaCodeGenerator.generateCreateSql(schema);
        assertFalse(create.contains("\\n"), create);
        assertTrue(create.lines().anyMatch(line -> line.startsWith("CREATE TABLE")), create);
        assertTrue(create.lines().anyMatch(line -> line.startsWith("-- ck_demo")), create);
    }

    @Test
    void decimalDefaultsAndAliasesDoNotProduceSpuriousAlterStatements() {
        TableSchema implicit = table();
        TableSchema explicit = table();
        implicit.setFields(List.of(field("tokens", "DECIMAL")));
        explicit.setFields(List.of(field("tokens", "NUMERIC")));
        implicit.setIndexes(List.of());
        explicit.setIndexes(List.of());
        explicit.getFields().getFirst().setPrecision(10);
        explicit.getFields().getFirst().setScale(2);
        for (SqlDialect dialect : SqlDialect.values()) {
            assertFalse(SchemaCodeGenerator.generateAlterSql(implicit, explicit, dialect)
                    .contains("ALTER TABLE"));
            assertFalse(SchemaCodeGenerator.generateAlterSql(explicit, implicit, dialect)
                    .contains("ALTER TABLE"));
        }
    }

    @Test
    void mysqlRejectsExcessiveScaleEvenWhenAlterWouldLeaveTheColumnUnchanged() {
        TableSchema schema = table();
        schema.setFields(List.of(field("tokens", "DECIMAL")));
        schema.setIndexes(List.of());
        var tokens = schema.getFields().getFirst();
        tokens.setPrecision(65);
        tokens.setScale(31);
        assertTrue(SchemaCodeGenerator.generateCreateSql(schema, SqlDialect.POSTGRESQL)
                .contains("NUMERIC(65,31)"));
        assertTrue(assertThrows(
                        IllegalArgumentException.class,
                        () -> SchemaCodeGenerator.generateCreateSql(schema, SqlDialect.MYSQL))
                .getMessage()
                .contains("DIALECT_UNSUPPORTED"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SchemaCodeGenerator.generateAlterSql(schema, schema, SqlDialect.MYSQL));
        tokens.setScale(30);
        assertTrue(
                SchemaCodeGenerator.generateCreateSql(schema, SqlDialect.MYSQL).contains("DECIMAL(65,30)"));
    }

    static TableSchema table() {
        TableSchema schema = new TableSchema();
        schema.setTableName("predicate_demo");
        schema.setFields(List.of(field("id", "BIGINT"), field("state", "VARCHAR"), field("enabled", "BOOLEAN")));
        IndexSchema index = new IndexSchema();
        index.setIndexName("idx_predicate_demo");
        index.setColumns(List.of("id"));
        schema.setIndexes(List.of(index));
        return schema;
    }

    static IndexPredicate eq(String column, IndexPredicate.LiteralType type, String value) {
        IndexPredicate.Literal literal = new IndexPredicate.Literal();
        literal.setType(type);
        literal.setValue(value);
        IndexPredicate predicate = new IndexPredicate();
        predicate.setOp(IndexPredicate.Operator.EQ);
        predicate.setColumn(column);
        predicate.setLiteral(literal);
        return predicate;
    }

    private static FieldSchema field(String column, String type) {
        FieldSchema field = new FieldSchema();
        field.setColumnName(column);
        field.setFieldName(column);
        field.setJdbcType(type);
        return field;
    }
}
