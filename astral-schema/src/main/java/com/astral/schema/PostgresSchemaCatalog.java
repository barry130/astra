package com.astral.schema;

import com.astral.schema.PostgresIndexCatalogValidator.CatalogColumn;
import com.astral.schema.PostgresIndexCatalogValidator.CatalogIndex;
import com.astral.schema.PostgresIndexCatalogValidator.Finding;
import com.astral.schema.PostgresIndexCatalogValidator.Status;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/** Read-only PostgreSQL catalog verification. Trusted contracts ship with the application, never with a schema request. */
public final class PostgresSchemaCatalog {
    private static final Pattern SQL_TOKEN =
            Pattern.compile("'(?:''|[^'])*'|\"(?:\"\"|[^\"])*\"|[A-Za-z_][A-Za-z0-9_$]*|\\s+|.", Pattern.DOTALL);
    private final Map<String, ConstraintContract> contracts;

    /** A deployment-owned contract captured from its reviewed migration, including transitive trigger functions. */
    public record ConstraintContract(
            String tableName,
            String name,
            String validatorId,
            TableSchema.ConstraintKind kind,
            List<String> columns,
            String definition,
            String migration,
            Map<String, String> functionHashes) {}

    public record ConstraintFinding(
            String name,
            Status status,
            String validatorId,
            String migration,
            String definition,
            Map<String, String> functionHashes,
            String detail) {}

    public record Report(
            String namespace,
            String tableName,
            boolean tableExists,
            List<Finding> indexes,
            List<ConstraintFinding> constraints,
            boolean conformant) {}

    public PostgresSchemaCatalog() {
        this(loadContracts());
    }

    public PostgresSchemaCatalog(List<ConstraintContract> declarations) {
        Map<String, ConstraintContract> checked = new HashMap<>();
        for (ConstraintContract declaration : declarations) {
            if (checked.putIfAbsent(key(declaration.tableName(), declaration.name()), declaration) != null) {
                throw new IllegalArgumentException("Duplicate catalog contract: " + declaration.name());
            }
        }
        contracts = Map.copyOf(checked);
    }

    public Report inspect(Connection connection, TableSchema schema) throws SQLException {
        if (!"PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
            throw new IllegalArgumentException("DIALECT_UNSUPPORTED: catalog verification requires PostgreSQL");
        }
        SchemaPredicateValidator.validateSchema(schema);
        String namespace;
        try (var statement = connection.prepareStatement("SELECT current_schema()")) {
            statement.setQueryTimeout(10);
            try (var result = statement.executeQuery()) {
                result.next();
                namespace = result.getString(1);
            }
        }
        boolean exists;
        try (var statement = query(connection, """
                SELECT EXISTS(SELECT 1 FROM pg_class r JOIN pg_namespace n ON n.oid=r.relnamespace
                    WHERE n.nspname=? AND r.relname=? AND r.relkind IN ('r','p'))
                """, namespace, schema.getTableName());
                var rows = statement.executeQuery()) {
            rows.next();
            exists = rows.getBoolean(1);
        }
        List<Finding> indexes = indexes(connection, namespace, schema);
        List<ConstraintFinding> constraints = constraints(connection, namespace, schema);
        boolean conformant = exists
                && indexes.stream().allMatch(f -> f.status() == Status.MATCH)
                && constraints.stream().allMatch(f -> f.status() == Status.MATCH);
        return new Report(namespace, schema.getTableName(), exists, indexes, constraints, conformant);
    }

    private List<Finding> indexes(Connection connection, String namespace, TableSchema schema) throws SQLException {
        List<CatalogIndex> snapshots = new ArrayList<>();
        List<Finding> constraintIndexes = new ArrayList<>();
        Map<String, String> unsupported = new HashMap<>();
        Map<String, String> invalid = new HashMap<>();
        Set<String> managed = schema.getManagedConstraints() == null
                ? Set.of()
                : schema.getManagedConstraints().stream()
                        .map(TableSchema.ManagedConstraint::getName)
                        .collect(Collectors.toSet());
        try (var statement = query(connection, """
                SELECT x.relname, i.indisunique, i.indisvalid AND i.indisready AS usable,
                    pg_get_expr(i.indpred,i.indrelid) AS predicate, pg_get_indexdef(i.indexrelid) AS definition,
                    am.amname, i.indexprs IS NOT NULL OR i.indnatts<>i.indnkeyatts OR i.indnullsnotdistinct
                      OR EXISTS(SELECT 1 FROM unnest(i.indclass) op JOIN pg_opclass c ON c.oid=op WHERE NOT c.opcdefault)
                      OR EXISTS(SELECT 1 FROM unnest(i.indkey,i.indcollation) k(attnum,collation_oid)
                          JOIN pg_attribute a ON a.attrelid=i.indrelid AND a.attnum=k.attnum
                          WHERE k.collation_oid<>a.attcollation)
                      AS unusual,
                    ARRAY(SELECT a.attname FROM unnest(i.indkey) WITH ORDINALITY k(attnum,ord)
                        LEFT JOIN pg_attribute a ON a.attrelid=i.indrelid AND a.attnum=k.attnum
                        ORDER BY k.ord) AS columns,
                    ARRAY(SELECT (v & 1)=1 FROM unnest(i.indoption) v) AS descending,
                    ARRAY(SELECT (v & 2)=2 FROM unnest(i.indoption) v) AS nulls_first,
                    c.conname AS constraint_name
                FROM pg_index i JOIN pg_class r ON r.oid=i.indrelid
                JOIN pg_namespace n ON n.oid=r.relnamespace JOIN pg_class x ON x.oid=i.indexrelid
                JOIN pg_am am ON am.oid=x.relam LEFT JOIN pg_constraint c ON c.conindid=i.indexrelid AND c.contype IN ('u','x')
                WHERE n.nspname=? AND r.relname=? AND NOT i.indisprimary ORDER BY x.relname
                """, namespace, schema.getTableName());
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String name = rows.getString("relname");
                String[] columns = (String[]) rows.getArray("columns").getArray();
                Boolean[] directions = (Boolean[]) rows.getArray("descending").getArray();
                Boolean[] nulls = (Boolean[]) rows.getArray("nulls_first").getArray();
                String constraint = rows.getString("constraint_name");
                boolean usable = rows.getBoolean("usable");
                boolean unusual = !"btree".equals(rows.getString("amname"))
                        || rows.getBoolean("unusual")
                        || !Arrays.equals(directions, nulls);
                if ((constraint != null && managed.contains(constraint))
                        || (constraint != null
                                && columns.length == 1
                                && schema.getFields().stream()
                                        .anyMatch(f -> Objects.equals(f.getColumnName(), columns[0])
                                                && Boolean.TRUE.equals(f.getIsUnique())))) {
                    if (!usable || unusual) {
                        constraintIndexes.add(new Finding(
                                name,
                                usable ? Status.UNSUPPORTED : Status.MISMATCH,
                                null,
                                null,
                                rows.getString("predicate"),
                                rows.getString("definition")));
                    }
                    continue;
                }
                List<CatalogColumn> ordered = new ArrayList<>();
                for (int i = 0; i < columns.length; i++) {
                    ordered.add(
                            new CatalogColumn(columns[i], i < directions.length && Boolean.TRUE.equals(directions[i])));
                }
                snapshots.add(
                        new CatalogIndex(name, rows.getBoolean("indisunique"), ordered, rows.getString("predicate")));
                if (!usable) invalid.put(name, "index is not valid and ready");
                if (unusual) {
                    unsupported.put(name, rows.getString("definition"));
                }
            }
        }
        return java.util.stream.Stream.concat(
                        constraintIndexes.stream(),
                        PostgresIndexCatalogValidator.validate(schema, snapshots).stream()
                                .map(f -> {
                                    if (invalid.containsKey(f.indexName())) {
                                        return new Finding(
                                                f.indexName(),
                                                Status.MISMATCH,
                                                f.expectedSignature(),
                                                f.actualSignature(),
                                                f.originalPredicate(),
                                                invalid.get(f.indexName()));
                                    }
                                    if (unsupported.containsKey(f.indexName())) {
                                        return new Finding(
                                                f.indexName(),
                                                Status.UNSUPPORTED,
                                                f.expectedSignature(),
                                                f.actualSignature(),
                                                f.originalPredicate(),
                                                unsupported.get(f.indexName()));
                                    }
                                    return f;
                                }))
                .sorted(Comparator.comparing(Finding::indexName))
                .toList();
    }

    private List<ConstraintFinding> constraints(Connection connection, String namespace, TableSchema schema)
            throws SQLException {
        Map<String, CatalogConstraint> actual = new LinkedHashMap<>();
        try (var statement =
                        query(connection, """
                SELECT c.conname AS name, c.contype::text AS kind, c.convalidated AS validated,
                    COALESCE(pg_get_triggerdef(t.oid,false),pg_get_constraintdef(c.oid,false)) AS definition,
                    COALESCE(t.tgenabled::text,'O') AS enabled,
                    ARRAY(SELECT a.attname FROM unnest(c.conkey) WITH ORDINALITY k(attnum,ord)
                        JOIN pg_attribute a ON a.attrelid=c.conrelid AND a.attnum=k.attnum ORDER BY k.ord) AS columns
                FROM pg_constraint c JOIN pg_class r ON r.oid=c.conrelid JOIN pg_namespace n ON n.oid=r.relnamespace
                LEFT JOIN pg_trigger t ON t.tgconstraint=c.oid AND NOT t.tgisinternal
                WHERE n.nspname=? AND r.relname=? AND c.contype<>'p'
                UNION ALL
                SELECT t.tgname,'t',true,pg_get_triggerdef(t.oid,false),t.tgenabled::text,ARRAY[]::name[]
                FROM pg_trigger t JOIN pg_class r ON r.oid=t.tgrelid JOIN pg_namespace n ON n.oid=r.relnamespace
                WHERE n.nspname=? AND r.relname=? AND NOT t.tgisinternal AND t.tgconstraint=0
                """, namespace, schema.getTableName(), namespace, schema.getTableName());
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                actual.put(
                        rows.getString("name"),
                        new CatalogConstraint(
                                rows.getString("kind"),
                                rows.getString("definition"),
                                rows.getBoolean("validated") && "O".equals(rows.getString("enabled")),
                                List.of((String[]) rows.getArray("columns").getArray())));
            }
        }
        List<ConstraintFinding> results = new ArrayList<>();
        List<TableSchema.ManagedConstraint> declared =
                schema.getManagedConstraints() == null ? List.of() : schema.getManagedConstraints();
        for (TableSchema.ManagedConstraint constraint : declared) {
            CatalogConstraint row = actual.remove(constraint.getName());
            ConstraintContract contract = contracts.get(key(schema.getTableName(), constraint.getName()));
            Map<String, String> hashes =
                    contract == null ? Map.of() : functionHashes(connection, namespace, contract.functionHashes());
            Status status;
            if (row == null) status = Status.MISSING;
            else if (contract == null) status = Status.UNSUPPORTED;
            else {
                boolean match = row.usable()
                        && contract.kind() == constraint.getKind()
                        && Objects.equals(contract.validatorId(), constraint.getValidatorId())
                        && sorted(contract.columns()).equals(sorted(constraint.getColumns()))
                        && (row.kind().equals("t") || sorted(row.columns()).equals(sorted(contract.columns())))
                        && canonicalSql(contract.definition(), namespace)
                                .equals(canonicalSql(row.definition(), namespace))
                        && Objects.equals(contract.functionHashes(), hashes);
                status = match ? Status.MATCH : Status.MISMATCH;
            }
            results.add(new ConstraintFinding(
                    constraint.getName(),
                    status,
                    constraint.getValidatorId(),
                    contract == null ? null : contract.migration(),
                    row == null ? null : row.definition(),
                    hashes,
                    switch (status) {
                        case MATCH -> "catalog definition and function digests match the migration contract";
                        case MISSING -> "managed constraint not found";
                        case UNSUPPORTED -> "no deployed validator for this constraint";
                        case MISMATCH -> "constraint metadata, definition, enabled state or function digest differs";
                    }));
        }
        for (FieldSchema field : schema.getFields()) {
            if (!Boolean.TRUE.equals(field.getIsUnique()) || Boolean.TRUE.equals(field.getIsPrimaryKey())) continue;
            var matching = actual.entrySet().stream()
                    .filter(entry -> entry.getValue().kind().equals("u")
                            && entry.getValue().columns().equals(List.of(field.getColumnName())))
                    .findFirst()
                    .orElse(null);
            boolean declaredIndex = schema.getIndexes() != null
                    && schema.getIndexes().stream()
                            .anyMatch(index -> index.isUnique()
                                    && index.getPredicate() == null
                                    && index.getColumns().equals(List.of(field.getColumnName())));
            if (matching == null) {
                if (!declaredIndex) {
                    results.add(new ConstraintFinding(
                            "UNIQUE:" + field.getColumnName(),
                            Status.MISSING,
                            null,
                            null,
                            null,
                            Map.of(),
                            "field uniqueness is missing"));
                }
                continue;
            }
            CatalogConstraint row = actual.remove(matching.getKey());
            String expected = "UNIQUE (" + SqlIdentifiers.quote(field.getColumnName()) + ")";
            boolean match =
                    row.usable() && canonicalSql(expected, namespace).equals(canonicalSql(row.definition(), namespace));
            results.add(new ConstraintFinding(
                    matching.getKey(),
                    match ? Status.MATCH : Status.MISMATCH,
                    null,
                    null,
                    row.definition(),
                    Map.of(),
                    match ? "field uniqueness matches" : "field uniqueness differs"));
        }
        for (var entry : actual.entrySet()) {
            results.add(new ConstraintFinding(
                    entry.getKey(),
                    Status.MISMATCH,
                    null,
                    null,
                    entry.getValue().definition(),
                    Map.of(),
                    "catalog constraint is not declared in schema"));
        }
        return results.stream()
                .sorted(Comparator.comparing(ConstraintFinding::name))
                .toList();
    }

    private record CatalogConstraint(String kind, String definition, boolean usable, List<String> columns) {}

    private static Map<String, String> functionHashes(
            Connection connection, String namespace, Map<String, String> expected) throws SQLException {
        Map<String, String> actual = new LinkedHashMap<>();
        for (String signature : expected.keySet()) {
            try (var statement = query(connection, """
                    SELECT pg_get_functiondef(p.oid) FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
                    WHERE n.nspname=? AND p.proname || '(' || oidvectortypes(p.proargtypes) || ')'=?
                    """, namespace, signature);
                    var rows = statement.executeQuery()) {
                if (rows.next()) {
                    String definition = rows.getString(1);
                    String prefix = "CREATE OR REPLACE FUNCTION ";
                    for (String qualifier : List.of(namespace, "\"" + namespace.replace("\"", "\"\"") + "\"")) {
                        String qualified = prefix + qualifier + ".";
                        if (definition.startsWith(qualified)) {
                            definition = prefix + definition.substring(qualified.length());
                            break;
                        }
                    }
                    actual.put(signature, digest(definition));
                }
            }
        }
        return Map.copyOf(actual);
    }

    private static PreparedStatement query(Connection connection, String sql, String... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(10);
            for (int i = 0; i < values.length; i++) statement.setString(i + 1, values[i]);
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }

    private static List<ConstraintContract> loadContracts() {
        try (var input = PostgresSchemaCatalog.class.getResourceAsStream("/schema-contracts/job-checkin.json")) {
            if (input == null) throw new IllegalStateException("Managed constraint contracts are missing");
            return List.of(JsonMapper.builder().build().readValue(input, ConstraintContract[].class));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read managed constraint contracts", failure);
        }
    }

    private static String key(String table, String constraint) {
        return table + ":" + constraint;
    }

    private static List<String> sorted(List<String> columns) {
        return columns.stream().sorted().toList();
    }

    /** Hashes a normalized function definition, including its execution attributes, body and literals. */
    public static String digest(String source) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(source.replace("\r\n", "\n").strip().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is required", failure);
        }
    }

    private static String canonicalSql(String sql, String namespace) {
        List<String> tokens = new ArrayList<>();
        var matcher = SQL_TOKEN.matcher(sql);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.isBlank()) continue;
            if (token.startsWith("\"") && token.matches("\"[a-z_][a-z0-9_]*\""))
                token = token.substring(1, token.length() - 1);
            else if (!token.startsWith("'") && !token.startsWith("\"")) token = token.toLowerCase(Locale.ROOT);
            tokens.add(token);
        }
        List<String> unqualified = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (Objects.equals(tokens.get(i), namespace)
                    && i + 1 < tokens.size()
                    && tokens.get(i + 1).equals(".")) i++;
            else unqualified.add(tokens.get(i));
        }
        return String.join(" ", unqualified);
    }
}
