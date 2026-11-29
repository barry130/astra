package com.astral.checkin.browser;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Request values remain data: JSON strings and form members are encoded in their actual transport context. */
public final class CheckinBrowserRequestValues {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private CheckinBrowserRequestValues() {}

    public static String body(String template, Map<String, String> headers, Function<String, String> variables) {
        if (template == null) return null;
        String contentType = headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("content-type"))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse("")
                .split(";", 2)[0]
                .strip()
                .toLowerCase(Locale.ROOT);
        String body;
        if (contentType.equals("application/json") || contentType.endsWith("+json")) {
            body = JSON.writeValueAsString(json(JSON.readTree(template), variables, 0));
        } else if (contentType.equals("application/x-www-form-urlencoded")) {
            body = replace(template, variables, true);
        } else if (contentType.equals("text/plain")) {
            body = replace(template, variables, false);
        } else {
            if (template.contains("${")) throw new IllegalArgumentException("BROWSER_BODY_CONTENT_TYPE_REQUIRED");
            body = template;
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > 65536)
            throw new IllegalArgumentException("BROWSER_REQUEST_BODY_LIMIT");
        return body;
    }

    public static String header(String template, Function<String, String> variables) {
        String value = replace(template, variables, false);
        if (value.length() > 4096 || value.chars().anyMatch(character -> character < 32 || character == 127))
            throw new IllegalArgumentException("BROWSER_HEADER_VALUE_DENIED");
        return value;
    }

    private static JsonNode json(JsonNode node, Function<String, String> variables, int depth) {
        if (node == null || depth > 32) throw new IllegalArgumentException("BROWSER_JSON_BODY_INVALID");
        if (node.isString()) return JSON.valueToTree(replace(node.asString(), variables, false));
        if (node.isObject()) {
            var result = JSON.createObjectNode();
            for (var entry : node.properties()) {
                if (entry.getKey().contains("${"))
                    throw new IllegalArgumentException("BROWSER_JSON_KEY_TEMPLATE_DENIED");
                result.set(entry.getKey(), json(entry.getValue(), variables, depth + 1));
            }
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            for (JsonNode item : node) result.add(json(item, variables, depth + 1));
            return result;
        }
        return node.deepCopy();
    }

    private static String replace(String template, Function<String, String> variables, boolean form) {
        StringBuilder result = new StringBuilder();
        int offset = 0;
        while (offset < template.length()) {
            int opening = template.indexOf("${", offset);
            if (opening < 0) {
                result.append(template, offset, template.length());
                break;
            }
            result.append(template, offset, opening);
            int closing = template.indexOf('}', opening + 2);
            if (closing < 0) throw new IllegalArgumentException("BROWSER_VARIABLE_SYNTAX");
            String key = template.substring(opening + 2, closing);
            if (!key.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"))
                throw new IllegalArgumentException("BROWSER_VARIABLE_SYNTAX");
            String value = variables.apply(key);
            if (value == null) throw new IllegalArgumentException("BROWSER_VARIABLE_UNAVAILABLE");
            result.append(form ? URLEncoder.encode(value, StandardCharsets.UTF_8) : value);
            offset = closing + 1;
        }
        return result.toString();
    }
}
