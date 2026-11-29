package com.astral.schema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Compares pg_index catalog facts with schema metadata without executing generated DDL. */
public final class PostgresIndexCatalogValidator {
    private PostgresIndexCatalogValidator() {}

    public enum Status {
        MATCH,
        MISMATCH,
        MISSING,
        UNSUPPORTED
    }

    /** One index column in catalog order; PostgreSQL indoption bit 0 maps to descending. */
    public record CatalogColumn(String columnName, boolean descending) {}

    /** Values obtained from pg_index, pg_class/pg_attribute and pg_get_expr(indexprs, indrelid). */
    public record CatalogIndex(
            String indexName, boolean unique, List<CatalogColumn> columns, String predicateExpression) {}

    /** Validation result; unsupported catalog syntax retains the exact source expression. */
    public record Finding(
            String indexName,
            Status status,
            String expectedSignature,
            String actualSignature,
            String originalPredicate,
            String detail) {}

    /**
     * Compares declared indexes to a read-only snapshot of PostgreSQL catalog rows.
     * Unknown expressions are reported as UNSUPPORTED and preserve their original text.
     */
    public static List<Finding> validate(TableSchema schema, List<CatalogIndex> catalogIndexes) {
        Objects.requireNonNull(schema, "schema");
        SchemaPredicateValidator.validateSchema(schema);
        Map<String, IndexSchema> expected = new HashMap<>();
        if (schema.getIndexes() != null) {
            for (IndexSchema index : schema.getIndexes()) {
                expected.put(SchemaCodeGenerator.resolveIndexNameForCatalog(schema.getTableName(), index), index);
            }
        }

        Map<String, CatalogIndex> actual = new HashMap<>();
        if (catalogIndexes != null) {
            for (CatalogIndex index : catalogIndexes) {
                if (index == null || index.indexName() == null) {
                    continue;
                }
                actual.put(index.indexName(), index);
            }
        }

        List<Finding> findings = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        for (Map.Entry<String, IndexSchema> entry : expected.entrySet()) {
            String name = entry.getKey();
            IndexSchema index = entry.getValue();
            CatalogIndex catalog = actual.get(name);
            String expectedSignature = SchemaCodeGenerator.indexSignature(schema, index);
            if (catalog == null) {
                findings.add(new Finding(name, Status.MISSING, expectedSignature, null, null, "index not found"));
                continue;
            }
            visited.add(name);
            String normalizedPredicate;
            try {
                normalizedPredicate =
                        SchemaPredicateValidator.normalizePostgresPredicate(schema, catalog.predicateExpression());
            } catch (IllegalArgumentException e) {
                findings.add(new Finding(
                        name,
                        Status.UNSUPPORTED,
                        expectedSignature,
                        null,
                        catalog.predicateExpression(),
                        e.getMessage()));
                continue;
            }
            String actualSignature = signature(catalog, normalizedPredicate);
            Status status = expectedSignature.equals(actualSignature) ? Status.MATCH : Status.MISMATCH;
            findings.add(new Finding(
                    name,
                    status,
                    expectedSignature,
                    actualSignature,
                    catalog.predicateExpression(),
                    status == Status.MATCH ? "catalog matches schema" : "catalog signature differs from schema"));
        }
        for (String name : actual.keySet()) {
            if (!visited.contains(name) && !expected.containsKey(name)) {
                CatalogIndex index = actual.get(name);
                findings.add(new Finding(
                        name,
                        Status.MISMATCH,
                        null,
                        null,
                        index.predicateExpression(),
                        "catalog index is not declared in schema"));
            }
        }
        return List.copyOf(findings);
    }

    private static String signature(CatalogIndex index, String normalizedPredicate) {
        String columns = index.columns() == null
                ? ""
                : index.columns().stream()
                        .map(column -> column.columnName() + ":"
                                + (column.descending() ? IndexSchema.SortOrder.DESC : IndexSchema.SortOrder.ASC))
                        .collect(java.util.stream.Collectors.joining(","));
        return (index.unique() ? "U:" : "N:") + columns + ";P:" + normalizedPredicate;
    }
}
