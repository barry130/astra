package com.astral.job.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Authoritative server-generated circuit association; clients never supply this object through a write DTO. */
public record JobCircuitScope(String ownerNamespace, Kind kind, String ref, Long definitionId) {
    public enum Kind {
        HOST,
        DEFINITION,
        RESOURCE
    }

    public JobCircuitScope {
        if (ownerNamespace == null
                || !ownerNamespace.matches("[a-z][a-z0-9_.-]{0,63}")
                || kind == null
                || ref == null
                || ref.isBlank()
                || ref.length() > 128) throw new IllegalArgumentException("Invalid circuit ownership");
        if (kind == Kind.DEFINITION
                        && (definitionId == null || definitionId < 1 || !ref.equals(definitionId.toString()))
                || kind != Kind.DEFINITION && definitionId != null
                || kind == Kind.HOST && !"system".equals(ownerNamespace))
            throw new IllegalArgumentException("Circuit scope and definition identity do not match");
    }

    public static JobCircuitScope definition(String namespace, long id) {
        return new JobCircuitScope(namespace, Kind.DEFINITION, Long.toString(id), id);
    }

    public static JobCircuitScope resource(String namespace, String ref) {
        return new JobCircuitScope(namespace, Kind.RESOURCE, ref, null);
    }

    public static JobCircuitScope host(String ref) {
        return new JobCircuitScope("system", Kind.HOST, ref, null);
    }

    public String circuitKey() {
        return ownerNamespace + ":" + kind.name() + ":" + digest(ref);
    }

    public String probeResourceKey() {
        return "circuit:" + circuitKey() + ":probe";
    }

    private static String digest(String ref) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(ref.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
