package com.astral.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PostgresIndexCatalogValidatorTest {
    @Test
    void normalizesPgAnyArrayCastsToTypedInPredicate() {
        TableSchema schema = SchemaPredicateTest.table();
        IndexSchema index = schema.getIndexes().getFirst();
        index.setPredicate(in("READY", "PENDING"));
        String expression = "(state = ANY (ARRAY['PENDING'::character varying, "
                + "'READY'::character varying]::character varying[]))";
        String normalized = SchemaPredicateValidator.normalizePostgresPredicate(schema, expression);
        assertEquals(SchemaPredicateValidator.canonicalPredicate(schema, index.getPredicate()), normalized);
    }

    @Test
    void normalizesActualVarcharCatalogCastsWithoutLosingParentheses() {
        TableSchema schema = SchemaPredicateTest.table();
        var eq = SchemaPredicateTest.eq("state", IndexPredicate.LiteralType.STRING, "READY");
        assertEquals(
                SchemaPredicateValidator.canonicalPredicate(schema, eq),
                SchemaPredicateValidator.normalizePostgresPredicate(schema, "((state)::text = 'READY'::text)"));
        assertEquals(
                SchemaPredicateValidator.canonicalPredicate(schema, in("READY", "PENDING")),
                SchemaPredicateValidator.normalizePostgresPredicate(
                        schema,
                        "((state)::text = ANY ((ARRAY['READY'::character varying, 'PENDING'::character varying])::text[]))"));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> SchemaPredicateValidator.normalizePostgresPredicate(schema, "state::character = 'R'::bpchar"));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> SchemaPredicateValidator.normalizePostgresPredicate(schema, "id::smallint = 1"));
    }

    @Test
    void catalogValidationComparesUniquenessColumnsOrderAndPredicate() {
        TableSchema schema = SchemaPredicateTest.table();
        IndexSchema expected = schema.getIndexes().getFirst();
        expected.setUnique(true);
        expected.setPredicate(in("READY", "PENDING"));
        List<PostgresIndexCatalogValidator.Finding> findings = PostgresIndexCatalogValidator.validate(
                schema,
                List.of(new PostgresIndexCatalogValidator.CatalogIndex(
                        "idx_predicate_demo",
                        true,
                        List.of(new PostgresIndexCatalogValidator.CatalogColumn("id", false)),
                        "state = ANY (ARRAY['READY'::character varying, 'PENDING'::character varying])")));
        assertEquals(
                PostgresIndexCatalogValidator.Status.MATCH, findings.getFirst().status());

        List<PostgresIndexCatalogValidator.Finding> mismatch = PostgresIndexCatalogValidator.validate(
                schema,
                List.of(new PostgresIndexCatalogValidator.CatalogIndex(
                        "idx_predicate_demo",
                        false,
                        List.of(new PostgresIndexCatalogValidator.CatalogColumn("id", true)),
                        "state = ANY (ARRAY['READY'::character varying, 'PENDING'::character varying])")));
        assertEquals(
                PostgresIndexCatalogValidator.Status.MISMATCH,
                mismatch.getFirst().status());
    }

    @Test
    void missingAndUnsupportedCatalogPredicatesRemainDistinguishable() {
        TableSchema schema = SchemaPredicateTest.table();
        schema.getIndexes()
                .getFirst()
                .setPredicate(SchemaPredicateTest.eq("state", IndexPredicate.LiteralType.STRING, "READY"));
        PostgresIndexCatalogValidator.Finding missing =
                PostgresIndexCatalogValidator.validate(schema, List.of()).getFirst();
        assertEquals(PostgresIndexCatalogValidator.Status.MISSING, missing.status());

        String original = "lower(state) = 'ready'";
        PostgresIndexCatalogValidator.Finding unsupported = PostgresIndexCatalogValidator.validate(
                        schema,
                        List.of(new PostgresIndexCatalogValidator.CatalogIndex(
                                "idx_predicate_demo",
                                false,
                                List.of(new PostgresIndexCatalogValidator.CatalogColumn("id", false)),
                                original)))
                .getFirst();
        assertEquals(PostgresIndexCatalogValidator.Status.UNSUPPORTED, unsupported.status());
        assertEquals(original, unsupported.originalPredicate());
        assertTrue(unsupported.detail().contains("UNSUPPORTED"));
    }

    @Test
    void nullPredicatesNormalizeOnlyToNoPredicate() {
        TableSchema schema = SchemaPredicateTest.table();
        assertEquals("", SchemaPredicateValidator.normalizePostgresPredicate(schema, null));
        assertEquals("", SchemaPredicateValidator.normalizePostgresPredicate(schema, "   "));
        assertTrue(SchemaPredicateValidator.normalizePostgresPredicate(schema, "state IS NOT NULL")
                .startsWith("IS_NOT_NULL(state)"));
    }

    private static IndexPredicate in(String... values) {
        IndexPredicate predicate = new IndexPredicate();
        predicate.setOp(IndexPredicate.Operator.IN);
        predicate.setColumn("state");
        predicate.setLiterals(List.of(values).stream()
                .map(value -> SchemaPredicateTest.eq("state", IndexPredicate.LiteralType.STRING, value)
                        .getLiteral())
                .toList());
        return predicate;
    }
}
