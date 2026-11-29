package com.astral.checkin;

import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinService.CredentialVault;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.plugin.api.PluginRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Admin write paths for OAuth check-in providers: full-replacement create/update, an independent
 * client-secret clear, and the whitelist detail view consumed by the provider page and device-flow resolution.
 * The client secret is stored only through the credential vault and never leaves the write path.
 */
@Service
public class CheckinProviderService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern PROVIDER_CODE = Pattern.compile("[a-z0-9][a-z0-9_-]*");
    private static final int MAX_SCOPES = 16;
    private static final int MAX_SCOPE_CHARS = 256;
    private static final int MAX_SECRET_CHARS = 2048;
    private static final String SECRET_FIELD = "client_secret_cipher";

    private final PluginRegistry plugins;
    private final CheckinProviderMapper providers;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectProvider<CredentialVault> vaults;
    private final ObjectProvider<CheckinDeviceProviderAdapter> deviceAdapters;
    private final JobAuditEventMapper audits;

    CheckinProviderService(
            PluginRegistry plugins,
            CheckinProviderMapper providers,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            ObjectProvider<CredentialVault> vaults,
            ObjectProvider<CheckinDeviceProviderAdapter> deviceAdapters,
            JobAuditEventMapper audits) {
        this.plugins = plugins;
        this.providers = providers;
        this.jdbc = jdbc;
        this.tx = new JobTransactionTemplate(transactions);
        this.tx.setTimeout(5);
        this.vaults = vaults;
        this.deviceAdapters = deviceAdapters;
        this.audits = audits;
    }

    /**
     * Creates a provider; the enabled flag is honored only for a fully valid device-flow configuration,
     * so a created provider either stays disabled or is immediately resolvable.
     */
    public ProviderDetailView create(long actorId, CreateProvider input) {
        requireEnabled();
        positive(actorId);
        if (input == null) {
            throw new IllegalArgumentException("Missing provider configuration");
        }
        String providerCode = providerCode(input.providerCode());
        String name = text(input.name(), 128, "name");
        String adapterType = text(input.adapterType(), 64, "adapterType");
        requireRegisteredAdapter(adapterType);
        String issuer = optionalHttpsUri(input.issuer(), "issuer");
        String deviceEndpoint = httpsUri(input.deviceEndpoint(), "deviceEndpoint");
        String tokenEndpoint = httpsUri(input.tokenEndpoint(), "tokenEndpoint");
        String revokeEndpoint = optionalHttpsUri(input.revokeEndpoint(), "revokeEndpoint");
        String clientId = text(input.clientId(), 256, "clientId");
        boolean deviceFlow = requireDeviceFlow(input.deviceFlow());
        boolean enabled = Boolean.TRUE.equals(input.enabled());
        requireEnablement(enabled, deviceFlow);
        List<String> scopes = normalizeScopes(input.scopes());
        String secret = optionalSecret(input.clientSecret());
        return tx.execute(status -> {
            LocalDateTime now = dbNow();
            if (providerCodeTaken(providerCode)) {
                throw BusinessException.of("Provider code already exists");
            }
            CheckinProvider provider = new CheckinProvider();
            provider.setProviderCode(providerCode);
            provider.setName(name);
            provider.setAdapterType(adapterType);
            provider.setIssuer(issuer);
            provider.setDeviceEndpoint(deviceEndpoint);
            provider.setTokenEndpoint(tokenEndpoint);
            provider.setRevokeEndpoint(revokeEndpoint);
            provider.setClientId(clientId);
            provider.setScopesJson(scopesJson(scopes));
            provider.setCapabilitiesJson(capabilitiesJson(deviceFlow));
            provider.setEnabled(enabled);
            provider.initialize(now, actorId);
            try {
                requireInsert(providers.insert(provider), provider.getId());
            } catch (DuplicateKeyException ex) {
                throw BusinessException.of("Provider code already exists");
            }
            if (secret != null) {
                String cipher = sealSecret(provider.getId(), provider.getVersion(), secret);
                requireOne(jdbc.update(
                        "UPDATE checkin_provider SET client_secret_cipher = ? WHERE id = ?", cipher, provider.getId()));
                provider.setClientSecretCipher(cipher);
            }
            recordAudit(
                    actorId,
                    "PROVIDER",
                    provider.getId(),
                    "CREATE",
                    null,
                    provider.getVersion(),
                    null,
                    Map.of(
                            "fields",
                            List.of(
                                    "providerCode",
                                    "name",
                                    "adapterType",
                                    "issuer",
                                    "deviceEndpoint",
                                    "tokenEndpoint",
                                    "revokeEndpoint",
                                    "clientId",
                                    "scopes",
                                    "deviceFlow",
                                    "enabled",
                                    "clientSecret")));
            return detailView(provider);
        });
    }

    /** Full replacement of the provider configuration; a blank client secret keeps the stored one. */
    public ProviderDetailView update(long actorId, long providerId, UpdateProvider input) {
        requireEnabled();
        positive(actorId);
        positive(providerId);
        if (input == null || input.expectedVersion() == null || input.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        String name = text(input.name(), 128, "name");
        String adapterType = text(input.adapterType(), 64, "adapterType");
        requireRegisteredAdapter(adapterType);
        String issuer = optionalHttpsUri(input.issuer(), "issuer");
        String deviceEndpoint = httpsUri(input.deviceEndpoint(), "deviceEndpoint");
        String tokenEndpoint = httpsUri(input.tokenEndpoint(), "tokenEndpoint");
        String revokeEndpoint = optionalHttpsUri(input.revokeEndpoint(), "revokeEndpoint");
        String clientId = text(input.clientId(), 256, "clientId");
        boolean deviceFlow = requireDeviceFlow(input.deviceFlow());
        boolean enabled = Boolean.TRUE.equals(input.enabled());
        requireEnablement(enabled, deviceFlow);
        List<String> scopes = normalizeScopes(input.scopes());
        String secret = optionalSecret(input.clientSecret());
        return tx.execute(status -> {
            CheckinProvider current = requireRow(providers.selectById(providerId));
            requireVersion(current.getVersion(), input.expectedVersion());
            int newVersion = current.getVersion() + 1;
            String cipher = secret == null ? null : sealSecret(providerId, newVersion, secret);
            LocalDateTime now = dbNow();
            int rows;
            if (cipher != null) {
                rows = jdbc.update(
                        """
                        UPDATE checkin_provider SET name = ?, adapter_type = ?, issuer = ?, device_endpoint = ?,
                          token_endpoint = ?, revoke_endpoint = ?, client_id = ?, scopes_json = ?,
                          capabilities_json = ?, enabled = ?, client_secret_cipher = ?, version = version + 1,
                          update_by = ?, update_time = ? WHERE id = ? AND version = ?
                        """,
                        name,
                        adapterType,
                        issuer,
                        deviceEndpoint,
                        tokenEndpoint,
                        revokeEndpoint,
                        clientId,
                        scopesJson(scopes),
                        capabilitiesJson(deviceFlow),
                        enabled,
                        cipher,
                        actorId,
                        now,
                        providerId,
                        input.expectedVersion());
            } else {
                rows = jdbc.update(
                        """
                        UPDATE checkin_provider SET name = ?, adapter_type = ?, issuer = ?, device_endpoint = ?,
                          token_endpoint = ?, revoke_endpoint = ?, client_id = ?, scopes_json = ?,
                          capabilities_json = ?, enabled = ?, version = version + 1,
                          update_by = ?, update_time = ? WHERE id = ? AND version = ?
                        """,
                        name,
                        adapterType,
                        issuer,
                        deviceEndpoint,
                        tokenEndpoint,
                        revokeEndpoint,
                        clientId,
                        scopesJson(scopes),
                        capabilitiesJson(deviceFlow),
                        enabled,
                        actorId,
                        now,
                        providerId,
                        input.expectedVersion());
            }
            if (rows == 0) throw BusinessException.of("Check-in version conflict");
            requireOne(rows);
            recordAudit(
                    actorId,
                    "PROVIDER",
                    providerId,
                    "UPDATE",
                    input.expectedVersion(),
                    newVersion,
                    null,
                    Map.of(
                            "fields",
                            List.of(
                                    "name",
                                    "adapterType",
                                    "issuer",
                                    "deviceEndpoint",
                                    "tokenEndpoint",
                                    "revokeEndpoint",
                                    "clientId",
                                    "scopes",
                                    "deviceFlow",
                                    "enabled",
                                    "clientSecret")));
            current.setName(name);
            current.setAdapterType(adapterType);
            current.setIssuer(issuer);
            current.setDeviceEndpoint(deviceEndpoint);
            current.setTokenEndpoint(tokenEndpoint);
            current.setRevokeEndpoint(revokeEndpoint);
            current.setClientId(clientId);
            current.setScopesJson(scopesJson(scopes));
            current.setCapabilitiesJson(capabilitiesJson(deviceFlow));
            current.setEnabled(enabled);
            if (cipher != null) {
                current.setClientSecretCipher(cipher);
            }
            current.setVersion(newVersion);
            current.setUpdateBy(actorId);
            current.setUpdateTime(now);
            return detailView(current);
        });
    }

    /** Independent clear of the stored client secret; the rest of the configuration is untouched. */
    public ProviderDetailView clearClientSecret(long actorId, long providerId, Integer expectedVersion) {
        requireEnabled();
        positive(actorId);
        positive(providerId);
        if (expectedVersion == null || expectedVersion < 1) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        return tx.execute(status -> {
            CheckinProvider current = requireRow(providers.selectById(providerId));
            requireVersion(current.getVersion(), expectedVersion);
            LocalDateTime now = dbNow();
            int rows = jdbc.update("""
                    UPDATE checkin_provider SET client_secret_cipher = NULL, version = version + 1,
                      update_by = ?, update_time = ? WHERE id = ? AND version = ?
                    """, actorId, now, providerId, expectedVersion);
            if (rows == 0) throw BusinessException.of("Check-in version conflict");
            requireOne(rows);
            int newVersion = current.getVersion() + 1;
            recordAudit(
                    actorId,
                    "PROVIDER",
                    providerId,
                    "CLEAR_SECRET",
                    expectedVersion,
                    newVersion,
                    null,
                    Map.of("fields", List.of("clientSecret")));
            current.setClientSecretCipher(null);
            current.setVersion(newVersion);
            current.setUpdateBy(actorId);
            current.setUpdateTime(now);
            return detailView(current);
        });
    }

    /** Whitelist read of one provider; never exposes the stored cipher or the raw JSON columns. */
    public ProviderDetailView detail(long providerId) {
        requireEnabled();
        return detailView(requireRow(providers.selectById(positive(providerId))));
    }

    static ProviderDetailView detailView(CheckinProvider row) {
        return new ProviderDetailView(
                id(row.getId()),
                row.getProviderCode(),
                row.getName(),
                row.getAdapterType(),
                row.getIssuer(),
                row.getDeviceEndpoint(),
                row.getTokenEndpoint(),
                row.getRevokeEndpoint(),
                row.getClientId(),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getClientSecretCipher() != null
                        && !row.getClientSecretCipher().isBlank(),
                parseScopes(row.getScopesJson()),
                parseDeviceFlow(row.getCapabilitiesJson()),
                row.getVersion());
    }

    private static String providerCode(String raw) {
        String value = text(raw, 64, "providerCode");
        if (!PROVIDER_CODE.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid providerCode");
        }
        return value;
    }

    private static List<String> normalizeScopes(List<String> scopes) {
        if (scopes == null) {
            return List.of();
        }
        if (scopes.size() > MAX_SCOPES) {
            throw new IllegalArgumentException("Invalid scopes size");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String scope : scopes) {
            String trimmed = scope == null ? null : scope.trim();
            if (trimmed == null
                    || trimmed.isEmpty()
                    || trimmed.length() > MAX_SCOPE_CHARS
                    || trimmed.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Invalid scope");
            }
            normalized.add(trimmed);
        }
        return List.copyOf(normalized);
    }

    private static String scopesJson(List<String> scopes) {
        ArrayNode array = JSON.createArrayNode();
        scopes.forEach(array::add);
        return array.toString();
    }

    private static String capabilitiesJson(boolean deviceFlow) {
        ObjectNode capabilities = JSON.createObjectNode();
        capabilities.put("deviceFlow", deviceFlow);
        return capabilities.toString();
    }

    private static List<String> parseScopes(String json) {
        try {
            JsonNode node = JSON.readTree(json);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> scopes = new ArrayList<>();
            for (JsonNode value : node) {
                if (value.isString() && !value.asString().isBlank()) {
                    scopes.add(value.asString());
                }
            }
            return List.copyOf(scopes);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private static boolean parseDeviceFlow(String json) {
        try {
            return JSON.readTree(json).path("deviceFlow").asBoolean(false);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static boolean requireDeviceFlow(Boolean deviceFlow) {
        if (deviceFlow == null) {
            throw new IllegalArgumentException("Invalid deviceFlow");
        }
        return deviceFlow;
    }

    private static void requireEnablement(boolean enabled, boolean deviceFlow) {
        if (enabled && !deviceFlow) {
            throw new IllegalArgumentException("Providers cannot be enabled without device flow");
        }
    }

    private static String optionalSecret(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MAX_SECRET_CHARS || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid clientSecret");
        }
        return trimmed;
    }

    private String sealSecret(long providerId, long secretRevision, String plaintext) {
        CredentialVault vault = vaults.getIfAvailable();
        if (vault == null) {
            throw BusinessException.of("Credential vault unavailable");
        }
        try {
            String cipher = vault.seal(CheckinPlugin.ID, providerId, SECRET_FIELD, secretRevision, plaintext);
            if (cipher == null || cipher.isBlank() || cipher.equals(plaintext)) {
                throw BusinessException.of("Credential vault unavailable");
            }
            return cipher;
        } catch (BusinessException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw BusinessException.of("Credential vault unavailable");
        }
    }

    private void requireRegisteredAdapter(String adapterType) {
        long matches = deviceAdapters
                .orderedStream()
                .filter(adapter -> adapter != null && Objects.equals(adapterType, adapter.type()))
                .limit(2)
                .count();
        if (matches != 1) {
            throw new IllegalArgumentException("Unknown adapterType");
        }
    }

    private boolean providerCodeTaken(String providerCode) {
        return jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_provider WHERE provider_code = ?", Integer.class, providerCode)
                > 0;
    }

    private void recordAudit(
            long actorId,
            String targetType,
            long targetId,
            String action,
            Integer oldVersion,
            Integer newVersion,
            String requestId,
            Map<String, Object> changes) {
        JobAuditEvent audit = new JobAuditEvent();
        audit.setEventId(UUID.randomUUID().toString());
        audit.setActorType("ADMIN");
        audit.setActorId(Long.toString(actorId));
        audit.setNamespace(CheckinPlugin.ID);
        audit.setTargetType(targetType);
        audit.setTargetRef(Long.toString(targetId));
        audit.setAction(action);
        audit.setOldVersion(oldVersion == null ? null : oldVersion.longValue());
        audit.setNewVersion(newVersion == null ? null : newVersion.longValue());
        audit.setRequestId(requestId);
        audit.setChangeSummaryJson(JSON.writeValueAsString(changes));
        audit.setVersion(1);
        audit.setCreateBy(actorId);
        audit.setUpdateBy(actorId);
        requireInsert(audits.insert(audit), audit.getId());
    }

    private LocalDateTime dbNow() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private void requireEnabled() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            throw BusinessException.of("Check-in plugin unavailable");
        }
    }

    private static void requireVersion(Integer current, Integer expected) {
        if (current == null || !current.equals(expected)) {
            throw BusinessException.of("Check-in version conflict");
        }
    }

    private static <T> T requireRow(T row) {
        if (row == null) {
            throw BusinessException.of("Check-in record not found");
        }
        return row;
    }

    private static void requireInsert(int rows, Long id) {
        requireOne(rows);
        if (id == null || id <= 0) {
            throw new IllegalStateException("Check-in sequence ID was not filled");
        }
    }

    private static void requireOne(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("Unexpected check-in row count");
        }
    }

    private static long positive(long id) {
        if (id <= 0) {
            throw new IllegalArgumentException("ID must be positive");
        }
        return id;
    }

    private static String text(String value, int limit, String field) {
        if (value == null
                || value.isBlank()
                || value.length() > limit
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    private static String httpsUri(String raw, String field) {
        String value = text(raw, 1024, field);
        try {
            return CheckinAuthPolicy.httpsUri(value).toASCIIString();
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static String optionalHttpsUri(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return httpsUri(raw, field);
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    /** Creation payload; the provider code is immutable afterwards. */
    public record CreateProvider(
            String providerCode,
            String name,
            String adapterType,
            String issuer,
            String deviceEndpoint,
            String tokenEndpoint,
            String revokeEndpoint,
            String clientId,
            String clientSecret,
            List<String> scopes,
            Boolean deviceFlow,
            Boolean enabled) {}

    /** Full-replacement payload; a blank client secret keeps the stored secret. */
    public record UpdateProvider(
            String name,
            String adapterType,
            String issuer,
            String deviceEndpoint,
            String tokenEndpoint,
            String revokeEndpoint,
            String clientId,
            String clientSecret,
            List<String> scopes,
            Boolean deviceFlow,
            Boolean enabled,
            Integer expectedVersion) {}

    /** Payload of the independent client-secret clear. */
    public record ClearProviderSecret(Integer expectedVersion) {}

    /** Whitelist projection; no cipher, no raw JSON columns. */
    public record ProviderDetailView(
            String id,
            String providerCode,
            String name,
            String adapterType,
            String issuer,
            String deviceEndpoint,
            String tokenEndpoint,
            String revokeEndpoint,
            String clientId,
            boolean enabled,
            boolean hasClientSecret,
            List<String> scopes,
            boolean deviceFlow,
            int version) {}
}
