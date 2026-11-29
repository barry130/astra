package com.astral.checkin;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * Device Flow provider port (design 9.1 ProviderAdapter): owns provider endpoints, client authentication,
 * token polling, refresh and error normalization. Implementations must run every outbound call through
 * {@link CheckinHttpTransport} with an explicit deadline, must not persist anything themselves and must never
 * expose tokens in {@code toString()}, logs or exception messages.
 */
public interface CheckinDeviceProviderAdapter extends CheckinService.DeviceProviderCapability {

    /**
     * RFC 8628 3.1 device authorization request. Transport failures and non-2xx provider answers raise
     * {@link CheckinHttpTransport.Failure}; the caller records them as bounded failure codes.
     */
    DeviceAuthorization begin(DeviceProviderContext context, Duration timeout);

    /** RFC 8628 3.4/3.5 token poll. Provider answers, including RFC error codes, are normalized outcomes. */
    PollOutcome poll(DeviceProviderContext context, String deviceCode, Duration timeout);

    /** RFC 6749 6 refresh. Missing, revoked or unauthorized refresh tokens surface as AUTH_REQUIRED. */
    RefreshOutcome refresh(DeviceProviderContext context, String refreshToken, Duration timeout);

    /** Resolved provider configuration; the client secret is opened before the call and stays in memory only. */
    record DeviceProviderContext(
            String type,
            String clientId,
            String clientSecret,
            URI deviceEndpoint,
            URI tokenEndpoint,
            URI revokeEndpoint,
            List<String> scopes) {
        @Override
        public String toString() {
            return "DeviceProviderContext[type=" + type + ", clientId=" + clientId + ", redacted]";
        }
    }

    /** Provider-issued device grant presentation, bounded and validated by the adapter. */
    record DeviceAuthorization(
            String deviceCode,
            String userCode,
            URI verificationUri,
            URI verificationUriComplete,
            long expiresInSeconds,
            long intervalSeconds) {
        @Override
        public String toString() {
            return "DeviceAuthorization[userCode=" + userCode + ", verificationUri=" + verificationUri + ", redacted]";
        }
    }

    enum PollStatus {
        PENDING,
        SLOW_DOWN,
        GRANTED,
        ACCESS_DENIED,
        EXPIRED_TOKEN,
        TRANSPORT_ERROR
    }

    /**
     * Normalized poll result. {@code grant} is present only for GRANTED; {@code intervalSeconds} may carry a
     * provider-provided interval for SLOW_DOWN; {@code errorCode} explains provider or transport failures.
     */
    record PollOutcome(PollStatus status, ProviderGrant grant, Long intervalSeconds, String errorCode) {}

    /** Provider-issued tokens. The refresh token may be absent when the provider does not rotate it. */
    record ProviderGrant(String accessToken, String refreshToken, Long expiresInSeconds) {
        @Override
        public String toString() {
            return "ProviderGrant[redacted]";
        }
    }

    enum RefreshStatus {
        REFRESHED,
        AUTH_REQUIRED,
        TRANSPORT_ERROR
    }

    record RefreshOutcome(RefreshStatus status, ProviderGrant grant, String errorCode) {}
}
