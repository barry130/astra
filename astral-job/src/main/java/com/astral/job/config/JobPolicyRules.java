package com.astral.job.config;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One normalization boundary for configuration, definition saves and frozen execution policy. */
public final class JobPolicyRules {
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "retry", Set.of("maxAttempts", "strategy", "baseSeconds", "maxSeconds"),
            "timeout", Set.of("attemptSeconds", "executionTtlSeconds"),
            "circuit",
                    Set.of(
                            "enabled",
                            "failureThreshold",
                            "cooldownSeconds",
                            "halfOpenPermits",
                            "recoverySuccesses",
                            "failureWindowSeconds",
                            "errorCategories"),
            "retention",
                    Set.of("executionDays", "logDays", "artifactDays", "dailyResultDays", "dedupDays", "auditDays"),
            "notification", Set.of("windowSeconds"),
            "engine",
                    Set.of(
                            "dispatcherEnabled",
                            "nodeHttpConcurrency",
                            "nodeBrowserConcurrency",
                            "leaseSeconds",
                            "heartbeatSeconds",
                            "scanSeconds",
                            "scanBatch",
                            "maintenanceSeconds",
                            "reconcileSeconds",
                            "agingSeconds",
                            "reconcileMaxAttempts",
                            "reconcileWindowHours"));

    private JobPolicyRules() {}

    public static Map<String, Object> defaults() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("retry", Map.of("maxAttempts", 3, "strategy", "EXPONENTIAL", "baseSeconds", 30, "maxSeconds", 600));
        result.put("timeout", Map.of("attemptSeconds", 180, "executionTtlSeconds", 3600));
        result.put(
                "circuit",
                Map.of(
                        "enabled",
                        true,
                        "failureThreshold",
                        5,
                        "cooldownSeconds",
                        300,
                        "halfOpenPermits",
                        1,
                        "recoverySuccesses",
                        1));
        result.put(
                "circuit",
                merge(
                        object(result.get("circuit")),
                        Map.of(
                                "failureWindowSeconds",
                                300,
                                "errorCategories",
                                List.of("NETWORK", "REMOTE_SERVICE", "TIMEOUT"))));
        result.put(
                "retention",
                Map.of(
                        "executionDays",
                        90,
                        "logDays",
                        30,
                        "artifactDays",
                        7,
                        "dailyResultDays",
                        400,
                        "dedupDays",
                        30,
                        "auditDays",
                        365));
        result.put("notification", Map.of("windowSeconds", 1800));
        result.put(
                "engine",
                Map.ofEntries(
                        Map.entry("dispatcherEnabled", false),
                        Map.entry("nodeHttpConcurrency", 4),
                        Map.entry("nodeBrowserConcurrency", 2),
                        Map.entry("leaseSeconds", 60),
                        Map.entry("heartbeatSeconds", 10),
                        Map.entry("scanSeconds", 1),
                        Map.entry("scanBatch", 100),
                        Map.entry("maintenanceSeconds", 5),
                        Map.entry("reconcileSeconds", 15),
                        Map.entry("agingSeconds", 60),
                        Map.entry("reconcileMaxAttempts", 8),
                        Map.entry("reconcileWindowHours", 24)));
        return Map.copyOf(result);
    }

    public static Map<String, Object> effective(Map<String, Object> globals, Map<String, Object> overrides) {
        validatePatch(overrides, false);
        Map<String, Object> result = merge(defaults(), globals);
        result = merge(result, overrides);
        validateEffective(result);
        return result;
    }

    /** Global saves are complete documents; null is inheritance only at definition scope. */
    public static Map<String, Object> global(Map<String, Object> input) {
        validatePatch(input, true);
        if (!input.keySet().equals(FIELDS.keySet()))
            throw new IllegalArgumentException("All settings groups are required");
        for (var group : FIELDS.entrySet()) {
            if (!object(input.get(group.getKey())).keySet().equals(group.getValue())) {
                throw new IllegalArgumentException("Complete settings group required: " + group.getKey());
            }
            for (Object value : object(input.get(group.getKey())).values()) {
                if (value == null) throw new IllegalArgumentException("Global settings cannot inherit");
            }
        }
        validateEffective(input);
        return merge(Map.of(), input);
    }

    public static void validatePatch(Map<String, Object> input, boolean global) {
        if (input == null) return;
        for (var entry : input.entrySet()) {
            if ("resourceKeys".equals(entry.getKey()) && !global) {
                if (!(entry.getValue() instanceof Collection<?> keys)
                        || keys.size() > 32
                        || keys.stream()
                                .anyMatch(key ->
                                        !(key instanceof String text) || text.isBlank() || text.length() > 192)) {
                    throw new IllegalArgumentException("Invalid resourceKeys");
                }
                continue;
            }
            if (!FIELDS.containsKey(entry.getKey()) || !global && "engine".equals(entry.getKey())) {
                throw new IllegalArgumentException("Unsupported policy group: " + entry.getKey());
            }
            if (entry.getValue() == null) continue;
            for (String field : object(entry.getValue()).keySet()) {
                if (!FIELDS.get(entry.getKey()).contains(field))
                    throw new IllegalArgumentException("Unsupported policy field: " + field);
            }
        }
    }

    public static Map<String, Object> merge(Map<String, Object> parent, Map<String, Object> child) {
        Map<String, Object> result = new LinkedHashMap<>(parent);
        if (child == null) return Map.copyOf(result);
        child.forEach((key, value) -> {
            if (value != null)
                result.put(key, value instanceof Map<?, ?> ? merge(object(result.get(key)), object(value)) : value);
        });
        return Map.copyOf(result);
    }

    private static void validateEffective(Map<String, Object> policy) {
        Map<String, Object> retry = object(policy.get("retry"));
        integer(retry, "maxAttempts", 1, 10);
        integer(retry, "baseSeconds", 1, 86400);
        integer(retry, "maxSeconds", integer(retry, "baseSeconds", 1, 86400), 86400);
        if (!Set.of("FIXED", "LINEAR", "EXPONENTIAL").contains(retry.get("strategy")))
            throw new IllegalArgumentException("Invalid retry strategy");
        Map<String, Object> timeout = object(policy.get("timeout"));
        integer(timeout, "attemptSeconds", 1, 3600);
        integer(timeout, "executionTtlSeconds", 1, 604800);
        Map<String, Object> circuit = object(policy.get("circuit"));
        bool(circuit, "enabled");
        integer(circuit, "failureThreshold", 1, 1000);
        integer(circuit, "cooldownSeconds", 1, 86400);
        integer(circuit, "halfOpenPermits", 1, 10);
        integer(circuit, "recoverySuccesses", 1, 1000);
        integer(circuit, "failureWindowSeconds", 1, 86400);
        Object categories = circuit.get("errorCategories");
        if (!(categories instanceof Collection<?> list)
                || list.isEmpty()
                || list.size() > 16
                || list.stream()
                        .anyMatch(value -> !(value instanceof String code) || !code.matches("[A-Z][A-Z0-9_]{0,63}")))
            throw new IllegalArgumentException("Circuit errorCategories must be bounded error-family codes");
        Map<String, Object> retention = object(policy.get("retention"));
        for (String field : FIELDS.get("retention")) integer(retention, field, 0, 3650);
        int parent = integer(retention, "executionDays", 0, 3650);
        for (String child : List.of("logDays", "artifactDays")) {
            int days = integer(retention, child, 0, 3650);
            if (parent > 0 && (days == 0 || days > parent))
                throw new IllegalArgumentException(child + " exceeds execution retention");
        }
        int window = integer(object(policy.get("notification")), "windowSeconds", 0, 86400);
        if (window > 0 && window < 60)
            throw new IllegalArgumentException("Notification window must be zero or at least 60 seconds");
        Map<String, Object> engine = object(policy.get("engine"));
        bool(engine, "dispatcherEnabled");
        integer(engine, "nodeHttpConcurrency", 1, 128);
        integer(engine, "nodeBrowserConcurrency", 0, 32);
        int heartbeat = integer(engine, "heartbeatSeconds", 5, 60);
        if (integer(engine, "leaseSeconds", 30, 600) < heartbeat * 3)
            throw new IllegalArgumentException("Lease must cover three heartbeats");
        integer(engine, "scanSeconds", 1, 60);
        integer(engine, "scanBatch", 1, 1000);
        integer(engine, "maintenanceSeconds", 1, 60);
        integer(engine, "reconcileSeconds", 1, 60);
        integer(engine, "agingSeconds", 10, 3600);
        integer(engine, "reconcileMaxAttempts", 1, 100);
        integer(engine, "reconcileWindowHours", 1, 168);
    }

    public static int integer(Map<String, Object> values, String key, int min, int max) {
        Object value = values.get(key);
        if (!(value instanceof Number number)) throw new IllegalArgumentException("Integer required: " + key);
        int result;
        try {
            result = new BigDecimal(number.toString()).intValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Integer required: " + key);
        }
        if (result < min || result > max) throw new IllegalArgumentException("Value outside range: " + key);
        return result;
    }

    public static boolean bool(Map<String, Object> values, String key) {
        if (!(values.get(key) instanceof Boolean value)) throw new IllegalArgumentException("Boolean required: " + key);
        return value;
    }

    public static Map<String, Object> object(Object value) {
        if (value == null) return Map.of();
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("Object required");
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> {
            if (!(key instanceof String text)) throw new IllegalArgumentException("String key required");
            result.put(text, item);
        });
        return result;
    }
}
