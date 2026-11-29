package com.astral.checkin;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import java.util.Map;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;

/** Bounded extractors and typed, non-evaluating workflow interpolation. */
final class CheckinWorkflowValues {
    private static final int MAX_PATTERN_LENGTH = 2048;
    private static final int MAX_SELECTOR_LENGTH = 512;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z][A-Za-z0-9_]{0,63})}");

    private CheckinWorkflowValues() {}

    static Value json(JsonNode source, JsonPointer pointer, boolean sensitive) {
        JsonNode value = source.at(pointer);
        if (value.isMissingNode() || value.isNull() || !value.isValueNode()) {
            throw new ExtractionFailure("VALUE_NOT_FOUND");
        }
        String content = value.isString() ? value.asString() : value.toString();
        return new Value(content, sensitive);
    }

    static Value regex(String source, String expression, int captureGroup, boolean sensitive) {
        if (source == null
                || source.length() > CheckinHttpTransport.MAX_BODY
                || expression == null
                || expression.length() > MAX_PATTERN_LENGTH
                || captureGroup < 0) {
            throw new ExtractionFailure("INVALID_REGEX_INPUT");
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(expression);
        } catch (IllegalArgumentException ex) {
            throw new ExtractionFailure("INVALID_REGEX");
        }
        if (captureGroup > compiled.groupCount()) {
            throw new ExtractionFailure("INVALID_REGEX_GROUP");
        }
        Matcher matcher = compiled.matcher(source);
        if (!matcher.find()) {
            throw new ExtractionFailure("VALUE_NOT_FOUND");
        }
        String value = matcher.group(captureGroup);
        if (value == null || value.length() > 16_384) {
            throw new ExtractionFailure("EXTRACTED_VALUE_TOO_LARGE");
        }
        return new Value(value, sensitive);
    }

    static Value html(String source, String selector, String attribute, boolean sensitive) {
        if (source == null
                || source.length() > CheckinHttpTransport.MAX_BODY
                || selector == null
                || selector.isBlank()
                || selector.length() > MAX_SELECTOR_LENGTH
                || attribute != null && !attribute.matches("[a-zA-Z_:][a-zA-Z0-9_:.-]{0,63}")) {
            throw new ExtractionFailure("INVALID_HTML_SELECTOR");
        }
        Document document;
        try {
            document = Jsoup.parseBodyFragment(source);
        } catch (RuntimeException ex) {
            throw new ExtractionFailure("INVALID_HTML");
        }
        Element match;
        try {
            match = document.selectFirst(selector);
        } catch (RuntimeException ex) {
            throw new ExtractionFailure("INVALID_HTML_SELECTOR");
        }
        if (match == null) {
            throw new ExtractionFailure("VALUE_NOT_FOUND");
        }
        String value = attribute == null ? match.text() : match.attr(attribute);
        if (value.length() > 16_384) {
            throw new ExtractionFailure("EXTRACTED_VALUE_TOO_LARGE");
        }
        return new Value(value, sensitive);
    }

    static String interpolate(String template, Map<String, Value> values, Sink sink) {
        if (template == null || template.length() > 16_384) {
            throw new ExtractionFailure("TEMPLATE_TOO_LARGE");
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            Value value = values.get(matcher.group(1));
            if (value == null) {
                throw new ExtractionFailure("VARIABLE_NOT_FOUND");
            }
            if (value.sensitive() && sink != Sink.AUTHORIZATION_HEADER) {
                throw new ExtractionFailure("SENSITIVE_VARIABLE_SINK_REJECTED");
            }
            matcher.appendReplacement(output, Matcher.quoteReplacement(value.content()));
            if (output.length() > 16_384) {
                throw new ExtractionFailure("TEMPLATE_TOO_LARGE");
            }
        }
        matcher.appendTail(output);
        if (output.indexOf("$" + "{") >= 0 || output.length() > 16_384) {
            throw new ExtractionFailure("VARIABLE_NOT_FOUND");
        }
        return output.toString();
    }

    enum Sink {
        URL,
        QUERY,
        BODY,
        HEADER,
        AUTHORIZATION_HEADER,
        LOG
    }

    record Value(String content, boolean sensitive) {
        Value {
            if (content == null || content.length() > 16_384) {
                throw new ExtractionFailure("INVALID_VARIABLE");
            }
        }

        @Override
        public String toString() {
            return sensitive ? "Value[redacted]" : "Value[content=" + content + "]";
        }
    }

    static final class ExtractionFailure extends RuntimeException {
        ExtractionFailure(String code) {
            super(code);
        }
    }
}
