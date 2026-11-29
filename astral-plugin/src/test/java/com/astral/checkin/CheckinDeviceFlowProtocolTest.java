package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Protocol fixture for the RFC 8628 device-flow adapter. Every normalized outcome, the wire form, the
 * bounded parsing and the token redaction are driven through a fake transport connector. No network, no Spring.
 */
class CheckinDeviceFlowProtocolTest {

    private static final URI DEVICE_ENDPOINT = URI.create("https://provider.example.com/oauth/device/code");
    private static final URI TOKEN_ENDPOINT = URI.create("https://provider.example.com/oauth/token");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final RecordingConnector connector = new RecordingConnector();
    private CheckinHttpTransport transport;

    @AfterEach
    void closeTransport() throws Exception {
        if (transport != null) {
            transport.close();
            transport = null;
        }
    }

    private CheckinRfc8628Adapter adapter() {
        transport = new CheckinHttpTransport(connector);
        return new CheckinRfc8628Adapter(transport);
    }

    private static CheckinDeviceProviderAdapter.DeviceProviderContext context(String secret, List<String> scopes) {
        return new CheckinDeviceProviderAdapter.DeviceProviderContext(
                "RFC8628", "client-1", secret, DEVICE_ENDPOINT, TOKEN_ENDPOINT, null, scopes);
    }

    @Test
    void beginParsesProviderResponseAndWireForm() {
        connector.enqueue(json(
                200,
                "{\"device_code\":\"DEV123\",\"user_code\":\"ABCD-EFGH\","
                        + "\"verification_uri\":\"https://provider.example.com/activate\","
                        + "\"verification_uri_complete\":\"https://provider.example.com/activate?user_code=ABCD-EFGH\","
                        + "\"expires_in\":600,\"interval\":7}"));
        CheckinDeviceProviderAdapter.DeviceAuthorization authorization =
                adapter().begin(context("secret", List.of("read:checkin", "offline_access")), TIMEOUT);
        assertEquals("DEV123", authorization.deviceCode());
        assertEquals("ABCD-EFGH", authorization.userCode());
        assertEquals(URI.create("https://provider.example.com/activate"), authorization.verificationUri());
        assertEquals(
                URI.create("https://provider.example.com/activate?user_code=ABCD-EFGH"),
                authorization.verificationUriComplete());
        assertEquals(600, authorization.expiresInSeconds());
        assertEquals(7, authorization.intervalSeconds());
        assertEquals("POST", connector.method);
        assertEquals(DEVICE_ENDPOINT, connector.uri);
        assertTrue(connector.bodyText().contains("client_id=client-1"));
        assertTrue(connector.bodyText().contains("client_secret=secret"));
        assertTrue(connector.bodyText().contains("scope=read%3Acheckin+offline_access"));
    }

    @Test
    void beginDefaultsIntervalAndOmitsAbsentFields() {
        connector.enqueue(json(
                200,
                "{\"device_code\":\"DEV123\",\"user_code\":\"U\","
                        + "\"verification_uri\":\"https://provider.example.com/activate\",\"expires_in\":300}"));
        CheckinDeviceProviderAdapter.DeviceAuthorization authorization =
                adapter().begin(context(null, List.of()), TIMEOUT);
        assertEquals(5, authorization.intervalSeconds());
        assertNull(authorization.verificationUriComplete());
        assertFalse(connector.bodyText().contains("scope="));
        assertFalse(connector.bodyText().contains("client_secret="));
    }

    @Test
    void beginRejectsMissingOrBlankFields() {
        connector.enqueue(
                json(
                        200,
                        "{\"device_code\":\"DEV123\",\"verification_uri\":\"https://provider.example.com/a\",\"expires_in\":1}"));
        CheckinHttpTransport.Failure missing = assertThrows(
                CheckinHttpTransport.Failure.class, () -> adapter().begin(context(null, List.of()), TIMEOUT));
        assertEquals("PROVIDER_RESPONSE_INVALID", missing.getMessage());

        connector.enqueue(json(
                200,
                "{\"device_code\":\"\",\"user_code\":\"U\","
                        + "\"verification_uri\":\"https://provider.example.com/activate\",\"expires_in\":1}"));
        CheckinHttpTransport.Failure blank = assertThrows(
                CheckinHttpTransport.Failure.class, () -> adapter().begin(context(null, List.of()), TIMEOUT));
        assertEquals("PROVIDER_RESPONSE_INVALID", blank.getMessage());
    }

    @Test
    void beginRejectsUnboundedValues() {
        String wideUserCode = "U".repeat(300);
        connector.enqueue(json(
                200,
                "{\"device_code\":\"DEV123\",\"user_code\":\"" + wideUserCode + "\","
                        + "\"verification_uri\":\"https://provider.example.com/activate\",\"expires_in\":1}"));
        CheckinHttpTransport.Failure oversized = assertThrows(
                CheckinHttpTransport.Failure.class, () -> adapter().begin(context(null, List.of()), TIMEOUT));
        assertEquals("PROVIDER_RESPONSE_INVALID", oversized.getMessage());

        connector.enqueue(json(
                200,
                "{\"device_code\":\"DEV123\",\"user_code\":\"U\","
                        + "\"verification_uri\":\"https://provider.example.com/activate\",\"expires_in\":1,"
                        + "\"interval\":9999}"));
        CheckinHttpTransport.Failure interval = assertThrows(
                CheckinHttpTransport.Failure.class, () -> adapter().begin(context(null, List.of()), TIMEOUT));
        assertEquals("PROVIDER_RESPONSE_INVALID", interval.getMessage());
    }

    @Test
    void beginRejectsNon2xxProviderAnswer() {
        connector.enqueue(json(400, "{\"error\":\"invalid_client\"}"));
        CheckinHttpTransport.Failure failure = assertThrows(
                CheckinHttpTransport.Failure.class, () -> adapter().begin(context(null, List.of()), TIMEOUT));
        assertEquals("PROVIDER_UNAVAILABLE", failure.getMessage());
    }

    @Test
    void pollGrantsRotatedTokens() {
        connector.enqueue(
                json(
                        200,
                        "{\"access_token\":\"access-token-value-1\",\"refresh_token\":\"refresh-token-value-1\",\"expires_in\":3600}"));
        CheckinDeviceProviderAdapter.PollOutcome outcome =
                adapter().poll(context("secret", List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.GRANTED, outcome.status());
        assertEquals("access-token-value-1", outcome.grant().accessToken());
        assertEquals("refresh-token-value-1", outcome.grant().refreshToken());
        assertEquals(3600, outcome.grant().expiresInSeconds());
        assertNull(outcome.errorCode());
        assertTrue(connector.bodyText().contains("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code"));
        assertTrue(connector.bodyText().contains("device_code=DEV123"));
    }

    @Test
    void pollGrantWithoutRefreshTokenOrExpiry() {
        connector.enqueue(json(200, "{\"access_token\":\"access-token-value-1\"}"));
        CheckinDeviceProviderAdapter.PollOutcome outcome = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.GRANTED, outcome.status());
        assertNull(outcome.grant().refreshToken());
        assertNull(outcome.grant().expiresInSeconds());
    }

    @Test
    void pollNormalizesPendingAndSlowDown() {
        connector.enqueue(json(400, "{\"error\":\"authorization_pending\"}"));
        assertEquals(
                CheckinDeviceProviderAdapter.PollStatus.PENDING,
                adapter().poll(context(null, List.of()), "DEV123", TIMEOUT).status());

        connector.enqueue(json(400, "{\"error\":\"slow_down\",\"interval\":9}"));
        CheckinDeviceProviderAdapter.PollOutcome slowDown = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.SLOW_DOWN, slowDown.status());
        assertEquals(9, slowDown.intervalSeconds());
    }

    @Test
    void pollNormalizesDeniedExpiredAndInvalidGrant() {
        connector.enqueue(json(400, "{\"error\":\"access_denied\"}"));
        CheckinDeviceProviderAdapter.PollOutcome denied = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.ACCESS_DENIED, denied.status());

        connector.enqueue(json(400, "{\"error\":\"expired_token\"}"));
        CheckinDeviceProviderAdapter.PollOutcome expired = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.EXPIRED_TOKEN, expired.status());

        connector.enqueue(json(400, "{\"error\":\"invalid_grant\"}"));
        CheckinDeviceProviderAdapter.PollOutcome invalid = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.EXPIRED_TOKEN, invalid.status());
    }

    @Test
    void pollMapsUnknownProviderErrorToTransportOutcome() {
        connector.enqueue(json(400, "{\"error\":\"temporarily_unavailable\"}"));
        CheckinDeviceProviderAdapter.PollOutcome outcome = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.TRANSPORT_ERROR, outcome.status());
        assertEquals("PROVIDER_ERROR", outcome.errorCode());
    }

    @Test
    void pollMapsHttpAndNetworkFailuresToBoundedCodes() {
        connector.enqueue(json(503, "{}"));
        assertEquals(
                "HTTP_503",
                adapter().poll(context(null, List.of()), "DEV123", TIMEOUT).errorCode());

        connector.enqueueFailure(new IOException("connection reset"));
        CheckinDeviceProviderAdapter.PollOutcome network = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.TRANSPORT_ERROR, network.status());
        assertEquals("NETWORK_ERROR", network.errorCode());
    }

    @Test
    void pollFailsClosedOnMalformedGrantedBody() {
        connector.enqueue(json(200, "not-json"));
        CheckinDeviceProviderAdapter.PollOutcome outcome = adapter().poll(context(null, List.of()), "DEV123", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.PollStatus.TRANSPORT_ERROR, outcome.status());
        assertEquals("PROVIDER_RESPONSE_INVALID", outcome.errorCode());
    }

    @Test
    void refreshRotatesTokens() {
        connector.enqueue(json(200, "{\"access_token\":\"access-token-value-2\",\"expires_in\":7200}"));
        CheckinDeviceProviderAdapter.RefreshOutcome outcome =
                adapter().refresh(context("secret", List.of()), "refresh-token-value-1", TIMEOUT);
        assertEquals(CheckinDeviceProviderAdapter.RefreshStatus.REFRESHED, outcome.status());
        assertEquals("access-token-value-2", outcome.grant().accessToken());
        assertNull(outcome.grant().refreshToken());
        assertTrue(connector.bodyText().contains("grant_type=refresh_token"));
        assertTrue(connector.bodyText().contains("refresh_token=refresh-token-value-1"));
    }

    @Test
    void refreshNormalizesAuthRequired() {
        for (String error : List.of("invalid_grant", "unauthorized_client", "invalid_client")) {
            connector.enqueue(json(400, "{\"error\":\"" + error + "\"}"));
            CheckinDeviceProviderAdapter.RefreshOutcome outcome =
                    adapter().refresh(context(null, List.of()), "refresh-token-value-1", TIMEOUT);
            assertEquals(CheckinDeviceProviderAdapter.RefreshStatus.AUTH_REQUIRED, outcome.status());
            assertEquals("AUTH_REQUIRED", outcome.errorCode());
        }
    }

    @Test
    void refreshMapsProviderAndHttpFailures() {
        connector.enqueue(json(400, "{\"error\":\"unsupported_grant_type\"}"));
        assertEquals(
                "PROVIDER_ERROR",
                adapter().refresh(context(null, List.of()), "r", TIMEOUT).errorCode());

        connector.enqueue(json(500, "{}"));
        assertEquals(
                "HTTP_500",
                adapter().refresh(context(null, List.of()), "r", TIMEOUT).errorCode());

        connector.enqueueFailure(new IOException("timeout"));
        assertEquals(
                CheckinDeviceProviderAdapter.RefreshStatus.TRANSPORT_ERROR,
                adapter().refresh(context(null, List.of()), "r", TIMEOUT).status());
    }

    @Test
    void recordsNeverLeakSecretsThroughToString() {
        CheckinDeviceProviderAdapter.DeviceProviderContext context = context("client-secret-value", List.of());
        CheckinDeviceProviderAdapter.DeviceAuthorization authorization =
                new CheckinDeviceProviderAdapter.DeviceAuthorization(
                        "device-code-value", "USER1", URI.create("https://provider.example.com/activate"), null, 60, 5);
        CheckinDeviceProviderAdapter.ProviderGrant grant =
                new CheckinDeviceProviderAdapter.ProviderGrant("access-token-value-1", "refresh-token-value-1", 60L);
        assertFalse(context.toString().contains("client-secret-value"));
        assertFalse(authorization.toString().contains("device-code-value"));
        assertFalse(grant.toString().contains("access-token-value-1"));
        assertFalse(grant.toString().contains("refresh-token-value-1"));
    }

    private static CheckinHttpTransport.Response json(int status, String body) {
        return new CheckinHttpTransport.Response(
                status, Map.of("Content-Type", List.of("application/json")), body.getBytes(StandardCharsets.UTF_8));
    }

    private static final class RecordingConnector implements CheckinHttpTransport.Connector {
        private final Queue<CheckinHttpTransport.Response> responses = new ArrayDeque<>();
        private final Queue<IOException> failures = new ArrayDeque<>();
        private URI uri;
        private String method;
        private byte[] body;

        void enqueue(CheckinHttpTransport.Response response) {
            responses.add(response);
        }

        void enqueueFailure(IOException failure) {
            failures.add(failure);
        }

        String bodyText() {
            return new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8);
        }

        @Override
        public CheckinHttpTransport.Response exchange(
                URI uri, String method, Map<String, String> headers, byte[] body, Instant deadline, Runnable beforeSend)
                throws IOException, InterruptedException {
            this.uri = uri;
            this.method = method;
            this.body = body;
            if (!failures.isEmpty()) {
                throw failures.remove();
            }
            return responses.remove();
        }
    }
}
