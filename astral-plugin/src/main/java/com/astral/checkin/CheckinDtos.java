package com.astral.checkin;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

/** Public service contracts. IDs and credential counters crossing the JSON boundary are decimal strings. */
public final class CheckinDtos {

    private CheckinDtos() {}

    public enum SiteTemplate {
        LOGIN_REWARD,
        RELOGIN_REWARD,
        BUTTON_REWARD
    }

    public enum ExecutorType {
        HTTP,
        BROWSER
    }

    public enum SameSite {
        STRICT,
        LAX,
        NONE
    }

    public record CreateSite(
            String siteCode,
            String name,
            String baseUrl,
            List<String> allowedOrigins,
            SiteTemplate templateType,
            ExecutorType executorType,
            String businessTimezone,
            String dayResetAt) {}

    public record UpdateSite(
            String name,
            String baseUrl,
            List<String> allowedOrigins,
            SiteTemplate templateType,
            ExecutorType executorType,
            String businessTimezone,
            String dayResetAt,
            Integer expectedVersion) {}

    public record PatchSite(Integer expectedVersion, Boolean enabled) {}

    public record ArchiveSite(Integer expectedVersion, String reason) {}

    public record SaveWorkflow(
            Integer expectedSiteVersion, ExecutorType executorType, tools.jackson.databind.JsonNode content) {}

    public record ExpectedSiteVersion(Integer expectedSiteVersion) {}

    public record WorkflowFieldError(String path, String code) {}

    public record WorkflowValidation(boolean valid, List<WorkflowFieldError> errors) {}

    public record SiteView(
            String id,
            String siteCode,
            String name,
            String baseUrl,
            List<String> allowedOrigins,
            String templateType,
            String executorType,
            String businessTimezone,
            String dayResetAt,
            String publishedWorkflowId,
            boolean defaultUseProxyPool,
            String defaultProxyGroupId,
            boolean enabled,
            int version) {}

    public record AccountView(
            String id,
            String siteId,
            String label,
            String expectedSubject,
            String jobDefinitionId,
            String authType,
            String providerId,
            String siteAdapterType,
            boolean useProxyPool,
            String proxyGroupId,
            boolean enabled,
            int version,
            String credentialVersion,
            String sessionHealth,
            boolean hasCookie,
            boolean hasAccessToken,
            boolean hasRefreshToken,
            OffsetDateTime lastVerifiedAt) {}

    public record CreateAccount(
            String siteId,
            String label,
            String expectedSubject,
            String authType,
            String providerId,
            String siteAdapterType,
            Boolean useProxyPool,
            String proxyGroupId,
            String userAgent,
            Boolean enabled,
            Integer expectedSiteVersion) {}

    public record UpdateAccount(
            String label,
            String expectedSubject,
            String authType,
            String providerId,
            String siteAdapterType,
            Boolean useProxyPool,
            String proxyGroupId,
            String userAgent,
            Boolean enabled,
            Integer expectedVersion) {}

    public record PatchAccount(Integer expectedVersion, Boolean enabled, Boolean useProxyPool, String proxyGroupId) {}

    public record ArchiveAccount(Integer expectedVersion, String reason) {}

    public record ProviderView(
            String id,
            String providerCode,
            String name,
            String adapterType,
            boolean enabled,
            boolean hasClientSecret,
            int version) {}

    /** Short-lived verification presentation will use a separate authorized endpoint. */
    public record AuthAttemptView(
            String id, String accountId, String kind, String state, OffsetDateTime expiresAt, String failureCode) {}

    public enum DeviceFlowAvailability {
        NOT_CONFIGURED,
        DISABLED,
        MISSING_PROVIDER_CAPABILITY,
        MISSING_TARGET_BRIDGE,
        ROUTING_UNAVAILABLE,
        TRANSPORT_UNAVAILABLE,
        AVAILABLE
    }

    public record DeviceFlowAdmission(DeviceFlowAvailability availability) {}

    public record CookieImport(
            String targetOrigin,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String header,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            List<CookieEntry> cookies,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            tools.jackson.databind.JsonNode browserStorage) {
        public CookieImport(String targetOrigin, String header, List<CookieEntry> cookies) {
            this(targetOrigin, header, cookies, null);
        }

        @Override
        public String toString() {
            return "CookieImport[redacted]";
        }
    }

    public record CookieEntry(
            String name,

            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String value,

            String domain,
            String path,
            Boolean hostOnly,
            Boolean secure,
            Boolean httpOnly,
            SameSite sameSite,
            Instant expiresAt) {
        @Override
        public String toString() {
            return "CookieEntry[redacted]";
        }
    }
}
