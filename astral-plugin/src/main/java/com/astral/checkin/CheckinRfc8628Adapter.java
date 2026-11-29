package com.astral.checkin;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generic RFC 8628 device-flow adapter for OAuth providers declared in checkin_provider rows. Every request
 * runs through the bounded check-in transport; tokens never reach logs, {@code toString()} or exceptions.
 */
@Component
public final class CheckinRfc8628Adapter implements CheckinDeviceProviderAdapter {

    static final String TYPE = "RFC8628";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
    private static final int MAX_TOKEN_CHARS = 8_192;
    private static final int MAX_CODE_CHARS = 4_096;
    private static final int MAX_USER_CODE_CHARS = 256;
    private static final int MAX_URI_CHARS = 2_048;
    private static final long MAX_EXPIRES_SECONDS = 31_536_000L;
    private static final long DEFAULT_INTERVAL_SECONDS = 5;
    private static final long MIN_INTERVAL_SECONDS = 1;
    private static final long MAX_INTERVAL_SECONDS = 3_600;

    private final CheckinHttpTransport transport;

    CheckinRfc8628Adapter(CheckinHttpTransport transport) {
        this.transport = transport;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public DeviceAuthorization begin(DeviceProviderContext context, Duration timeout) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", context.clientId());
        clientAuthentication(context, form);
        if (!context.scopes().isEmpty()) {
            form.put("scope", String.join(" ", context.scopes()));
        }
        CheckinHttpTransport.Response response = send(context, context.deviceEndpoint(), form, timeout);
        if (response.status() < 200 || response.status() >= 300) {
            throw new CheckinHttpTransport.Failure("PROVIDER_UNAVAILABLE");
        }
        JsonNode body = parse(response.body());
        String complete = optionalText(body, "verification_uri_complete", MAX_URI_CHARS);
        return new DeviceAuthorization(
                text(body, "device_code", MAX_CODE_CHARS),
                text(body, "user_code", MAX_USER_CODE_CHARS),
                uri(text(body, "verification_uri", MAX_URI_CHARS)),
                complete == null ? null : uri(complete),
                positive(body, "expires_in"),
                body.hasNonNull("interval")
                        ? bounded(body, "interval", MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)
                        : DEFAULT_INTERVAL_SECONDS);
    }

    @Override
    public PollOutcome poll(DeviceProviderContext context, String deviceCode, Duration timeout) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", DEVICE_GRANT);
        form.put("device_code", deviceCode);
        form.put("client_id", context.clientId());
        clientAuthentication(context, form);
        try {
            CheckinHttpTransport.Response response = send(context, context.tokenEndpoint(), form, timeout);
            int status = response.status();
            if (status >= 200 && status < 300) {
                JsonNode body = parse(response.body());
                ProviderGrant grant = new ProviderGrant(
                        text(body, "access_token", MAX_TOKEN_CHARS),
                        optionalText(body, "refresh_token", MAX_TOKEN_CHARS),
                        body.hasNonNull("expires_in") ? positive(body, "expires_in") : null);
                return new PollOutcome(PollStatus.GRANTED, grant, null, null);
            }
            JsonNode body = parse(response.body());
            String error = errorField(body);
            if (status == 400 && error != null) {
                switch (error) {
                    case "authorization_pending" -> {
                        return new PollOutcome(PollStatus.PENDING, null, null, null);
                    }
                    case "slow_down" -> {
                        Long interval = body.hasNonNull("interval")
                                ? bounded(body, "interval", MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)
                                : null;
                        return new PollOutcome(PollStatus.SLOW_DOWN, null, interval, null);
                    }
                    case "access_denied" -> {
                        return new PollOutcome(PollStatus.ACCESS_DENIED, null, null, "ACCESS_DENIED");
                    }
                    case "expired_token", "invalid_grant" -> {
                        return new PollOutcome(PollStatus.EXPIRED_TOKEN, null, null, "EXPIRED_TOKEN");
                    }
                    default -> {
                        return new PollOutcome(PollStatus.TRANSPORT_ERROR, null, null, "PROVIDER_ERROR");
                    }
                }
            }
            return new PollOutcome(PollStatus.TRANSPORT_ERROR, null, null, "HTTP_" + status);
        } catch (CheckinHttpTransport.Failure ex) {
            return new PollOutcome(PollStatus.TRANSPORT_ERROR, null, null, sanitize(ex.getMessage()));
        }
    }

    @Override
    public RefreshOutcome refresh(DeviceProviderContext context, String refreshToken, Duration timeout) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        form.put("client_id", context.clientId());
        clientAuthentication(context, form);
        try {
            CheckinHttpTransport.Response response = send(context, context.tokenEndpoint(), form, timeout);
            int status = response.status();
            if (status >= 200 && status < 300) {
                JsonNode body = parse(response.body());
                ProviderGrant grant = new ProviderGrant(
                        text(body, "access_token", MAX_TOKEN_CHARS),
                        optionalText(body, "refresh_token", MAX_TOKEN_CHARS),
                        body.hasNonNull("expires_in") ? positive(body, "expires_in") : null);
                return new RefreshOutcome(RefreshStatus.REFRESHED, grant, null);
            }
            String error = errorField(parse(response.body()));
            if (status == 400
                    && ("invalid_grant".equals(error)
                            || "unauthorized_client".equals(error)
                            || "invalid_client".equals(error))) {
                return new RefreshOutcome(RefreshStatus.AUTH_REQUIRED, null, "AUTH_REQUIRED");
            }
            return new RefreshOutcome(
                    RefreshStatus.TRANSPORT_ERROR,
                    null,
                    status == 400 && error != null ? "PROVIDER_ERROR" : "HTTP_" + status);
        } catch (CheckinHttpTransport.Failure ex) {
            return new RefreshOutcome(RefreshStatus.TRANSPORT_ERROR, null, sanitize(ex.getMessage()));
        }
    }

    /** The adapter declares client_secret_post whenever a client secret is configured (design 9.4). */
    private static void clientAuthentication(DeviceProviderContext context, Map<String, String> form) {
        if (context.clientSecret() != null && !context.clientSecret().isBlank()) {
            form.put("client_secret", context.clientSecret());
        }
    }

    private CheckinHttpTransport.Response send(
            DeviceProviderContext context, URI endpoint, Map<String, String> form, Duration timeout) {
        String origin = CheckinAuthPolicy.originOf(endpoint);
        return transport.send(
                Set.of(origin),
                endpoint,
                "POST",
                Map.of(
                        "Content-Type", "application/x-www-form-urlencoded; charset=UTF-8",
                        "Accept", "application/json"),
                form(form),
                new CheckinCookieJar(Set.of(origin), List.of()),
                Instant.now().plus(timeout),
                () -> {},
                true);
    }

    private static byte[] form(Map<String, String> form) {
        StringBuilder encoded = new StringBuilder();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (!encoded.isEmpty()) {
                encoded.append('&');
            }
            encoded.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return encoded.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static JsonNode parse(byte[] body) {
        if (body == null || body.length == 0) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            return JSON.createObjectNode();
        }
    }

    private static String text(JsonNode body, String field, int maxChars) {
        JsonNode node = body.path(field);
        if (!node.isString()) {
            throw new CheckinHttpTransport.Failure("PROVIDER_RESPONSE_INVALID");
        }
        String value = node.asString();
        if (value.isBlank() || value.length() > maxChars) {
            throw new CheckinHttpTransport.Failure("PROVIDER_RESPONSE_INVALID");
        }
        return value;
    }

    private static String optionalText(JsonNode body, String field, int maxChars) {
        if (!body.hasNonNull(field)) {
            return null;
        }
        return text(body, field, maxChars);
    }

    private static String errorField(JsonNode body) {
        JsonNode node = body.path("error");
        if (!node.isString()) {
            return null;
        }
        String value = node.asString();
        return value.isBlank() || value.length() > 64 ? null : value;
    }

    private static long positive(JsonNode body, String field) {
        JsonNode node = body.path(field);
        if (!node.isNumber() || node.asLong() < 1 || node.asLong() > MAX_EXPIRES_SECONDS) {
            throw new CheckinHttpTransport.Failure("PROVIDER_RESPONSE_INVALID");
        }
        return node.asLong();
    }

    private static long bounded(JsonNode body, String field, long min, long max) {
        JsonNode node = body.path(field);
        if (!node.isNumber() || node.asLong() < min || node.asLong() > max) {
            throw new CheckinHttpTransport.Failure("PROVIDER_RESPONSE_INVALID");
        }
        return node.asLong();
    }

    private static URI uri(String raw) {
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException ex) {
            throw new CheckinHttpTransport.Failure("PROVIDER_RESPONSE_INVALID");
        }
    }

    private static String sanitize(String code) {
        String value = code == null ? "" : code.toUpperCase(Locale.ROOT);
        return value.matches("[A-Z0-9_]{1,64}") ? value : "PROVIDER_UNAVAILABLE";
    }
}
