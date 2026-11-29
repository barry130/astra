package com.astral.common.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class SqlIdentifiersTest {
    @ParameterizedTest
    @ValueSource(strings = {"schema", "_fixture", "Fixture_123", "coverage_replay_a0123456789"})
    void acceptsSingleAsciiIdentifiers(String identifier) {
        assertEquals(identifier, SqlIdentifiers.requireSafe(identifier));
    }

    @Test
    void enforcesPostgresIdentifierLengthWithoutTruncation() {
        String maximum = "a".repeat(63);
        assertEquals(maximum, SqlIdentifiers.requireSafe(maximum));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifiers.requireSafe(maximum + "a"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "1schema",
                " schema",
                "schema ",
                "schema\n",
                "schema\r",
                "schema\t",
                "schema\u0000",
                "schema;DROP SCHEMA public CASCADE",
                "schema CASCADE",
                "schema--",
                "schema/*comment*/",
                "schema\"",
                "\"schema\"",
                "schema'",
                "schema.table",
                "schema-name",
                "schema$",
                "模式",
                "schéma",
                "ｓchema"
            })
    void rejectsInjectionSyntaxAndAmbiguousIdentifiers(String identifier) {
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifiers.requireSafe(identifier));
    }
}
