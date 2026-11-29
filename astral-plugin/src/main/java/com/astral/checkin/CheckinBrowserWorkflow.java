package com.astral.checkin;

import com.astral.job.api.JobContext.EffectKind;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** Browser-only immutable DSL. Compilation performs no browser, network, credential or database work. */
public final class CheckinBrowserWorkflow {
    public static final int MAX_DOCUMENT_BYTES = 256 * 1024;
    public static final int MAX_STEPS = 100;
    public static final int MAX_VISITS = 200;
    public static final int MAX_BRANCH_DEPTH = 8;
    public static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_VARIABLE_BYTES = 256 * 1024;
    private static final Set<String> COMMON = Set.of("id", "name", "type", "timeoutMs", "effect", "onFailure");
    private static final Set<String> RESERVED = Set.of("subject", "businessDate", "accessToken");

    private CheckinBrowserWorkflow() {}

    public enum Type {
        NAVIGATE,
        CLICK,
        FILL,
        WAIT_FOR,
        EXTRACT,
        ASSERT,
        SET_VARIABLE,
        BRANCH,
        CLEAR_SITE_SESSION,
        REQUEST,
        VERIFY
    }

    public enum Load {
        COMMIT,
        DOMCONTENTLOADED,
        LOAD
    }

    public enum WaitState {
        ATTACHED,
        DETACHED,
        VISIBLE,
        HIDDEN
    }

    public enum Operator {
        EQUALS,
        NOT_EQUALS,
        EXISTS
    }

    public enum Source {
        TEXT,
        ATTRIBUTE,
        VALUE
    }

    public record DomValue(String selector, Source source, String attribute) {}
    /** Identity/date/done are read from the target DOM, never inferred from local execution time or a missing button. */
    public record Probe(
            String path,
            DomValue subject,
            DomValue date,
            DomValue done,
            JsonNode doneValue,
            Load waitUntil,
            int timeoutMs,
            JsonIdentity json) {}

    public record JsonIdentity(
            Map<String, String> headers, String subjectPointer, String successPointer, JsonNode successValue) {}

    public record Completion(String stepId, String successPointer, JsonNode successValue) {}

    public sealed interface Action
            permits Navigate, Click, Fill, WaitFor, Extract, Condition, SetVariable, ClearSession, Request, Verify {}

    public record Navigate(String path, Load waitUntil) implements Action {}
    /** A click must have an observable completion condition. No form.submit or HTTP fallback exists. */
    public record Click(String selector, String waitForSelector, WaitState waitState, String expectedPath)
            implements Action {}

    public record Fill(String selector, String value, String secretRef) implements Action {}

    public record WaitFor(String selector, WaitState state, String text) implements Action {}

    public record Extract(String variable, DomValue source, boolean sensitive) implements Action {}

    public record Condition(String variable, Operator operator, JsonNode value, String thenStep, String elseStep)
            implements Action {}

    public record SetVariable(String variable, JsonNode value, boolean sensitive) implements Action {}

    public record ClearSession(String origin) implements Action {}
    /** Request remains an explicit, origin-restricted protocol action; browser clicks never become one. */
    public record Request(
            String method, String path, Map<String, String> headers, String body, List<Integer> expectedStatuses)
            implements Action {}

    public record Verify() implements Action {}

    public record Step(
            String id,
            String name,
            Type type,
            EffectKind effect,
            int timeoutMs,
            boolean continueOnFailure,
            String role,
            Action action) {}

    public record Compiled(
            Probe identity, Probe today, List<Step> steps, Map<String, Integer> ids, Completion completion) {
        public Compiled {
            steps = List.copyOf(steps);
            ids = Map.copyOf(ids);
        }
    }

    public static final class Invalid extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final String path;
        private final String code;

        public Invalid(String path, String code) {
            super(path + ": " + code);
            this.path = path;
            this.code = code;
        }

        public String path() {
            return path;
        }

        public String code() {
            return code;
        }
    }

    /** Shared publish/freeze/handler contract. The executor argument must be BROWSER. */
    public static Compiled compile(JsonNode document, String executor, String templateType) {
        if (!"BROWSER".equals(executor)) throw invalid("executorType", "EXECUTOR_UNAVAILABLE");
        if (document == null || document.toString().getBytes(StandardCharsets.UTF_8).length > MAX_DOCUMENT_BYTES)
            throw invalid("content", "DOCUMENT_LIMIT");
        object(document, "content", Set.of("schemaVersion", "identity", "today", "completion", "steps"));
        integer(document, "schemaVersion", "content.schemaVersion", 1, 1);
        Probe identity = probe(document.path("identity"), "content.identity", false);
        if (document.has("today") == document.has("completion"))
            throw invalid("content", "ONE_COMPLETION_SOURCE_REQUIRED");
        Probe today = document.has("today") ? probe(document.path("today"), "content.today", true) : null;
        JsonNode input = document.path("steps");
        if (!input.isArray() || input.isEmpty() || input.size() > MAX_STEPS)
            throw invalid("content.steps", "STEP_COUNT");
        List<Step> steps = new ArrayList<>();
        Map<String, Integer> ids = new HashMap<>();
        List<String> roles = new ArrayList<>();
        for (int index = 0; index < input.size(); index++) {
            Step step = step(input.get(index), "content.steps[" + index + "]");
            if (ids.putIfAbsent(step.id(), index) != null)
                throw invalid("content.steps[" + index + "].id", "DUPLICATE_STEP");
            if (step.effect() != EffectKind.READ_ONLY) roles.add(step.role());
            steps.add(step);
        }
        List<String> expected = switch (templateType) {
            case "LOGIN_REWARD" -> List.of("LOGIN");
            case "RELOGIN_REWARD" -> List.of("LOGOUT", "LOGIN");
            case "BUTTON_REWARD" -> List.of("ACTION");
            default -> throw invalid("templateType", "UNSUPPORTED_TEMPLATE");
        };
        if (!roles.equals(expected)) throw invalid("content.steps", "INVALID_TEMPLATE_EFFECT_SEQUENCE");
        validateGraph(steps, ids);
        Completion completion = null;
        if (document.has("completion")) {
            JsonNode node = document.path("completion");
            object(node, "content.completion", Set.of("type", "stepId", "successPointer", "successValue"));
            if (!"RESPONSE".equals(text(node, "type", "content.completion.type", 16)))
                throw invalid("content.completion.type", "UNSUPPORTED_COMPLETION");
            String stepId = identifier(node, "stepId", "content.completion", false);
            if (steps.size() != 1
                    || !stepId.equals(steps.getFirst().id())
                    || steps.getFirst().effect() == EffectKind.READ_ONLY
                    || !(steps.getFirst().action() instanceof Request request)
                    || !Set.of("POST", "PUT", "PATCH").contains(request.method())
                    || !request.expectedStatuses().equals(List.of(200)))
                throw invalid("content.completion.stepId", "SINGLE_WRITE_REQUEST_REQUIRED");
            JsonNode expectedValue = scalar(node.path("successValue"), "content.completion.successValue");
            if (expectedValue.isNull()) throw invalid("content.completion.successValue", "EXPLICIT_PROOF_REQUIRED");
            if (identity.json() == null) throw invalid("content.identity", "JSON_IDENTITY_REQUIRED");
            completion = new Completion(stepId, pointer(node, "successPointer", "content.completion"), expectedValue);
        }
        return new Compiled(identity, today, steps, ids, completion);
    }

    private static Probe probe(JsonNode node, String path, boolean today) {
        if (!today && "JSON".equals(node.path("format").asString())) {
            object(
                    node,
                    path,
                    Set.of(
                            "format",
                            "path",
                            "headers",
                            "subjectPointer",
                            "successPointer",
                            "successValue",
                            "timeoutMs"));
            String target = text(node, "path", path + ".path", 1024);
            relative(target, path + ".path");
            JsonNode expected = scalar(node.path("successValue"), path + ".successValue");
            if (expected.isNull()) throw invalid(path + ".successValue", "EXPLICIT_PROOF_REQUIRED");
            var json = new JsonIdentity(
                    headers(node.path("headers"), path + ".headers"),
                    pointer(node, "subjectPointer", path),
                    pointer(node, "successPointer", path),
                    expected);
            return new Probe(
                    target,
                    null,
                    null,
                    null,
                    null,
                    Load.DOMCONTENTLOADED,
                    optionalInteger(node, "timeoutMs", path, 15000, 1, 60000),
                    json);
        }
        Set<String> keys = new HashSet<>(Set.of("path", "subject", "waitUntil", "timeoutMs"));
        if (today) keys.addAll(Set.of("date", "done", "doneValue"));
        object(node, path, keys);
        String target = text(node, "path", path + ".path", 1024);
        relative(target, path + ".path");
        DomValue subject = dom(node.path("subject"), path + ".subject");
        JsonNode doneValue = today ? scalar(node.path("doneValue"), path + ".doneValue") : null;
        if (today && doneValue.isNull()) throw invalid(path + ".doneValue", "EXPLICIT_PROOF_REQUIRED");
        return new Probe(
                target,
                subject,
                today ? dom(node.path("date"), path + ".date") : null,
                today ? dom(node.path("done"), path + ".done") : null,
                doneValue,
                optionalEnum(node, "waitUntil", path, Load.class, Load.DOMCONTENTLOADED),
                optionalInteger(node, "timeoutMs", path, 15000, 1, 60000),
                null);
    }

    private static String pointer(JsonNode node, String field, String path) {
        String value = text(node, field, path + "." + field, 512);
        if (!value.startsWith("/") || value.matches(".*~([^01]|$).*"))
            throw invalid(path + "." + field, "INVALID_JSON_POINTER");
        try {
            tools.jackson.core.JsonPointer.compile(value);
        } catch (IllegalArgumentException failure) {
            throw invalid(path + "." + field, "INVALID_JSON_POINTER");
        }
        return value;
    }

    private static DomValue dom(JsonNode node, String path) {
        object(node, path, Set.of("selector", "source", "attribute"));
        String selector = selector(node, "selector", path);
        Source source = optionalEnum(node, "source", path, Source.class, Source.TEXT);
        String attribute = null;
        if (source == Source.ATTRIBUTE) {
            attribute = text(node, "attribute", path + ".attribute", 64);
            if (!attribute.matches("[a-zA-Z][a-zA-Z0-9:_-]{0,63}"))
                throw invalid(path + ".attribute", "INVALID_ATTRIBUTE");
        } else absent(node, path, Set.of("attribute"));
        return new DomValue(selector, source, attribute);
    }

    private static Step step(JsonNode node, String path) {
        if (node == null || !node.isObject()) throw invalid(path, "EXPECTED_OBJECT");
        String id = identifier(node, "id", path, false);
        String name = text(node, "name", path + ".name", 128);
        Type type = requiredEnum(node, "type", path, Type.class);
        EffectKind effect = requiredEnum(node, "effect", path, EffectKind.class);
        int timeout = integer(node, "timeoutMs", path + ".timeoutMs", 1, 60000);
        String failure = text(node, "onFailure", path + ".onFailure", 16);
        if (!Set.of("ABORT", "CONTINUE").contains(failure)
                || effect != EffectKind.READ_ONLY && !"ABORT".equals(failure)
                || type == Type.VERIFY && !"ABORT".equals(failure))
            throw invalid(path + ".onFailure", "INVALID_FAILURE_POLICY");
        if (effect != EffectKind.READ_ONLY
                && !Set.of(Type.NAVIGATE, Type.CLICK, Type.FILL, Type.REQUEST).contains(type))
            throw invalid(path + ".effect", "INVALID_EFFECT_STEP");
        Set<String> keys = new HashSet<>(COMMON);
        String role = null;
        if (effect != EffectKind.READ_ONLY) {
            keys.add("role");
            role = text(node, "role", path + ".role", 16);
            if (!Set.of("LOGIN", "LOGOUT", "ACTION").contains(role))
                throw invalid(path + ".role", "INVALID_EFFECT_ROLE");
        }
        Action action = switch (type) {
            case NAVIGATE -> {
                keys.addAll(Set.of("path", "waitUntil"));
                String target = text(node, "path", path + ".path", 1024);
                relative(target, path + ".path");
                yield new Navigate(target, optionalEnum(node, "waitUntil", path, Load.class, Load.DOMCONTENTLOADED));
            }
            case CLICK -> {
                keys.addAll(Set.of("selector", "waitForSelector", "waitState", "expectedPath"));
                String target = selector(node, "selector", path);
                String wait = node.has("waitForSelector") ? selector(node, "waitForSelector", path) : null;
                String expected =
                        node.has("expectedPath") ? text(node, "expectedPath", path + ".expectedPath", 1024) : null;
                if (expected != null) relative(expected, path + ".expectedPath");
                if (wait == null && expected == null) throw invalid(path, "CLICK_COMPLETION_REQUIRED");
                if (wait == null && node.has("waitState")) throw invalid(path + ".waitState", "WAIT_SELECTOR_REQUIRED");
                yield new Click(
                        target,
                        wait,
                        optionalEnum(node, "waitState", path, WaitState.class, WaitState.VISIBLE),
                        expected);
            }
            case FILL -> {
                keys.addAll(Set.of("selector", "value", "secretRef"));
                String target = selector(node, "selector", path);
                if (node.has("value") == node.has("secretRef")) throw invalid(path, "ONE_FILL_SOURCE_REQUIRED");
                String value =
                        node.has("value") ? boundedString(node.path("value"), path + ".value", 4096, true) : null;
                String secret = node.has("secretRef") ? identifier(node, "secretRef", path, false) : null;
                if (secret != null && !"ABORT".equals(failure))
                    throw invalid(path + ".onFailure", "SECRET_FILL_MUST_ABORT");
                yield new Fill(target, value, secret);
            }
            case WAIT_FOR -> {
                keys.addAll(Set.of("selector", "state", "text"));
                String wait = selector(node, "selector", path);
                String expected =
                        node.has("text") ? boundedString(node.path("text"), path + ".text", 4096, true) : null;
                WaitState state = optionalEnum(node, "state", path, WaitState.class, WaitState.VISIBLE);
                if (expected != null && (state == WaitState.DETACHED || state == WaitState.HIDDEN))
                    throw invalid(path, "WAIT_TEXT_STATE_CONFLICT");
                yield new WaitFor(wait, state, expected);
            }
            case EXTRACT -> {
                keys.addAll(Set.of("variable", "dom", "sensitive"));
                yield new Extract(
                        identifier(node, "variable", path, true),
                        dom(node.path("dom"), path + ".dom"),
                        optionalBoolean(node, "sensitive", path, false));
            }
            case ASSERT, BRANCH -> {
                keys.addAll(Set.of("variable", "operator", "value"));
                String variable = identifier(node, "variable", path, false);
                Operator operator = requiredEnum(node, "operator", path, Operator.class);
                JsonNode value = operator == Operator.EXISTS ? null : scalar(node.path("value"), path + ".value");
                if (operator == Operator.EXISTS && node.has("value")) throw invalid(path + ".value", "UNUSED_FIELD");
                String thenStep = null, elseStep = null;
                if (type == Type.BRANCH) {
                    keys.addAll(Set.of("thenStep", "elseStep"));
                    thenStep = identifier(node, "thenStep", path, false);
                    elseStep = identifier(node, "elseStep", path, false);
                }
                if (type == Type.ASSERT && RESERVED.contains(variable) && !"ABORT".equals(failure))
                    throw invalid(path + ".onFailure", "IDENTITY_ASSERT_MUST_ABORT");
                yield new Condition(variable, operator, value, thenStep, elseStep);
            }
            case SET_VARIABLE -> {
                keys.addAll(Set.of("variable", "value", "sensitive"));
                yield new SetVariable(
                        identifier(node, "variable", path, true),
                        scalar(node.path("value"), path + ".value"),
                        optionalBoolean(node, "sensitive", path, false));
            }
            case CLEAR_SITE_SESSION -> {
                keys.add("origin");
                String origin = text(node, "origin", path + ".origin", 1024);
                URI uri = uri(origin, path + ".origin");
                if (uri.getHost() == null
                        || uri.getRawUserInfo() != null
                        || uri.getRawQuery() != null
                        || uri.getRawFragment() != null
                        || uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())
                        || !Set.of("https", "http").contains(uri.getScheme()))
                    throw invalid(path + ".origin", "INVALID_ORIGIN");
                yield new ClearSession(origin);
            }
            case REQUEST -> {
                keys.addAll(Set.of("method", "path", "headers", "body", "expectedStatuses"));
                String method = text(node, "method", path + ".method", 8);
                if (!Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE").contains(method))
                    throw invalid(path + ".method", "INVALID_METHOD");
                if (effect == EffectKind.READ_ONLY && !Set.of("GET", "HEAD").contains(method))
                    throw invalid(path + ".effect", "WRITE_MUST_BE_DECLARED");
                String target = text(node, "path", path + ".path", 1024);
                relative(target, path + ".path");
                Map<String, String> headers = headers(node.path("headers"), path + ".headers");
                String body = node.has("body") ? boundedString(node.path("body"), path + ".body", 65536, true) : null;
                if (body != null && Set.of("GET", "HEAD").contains(method))
                    throw invalid(path + ".body", "GET_BODY_FORBIDDEN");
                JsonNode statuses = node.path("expectedStatuses");
                if (!statuses.isArray() || statuses.isEmpty() || statuses.size() > 16)
                    throw invalid(path + ".expectedStatuses", "STATUS_LIST_REQUIRED");
                List<Integer> codes = new ArrayList<>();
                for (JsonNode code : statuses) {
                    if (!code.isIntegralNumber() || !code.canConvertToInt() || code.asInt() < 100 || code.asInt() > 599)
                        throw invalid(path + ".expectedStatuses", "INVALID_STATUS");
                    if (codes.contains(code.asInt())) throw invalid(path + ".expectedStatuses", "DUPLICATE_STATUS");
                    codes.add(code.asInt());
                }
                yield new Request(method, target, headers, body, List.copyOf(codes));
            }
            case VERIFY -> new Verify();
        };
        object(node, path, keys);
        return new Step(id, name, type, effect, timeout, "CONTINUE".equals(failure), role, action);
    }

    private static Map<String, String> headers(JsonNode node, String path) {
        if (node.isMissingNode()) return Map.of();
        if (!node.isObject() || node.size() > 32) throw invalid(path, "INVALID_HEADERS");
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            String name = entry.getKey();
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (!name.matches("[A-Za-z0-9!#$%&'*+.^_|~-]{1,64}")
                    || Set.of(
                                    "host",
                                    "cookie",
                                    "authorization",
                                    "proxy-authorization",
                                    "content-length",
                                    "connection",
                                    "origin",
                                    "referer")
                            .contains(lower)
                    || lower.startsWith("sec-")
                    || lower.startsWith("proxy-")) throw invalid(path, "FORBIDDEN_HEADER");
            String value = boundedString(entry.getValue(), path + "." + name, 4096, true);
            if (value.indexOf(13) >= 0
                    || value.indexOf(10) >= 0
                    || result.keySet().stream().anyMatch(existing -> existing.equalsIgnoreCase(name)))
                throw invalid(path, "INVALID_HEADER");
            result.put(name, value);
        }
        return Map.copyOf(result);
    }

    private static void validateGraph(List<Step> steps, Map<String, Integer> ids) {
        List<List<Integer>> edges = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) {
            Step step = steps.get(index);
            List<Integer> next = new ArrayList<>();
            if (step.type() == Type.BRANCH) {
                Condition branch = (Condition) step.action();
                for (String target : List.of(branch.thenStep(), branch.elseStep())) {
                    Integer destination = ids.get(target);
                    if (destination == null) throw invalid("content.steps[" + index + "]", "UNKNOWN_BRANCH_TARGET");
                    next.add(destination);
                }
            } else if (index + 1 < steps.size()) next.add(index + 1);
            edges.add(List.copyOf(next));
        }
        int[] colors = new int[steps.size()], depth = new int[steps.size()];
        for (int index = 0; index < steps.size(); index++) visit(index, steps, edges, colors, depth);
        boolean[] reachable = new boolean[steps.size()];
        mark(0, edges, reachable);
        for (int index = 0; index < reachable.length; index++)
            if (!reachable[index]) throw invalid("content.steps[" + index + "]", "UNREACHABLE_STEP");
        // Branches cannot skip a declared business side effect. Read-only branches can select different DOM
        // observations.
        List<List<Integer>> predecessors = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) predecessors.add(new ArrayList<>());
        for (int index = 0; index < edges.size(); index++)
            for (int next : edges.get(index)) predecessors.get(next).add(index);
        List<Set<Integer>> dominators = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) dominators.add(new HashSet<>());
        boolean[] calculated = new boolean[steps.size()];
        for (int index = 0; index < steps.size(); index++) dominate(index, predecessors, dominators, calculated);
        for (int index = 0; index < steps.size(); index++)
            if (steps.get(index).effect() != EffectKind.READ_ONLY)
                for (int terminal = 0; terminal < steps.size(); terminal++)
                    if (edges.get(terminal).isEmpty()
                            && !dominators.get(terminal).contains(index))
                        throw invalid("content.steps[" + index + "]", "BRANCH_SKIPS_REQUIRED_EFFECT");
    }

    private static int visit(int current, List<Step> steps, List<List<Integer>> edges, int[] colors, int[] depth) {
        if (colors[current] == 1) throw invalid("content.steps[" + current + "]", "CYCLIC_GRAPH");
        if (colors[current] == 2) return depth[current];
        colors[current] = 1;
        int max = 0;
        for (int next : edges.get(current)) max = Math.max(max, visit(next, steps, edges, colors, depth));
        int result = max + (steps.get(current).type() == Type.BRANCH ? 1 : 0);
        if (result > MAX_BRANCH_DEPTH) throw invalid("content.steps[" + current + "]", "BRANCH_DEPTH");
        colors[current] = 2;
        depth[current] = result;
        return result;
    }

    private static void mark(int current, List<List<Integer>> edges, boolean[] reachable) {
        if (reachable[current]) return;
        reachable[current] = true;
        for (int next : edges.get(current)) mark(next, edges, reachable);
    }

    private static Set<Integer> dominate(
            int index, List<List<Integer>> predecessors, List<Set<Integer>> dominators, boolean[] calculated) {
        if (calculated[index]) return dominators.get(index);
        Set<Integer> common = new HashSet<>();
        boolean first = true;
        for (int parent : predecessors.get(index)) {
            Set<Integer> previous = dominate(parent, predecessors, dominators, calculated);
            if (first) {
                common.addAll(previous);
                first = false;
            } else common.retainAll(previous);
        }
        common.add(index);
        dominators.set(index, common);
        calculated[index] = true;
        return common;
    }

    public static URI relative(String value, String path) {
        String normalized = templatePath(value, path);
        URI uri = uri(normalized, path);
        if (uri.isAbsolute()
                || uri.getRawAuthority() != null
                || !normalized.startsWith("/")
                || normalized.startsWith("//")
                || uri.getRawFragment() != null
                || normalized.indexOf('\\') >= 0
                || normalized.chars().anyMatch(character -> character <= 32 || character == 127))
            throw invalid(path, "RELATIVE_PATH_REQUIRED");
        return uri;
    }

    private static String templatePath(String value, String path) {
        StringBuilder result = new StringBuilder();
        int offset = 0;
        while (offset < value.length()) {
            int opening = value.indexOf("${", offset);
            if (opening < 0) {
                result.append(value, offset, value.length());
                break;
            }
            result.append(value, offset, opening);
            int closing = value.indexOf('}', opening + 2);
            if (closing < 0 || !value.substring(opening + 2, closing).matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"))
                throw invalid(path, "INVALID_TEMPLATE_VARIABLE");
            result.append("variable");
            offset = closing + 1;
        }
        return result.toString();
    }

    private static URI uri(String value, String path) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException malformed) {
            throw invalid(path, "INVALID_URI");
        }
    }

    private static String selector(JsonNode node, String field, String path) {
        String selector = text(node, field, path + "." + field, 1024);
        String lower = selector.toLowerCase(java.util.Locale.ROOT);
        if (selector.contains(">>")
                || lower.startsWith("xpath=")
                || lower.startsWith("javascript:")
                || selector.chars().anyMatch(character -> character == 0 || character == 10 || character == 13))
            throw invalid(path + "." + field, "CSS_SELECTOR_REQUIRED");
        return selector;
    }

    private static void object(JsonNode node, String path, Set<String> allowed) {
        if (node == null || !node.isObject()) throw invalid(path, "EXPECTED_OBJECT");
        for (Map.Entry<String, JsonNode> entry : node.properties())
            if (!allowed.contains(entry.getKey())) throw invalid(path + "." + entry.getKey(), "UNKNOWN_FIELD");
    }

    private static void absent(JsonNode node, String path, Set<String> fields) {
        for (String field : fields) if (node.has(field)) throw invalid(path + "." + field, "UNUSED_FIELD");
    }

    private static String identifier(JsonNode node, String field, String path, boolean writable) {
        String value = text(node, field, path + "." + field, 64);
        if (!value.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}") || writable && RESERVED.contains(value))
            throw invalid(path + "." + field, "INVALID_IDENTIFIER");
        return value;
    }

    private static JsonNode scalar(JsonNode node, String path) {
        if (node == null
                || node.isMissingNode()
                || !node.isValueNode()
                || node.toString().length() > 4096) throw invalid(path, "BOUNDED_SCALAR_REQUIRED");
        return node.deepCopy();
    }

    private static String text(JsonNode node, String field, String path, int max) {
        return boundedString(node.path(field), path, max, false);
    }

    private static String boundedString(JsonNode value, String path, int max, boolean empty) {
        if (!value.isString()
                || !empty && value.asString().isBlank()
                || value.asString().length() > max) throw invalid(path, "INVALID_TEXT");
        return value.asString();
    }

    private static int integer(JsonNode node, String field, String path, int min, int max) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < min || value.asInt() > max)
            throw invalid(path, "OUT_OF_RANGE");
        return value.asInt();
    }

    private static int optionalInteger(JsonNode node, String field, String path, int fallback, int min, int max) {
        return node.has(field) ? integer(node, field, path + "." + field, min, max) : fallback;
    }

    private static boolean optionalBoolean(JsonNode node, String field, String path, boolean fallback) {
        if (!node.has(field)) return fallback;
        if (!node.path(field).isBoolean()) throw invalid(path + "." + field, "EXPECTED_BOOLEAN");
        return node.path(field).asBoolean();
    }

    private static <E extends Enum<E>> E requiredEnum(JsonNode node, String field, String path, Class<E> type) {
        String value = text(node, field, path + "." + field, 64);
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException invalid) {
            throw invalid(path + "." + field, "INVALID_ENUM");
        }
    }

    private static <E extends Enum<E>> E optionalEnum(
            JsonNode node, String field, String path, Class<E> type, E fallback) {
        return node.has(field) ? requiredEnum(node, field, path, type) : fallback;
    }

    private static Invalid invalid(String path, String code) {
        return new Invalid(path, code);
    }
}
