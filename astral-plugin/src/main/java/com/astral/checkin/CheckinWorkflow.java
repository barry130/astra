package com.astral.checkin;

import com.astral.job.api.JobContext.EffectKind;
import com.google.re2j.Pattern;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Immutable compiler output. Workflow documents are data and are never executable code. */
final class CheckinWorkflow {
    static final int MAX_DOCUMENT_BYTES = 256 * 1024;
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,63}");
    static final Set<String> CONTEXT_VARIABLES = Set.of("subject", "businessDate", "accessToken");
    private static final Set<String> COMMON = Set.of("id", "name", "type", "timeoutMs", "effect", "onFailure");

    private CheckinWorkflow() {}

    static Compiled compile(JsonNode content, String executor, String templateType) {
        if (!"HTTP".equals(executor)) {
            throw invalid("executorType", "EXECUTOR_UNAVAILABLE");
        }
        object(content, "content", Set.of("schemaVersion", "identity", "today", "steps"));
        integer(content, "schemaVersion", "content.schemaVersion", 1, 1);
        Probe identity = probe(content.path("identity"), "content.identity", false);
        Probe today = probe(content.path("today"), "content.today", true);
        JsonNode input = content.path("steps");
        if (!input.isArray() || input.size() < 1 || input.size() > 100) {
            throw invalid("content.steps", "STEP_COUNT");
        }
        List<Step> steps = new ArrayList<>();
        Map<String, Integer> ids = new HashMap<>();
        List<String> roles = new ArrayList<>();
        for (int i = 0; i < input.size(); i++) {
            String path = "content.steps[" + i + "]";
            Step step = step(input.get(i), path);
            if (ids.putIfAbsent(step.id(), i) != null) {
                throw invalid(path + ".id", "DUPLICATE_STEP");
            }
            if (step.effect() != EffectKind.READ_ONLY) {
                roles.add(step.parameters().path("role").asString());
            }
            steps.add(step);
        }
        List<String> required = switch (templateType) {
            case "LOGIN_REWARD" -> List.of("LOGIN");
            case "RELOGIN_REWARD" -> List.of("LOGOUT", "LOGIN");
            case "BUTTON_REWARD" -> List.of("ACTION");
            default -> throw invalid("templateType", "UNSUPPORTED_TEMPLATE");
        };
        if (!required.equals(roles)) {
            throw invalid("content.steps", "INVALID_TEMPLATE_EFFECT_SEQUENCE");
        }
        validateGraph(steps, ids);
        return new Compiled(identity, today, List.copyOf(steps), Map.copyOf(ids));
    }

    private static Probe probe(JsonNode node, String path, boolean today) {
        object(
                node,
                path,
                today
                        ? Set.of("path", "subjectPointer", "datePointer", "donePointer")
                        : Set.of("path", "subjectPointer"));
        String urlPath = text(node, "path", path + ".path", 1024);
        relative(urlPath, path + ".path");
        return new Probe(
                urlPath,
                pointer(node, "subjectPointer", path),
                today ? pointer(node, "datePointer", path) : null,
                today ? pointer(node, "donePointer", path) : null);
    }

    private static Step step(JsonNode node, String path) {
        String id = identifier(node, "id", path, false);
        text(node, "name", path + ".name", 128);
        Type type;
        EffectKind effect;
        try {
            type = Type.valueOf(text(node, "type", path + ".type", 32));
        } catch (IllegalArgumentException ex) {
            throw invalid(path + ".type", "UNSUPPORTED_STEP");
        }
        try {
            effect = EffectKind.valueOf(text(node, "effect", path + ".effect", 32));
        } catch (IllegalArgumentException ex) {
            throw invalid(path + ".effect", "INVALID_EFFECT");
        }
        String onFailure = text(node, "onFailure", path + ".onFailure", 16);
        if (!Set.of("ABORT", "CONTINUE").contains(onFailure)
                || effect != EffectKind.READ_ONLY && !"ABORT".equals(onFailure)) {
            throw invalid(path + ".onFailure", "INVALID_FAILURE_POLICY");
        }
        if (effect != EffectKind.READ_ONLY && type != Type.REQUEST) {
            throw invalid(path + ".effect", "INVALID_EFFECT_STEP");
        }
        int timeout = integer(node, "timeoutMs", path + ".timeoutMs", 1, 60_000);
        Set<String> keys = new HashSet<>(COMMON);
        switch (type) {
            case REQUEST, NAVIGATE -> request(node, path, keys, type, effect);
            case EXTRACT -> extraction(node, path, keys);
            case ASSERT, BRANCH -> {
                keys.addAll(Set.of("variable", "operator", "value"));
                identifier(node, "variable", path, false);
                String operator = text(node, "operator", path + ".operator", 16);
                if (!Set.of("EQUALS", "NOT_EQUALS", "EXISTS").contains(operator)
                        || !"EXISTS".equals(operator) && !node.path("value").isValueNode()) {
                    throw invalid(path + ".operator", "INVALID_COMPARISON");
                }
                if (type == Type.BRANCH) {
                    keys.addAll(Set.of("ifTrue", "ifFalse"));
                    identifier(node, "ifTrue", path, false);
                    identifier(node, "ifFalse", path, false);
                }
            }
            case SET_VARIABLE -> {
                keys.addAll(Set.of("variable", "value", "sensitive"));
                identifier(node, "variable", path, true);
                if (!node.path("value").isValueNode()) {
                    throw invalid(path + ".value", "EXPECTED_SCALAR");
                }
                optionalBoolean(node, "sensitive", path);
            }
            case WAIT_FOR -> {
                keys.add("delayMs");
                integer(node, "delayMs", path + ".delayMs", 1, timeout);
            }
            case CLEAR_SITE_SESSION -> {}
        }
        object(node, path, keys);
        return new Step(id, type, effect, timeout, "CONTINUE".equals(onFailure), node.deepCopy());
    }

    private static void extraction(JsonNode node, String path, Set<String> keys) {
        keys.addAll(Set.of(
                "extractor",
                "sourceVariable",
                "pointer",
                "pattern",
                "captureGroup",
                "selector",
                "attribute",
                "variable",
                "sensitive"));
        String extractor = text(node, "extractor", path + ".extractor", 24);
        identifier(node, "variable", path, true);
        if (node.has("sourceVariable")) {
            identifier(node, "sourceVariable", path, false);
        }
        optionalBoolean(node, "sensitive", path);
        switch (extractor) {
            case "JSON_POINTER" -> {
                pointer(node, "pointer", path);
                requireAbsent(node, path, Set.of("pattern", "captureGroup", "selector", "attribute"));
            }
            case "REGEX" -> {
                String expression = text(node, "pattern", path + ".pattern", 2048);
                int group = integer(node, "captureGroup", path + ".captureGroup", 0, 100);
                try {
                    if (group > Pattern.compile(expression).matcher("").groupCount()) {
                        throw invalid(path + ".captureGroup", "INVALID_REGEX_GROUP");
                    }
                } catch (IllegalArgumentException ex) {
                    if (ex instanceof Invalid invalid) {
                        throw invalid;
                    }
                    throw invalid(path + ".pattern", "INVALID_REGEX");
                }
                requireAbsent(node, path, Set.of("pointer", "selector", "attribute"));
            }
            case "HTML_CSS" -> {
                String selector = text(node, "selector", path + ".selector", 512);
                if (selector.isBlank() || selector.chars().anyMatch(Character::isISOControl)) {
                    throw invalid(path + ".selector", "INVALID_SELECTOR");
                }
                if (node.has("attribute")) {
                    String attribute = text(node, "attribute", path + ".attribute", 64);
                    if (!attribute.matches("[a-zA-Z_:][a-zA-Z0-9_:.-]{0,63}")) {
                        throw invalid(path + ".attribute", "INVALID_ATTRIBUTE");
                    }
                }
                requireAbsent(node, path, Set.of("pointer", "pattern", "captureGroup"));
            }
            default -> throw invalid(path + ".extractor", "UNSUPPORTED_EXTRACTOR");
        }
    }

    private static void request(JsonNode node, String path, Set<String> keys, Type type, EffectKind effect) {
        keys.addAll(Set.of("url", "query"));
        String url = text(node, "url", path + ".url", 1024);
        relative(url.replaceAll("[$][{][a-zA-Z][a-zA-Z0-9_]{0,63}[}]", "x"), path + ".url");
        stringMap(node.path("query"), path + ".query", false);
        if (type == Type.NAVIGATE) {
            return;
        }
        keys.addAll(Set.of(
                "method", "headers", "body", "bodyMode", "expectedStatus", "role", "resultPointer", "resultValue"));
        String method = text(node, "method", path + ".method", 8);
        if (!Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE").contains(method)
                || effect == EffectKind.READ_ONLY && !Set.of("GET", "HEAD").contains(method)) {
            throw invalid(path + ".method", "INVALID_METHOD");
        }
        stringMap(node.path("headers"), path + ".headers", true);
        if (node.has("expectedStatus")) {
            integer(node, "expectedStatus", path + ".expectedStatus", 200, 299);
        }
        if (node.has("body")) {
            String mode = text(node, "bodyMode", path + ".bodyMode", 16);
            if (Set.of("GET", "HEAD").contains(method)
                    || !Set.of("JSON", "FORM").contains(mode)
                    || "FORM".equals(mode) && !node.path("body").isObject()) {
                throw invalid(path + ".body", "INVALID_BODY");
            }
        } else if (node.has("bodyMode")) {
            throw invalid(path + ".bodyMode", "BODY_REQUIRED");
        }
        if (effect != EffectKind.READ_ONLY) {
            String role = text(node, "role", path + ".role", 16);
            if (!Set.of("LOGIN", "LOGOUT", "ACTION").contains(role)) {
                throw invalid(path + ".role", "INVALID_EFFECT_ROLE");
            }
            pointer(node, "resultPointer", path);
            if (!node.path("resultValue").isValueNode()
                    || node.path("resultValue").isNull()) {
                throw invalid(path + ".resultValue", "RESULT_ASSERTION_REQUIRED");
            }
        } else if (node.has("role") || node.has("resultPointer") || node.has("resultValue")) {
            throw invalid(path, "UNEXPECTED_WRITE_ASSERTION");
        }
    }

    private static void validateGraph(List<Step> steps, Map<String, Integer> ids) {
        int[] depth = new int[steps.size()];
        boolean[] reached = new boolean[steps.size()];
        reached[0] = true;
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            String path = "content.steps[" + i + "]";
            if (!reached[i]) {
                throw invalid(path, "UNREACHABLE_STEP");
            }
            if (step.type() != Type.BRANCH) {
                if (i + 1 < steps.size()) {
                    reached[i + 1] = true;
                    depth[i + 1] = Math.max(depth[i + 1], depth[i]);
                }
                continue;
            }
            for (String label : List.of("ifTrue", "ifFalse")) {
                Integer next = ids.get(step.parameters().path(label).asString());
                if (next == null || next <= i || depth[i] >= 8) {
                    throw invalid(path + "." + label, "INVALID_BRANCH_TARGET_OR_DEPTH");
                }
                for (int skipped = i + 1; skipped < next; skipped++) {
                    if (steps.get(skipped).effect() != EffectKind.READ_ONLY) {
                        throw invalid(path + "." + label, "BRANCH_SKIPS_REQUIRED_ACTION");
                    }
                }
                reached[next] = true;
                depth[next] = Math.max(depth[next], depth[i] + 1);
            }
            if (step.continueOnFailure() && i + 1 < steps.size()) {
                reached[i + 1] = true;
                depth[i + 1] = Math.max(depth[i + 1], depth[i]);
            }
        }
    }

    private static void stringMap(JsonNode node, String path, boolean headers) {
        if (node.isMissingNode()) {
            return;
        }
        if (!node.isObject() || node.size() > 32) {
            throw invalid(path, "EXPECTED_STRING_MAP");
        }
        for (var property : node.properties()) {
            if (!property.getValue().isString()
                    || property.getKey().length() > 128
                    || property.getValue().asString().length() > 16_384) {
                throw invalid(path, "EXPECTED_STRING_MAP");
            }
            if (headers) {
                try {
                    CheckinHttpTransport.validateHeader(property.getKey(), "");
                } catch (CheckinHttpTransport.Failure ex) {
                    throw invalid(path, "INVALID_HEADER_NAME");
                }
                String key = property.getKey().toLowerCase(java.util.Locale.ROOT);
                String value = property.getValue().asString();
                if ("authorization".equals(key)
                        && !Set.of("$" + "{accessToken}", "Bearer $" + "{accessToken}")
                                .contains(value)) {
                    throw invalid(path, "SECRET_REFERENCE_REQUIRED");
                }
                if (Set.of("x-api-key", "x-auth-token").contains(key)) {
                    throw invalid(path, "SECRET_REFERENCE_UNSUPPORTED");
                }
            }
        }
    }

    private static void requireAbsent(JsonNode node, String path, Set<String> fields) {
        for (String field : fields) {
            if (node.has(field)) {
                throw invalid(path + "." + field, "UNEXPECTED_FIELD");
            }
        }
    }

    static URI relative(String value, String path) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ex) {
            throw invalid(path, "INVALID_RELATIVE_PATH");
        }
        if (!value.startsWith("/")
                || value.startsWith("//")
                || uri.getRawAuthority() != null
                || uri.getRawFragment() != null
                || uri.getRawQuery() != null
                || !uri.normalize().equals(uri)) {
            throw invalid(path, "INVALID_RELATIVE_PATH");
        }
        return uri;
    }

    private static void object(JsonNode node, String path, Set<String> keys) {
        if (!node.isObject()) {
            throw invalid(path, "EXPECTED_OBJECT");
        }
        if (node.properties().stream().anyMatch(property -> !keys.contains(property.getKey()))) {
            throw invalid(path, "UNKNOWN_FIELD");
        }
    }

    private static JsonPointer pointer(JsonNode node, String field, String path) {
        String value = text(node, field, path + "." + field, 512);
        if (!value.startsWith("/")
                || java.util.regex.Pattern.compile("~(?![01])").matcher(value).find()) {
            throw invalid(path + "." + field, "INVALID_JSON_POINTER");
        }
        return JsonPointer.compile(value);
    }

    private static void optionalBoolean(JsonNode node, String field, String path) {
        if (node.has(field) && !node.path(field).isBoolean()) {
            throw invalid(path + "." + field, "EXPECTED_BOOLEAN");
        }
    }

    private static String identifier(JsonNode node, String field, String path, boolean writable) {
        String name = text(node, field, path + "." + field, 64);
        if (!IDENTIFIER.matcher(name).matches() || writable && CONTEXT_VARIABLES.contains(name)) {
            throw invalid(path + "." + field, "INVALID_IDENTIFIER");
        }
        return name;
    }

    private static String text(JsonNode node, String field, String path, int max) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank() || value.asString().length() > max) {
            throw invalid(path, "INVALID_TEXT");
        }
        return value.asString();
    }

    private static int integer(JsonNode node, String field, String path, int min, int max) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < min || value.asInt() > max) {
            throw invalid(path, "OUT_OF_RANGE");
        }
        return value.asInt();
    }

    static Invalid invalid(String path, String code) {
        return new Invalid(path, code);
    }

    enum Type {
        REQUEST,
        NAVIGATE,
        EXTRACT,
        ASSERT,
        SET_VARIABLE,
        BRANCH,
        WAIT_FOR,
        CLEAR_SITE_SESSION
    }

    record Probe(String path, JsonPointer subject, JsonPointer date, JsonPointer done) {}

    record Step(
            String id, Type type, EffectKind effect, int timeoutMs, boolean continueOnFailure, JsonNode parameters) {}

    record Compiled(Probe identity, Probe today, List<Step> steps, Map<String, Integer> ids) {}

    static final class Invalid extends IllegalArgumentException {
        private final String path;
        private final String code;

        Invalid(String path, String code) {
            super(path + ": " + code);
            this.path = path;
            this.code = code;
        }

        String path() {
            return path;
        }

        String code() {
            return code;
        }
    }
}
