package com.astral.checkin.browser;

import com.astral.job.api.JobContext;
import com.astral.job.api.security.JobCredentialVault;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.SameSiteAttribute;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Decrypts only at the execution boundary; response records never expose browser session material. */
@Component
public final class CheckinBrowserCredentials {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;
    private final JobCredentialVault vault;
    private final CheckinBrowserSessionCandidate.CandidateMapper candidates;

    public CheckinBrowserCredentials(
            JdbcTemplate jdbc, JobCredentialVault vault, CheckinBrowserSessionCandidate.CandidateMapper candidates) {
        this.jdbc = jdbc;
        this.vault = vault;
        this.candidates = candidates;
    }

    public static final class Session {
        public final long accountId;
        public final long credentialVersion;
        public final long authGeneration;
        public final long sessionGeneration;
        public final Long proxyGroupId;
        public final String origin;
        public final String userAgent;
        public final List<Cookie> cookies;
        public final JsonNode storage;
        public final Map<String, String> secrets;

        private Session(
                long accountId,
                long version,
                long generation,
                long sessionGeneration,
                Long group,
                String origin,
                String agent,
                List<Cookie> cookies,
                JsonNode storage,
                Map<String, String> secrets) {
            this.accountId = accountId;
            this.credentialVersion = version;
            this.authGeneration = generation;
            this.sessionGeneration = sessionGeneration;
            this.proxyGroupId = group;
            this.origin = origin;
            this.userAgent = agent;
            this.cookies = List.copyOf(cookies);
            this.storage = storage.deepCopy();
            this.secrets = Map.copyOf(secrets);
        }

        @Override
        public String toString() {
            return "BrowserSession[redacted]";
        }
    }

    public Session load(JobContext context, Set<String> origins) {
        long id = Long.parseLong(context.snapshot().get("accountId").toString());
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT cookie_jar_cipher,browser_storage_cipher,extra_secrets_cipher,credential_version,auth_generation,session_generation,user_agent,use_proxy_pool,proxy_group_id,expected_subject,auth_type,archived_at FROM checkin_account WHERE id=?",
                id);
        if (row.get("archived_at") != null
                || !"COOKIE_IMPORT".equals(row.get("auth_type"))
                || row.get("cookie_jar_cipher") == null
                || !context.snapshot().get("expectedSubject").equals(row.get("expected_subject")))
            throw new IllegalStateException("BROWSER_CREDENTIALS_UNAVAILABLE");
        long version = ((Number) row.get("credential_version")).longValue();
        long generation = ((Number) row.get("auth_generation")).longValue();
        if (!context.reconciliation()
                && (!Long.toString(version).equals(context.snapshot().get("credentialVersion"))
                        || !Long.toString(generation).equals(context.snapshot().get("authGeneration"))))
            throw new IllegalStateException("BROWSER_CREDENTIALS_CHANGED");
        String cookieJson = vault.open(
                "checkin", id, "cookie_jar_cipher", row.get("cookie_jar_cipher").toString());
        JsonNode jar = JSON.readTree(cookieJson);
        String origin =
                CheckinBrowserGateway.origin(URI.create(jar.path("origin").asString()));
        if (!origins.contains(origin)) throw new IllegalArgumentException("BROWSER_COOKIE_ORIGIN_DENIED");
        List<Cookie> cookies = cookies(jar.path("cookies"), origin, origins);
        JsonNode storage = row.get("browser_storage_cipher") == null
                ? JSON.createObjectNode().putArray("origins")
                : JSON.readTree(vault.open(
                        "checkin",
                        id,
                        "browser_storage_cipher",
                        row.get("browser_storage_cipher").toString()));
        if (storage.isArray()) storage = JSON.createObjectNode().set("origins", storage);
        validateStorage(storage, origins);
        Long group = Boolean.TRUE.equals(row.get("use_proxy_pool"))
                ? ((Number) row.get("proxy_group_id")).longValue()
                : null;
        Map<String, String> secrets = new java.util.LinkedHashMap<>();
        if (row.get("extra_secrets_cipher") != null) {
            JsonNode extra = JSON.readTree(vault.open(
                    "checkin",
                    id,
                    "extra_secrets_cipher",
                    row.get("extra_secrets_cipher").toString()));
            if (!extra.isObject() || extra.size() > 100) throw new IllegalArgumentException("BROWSER_SECRET_LIMIT");
            for (Map.Entry<String, JsonNode> entry : extra.properties()) {
                if (!entry.getKey().matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")
                        || !entry.getValue().isString()
                        || entry.getValue().asString().length() > 4096)
                    throw new IllegalArgumentException("BROWSER_SECRET_INVALID");
                secrets.put(entry.getKey(), entry.getValue().asString());
            }
        }
        return new Session(
                id,
                version,
                generation,
                ((Number) row.get("session_generation")).longValue(),
                group,
                origin,
                (String) row.get("user_agent"),
                cookies,
                storage,
                secrets);
    }

    public void fence(Session session) {
        Integer current = jdbc.queryForObject(
                "SELECT COUNT(*) FROM checkin_account WHERE id=? AND credential_version=? AND auth_generation=? AND archived_at IS NULL AND auth_type='COOKIE_IMPORT'",
                Integer.class,
                session.accountId,
                session.credentialVersion,
                session.authGeneration);
        if (current == null || current != 1) throw new IllegalStateException("BROWSER_CREDENTIALS_REVOKED");
    }

    /** Browser-returned cookies and storage may replace only the exact source credential version. */
    public void stage(JobContext context, Session source, String stateJson, Set<String> origins) {
        JsonNode state = JSON.readTree(stateJson);
        validateStorage(state, origins);
        List<Map<String, Object>> jar = new ArrayList<>();
        for (JsonNode cookie : state.path("cookies")) {
            String domain = cookie.path("domain").asString();
            boolean hostOnly = !domain.startsWith(".");
            String bare = hostOnly ? domain : domain.substring(1);
            boolean allowed = origins.stream()
                    .map(URI::create)
                    .anyMatch(uri -> uri.getHost().equalsIgnoreCase(bare)
                            || !hostOnly
                                    && uri.getHost()
                                            .toLowerCase(java.util.Locale.ROOT)
                                            .endsWith("." + bare.toLowerCase(java.util.Locale.ROOT)));
            if (!allowed) throw new IllegalArgumentException("BROWSER_COOKIE_DOMAIN_DENIED");
            Map<String, Object> saved = new java.util.LinkedHashMap<>();
            saved.put("name", cookie.path("name").asString());
            saved.put("value", cookie.path("value").asString());
            saved.put("domain", bare);
            saved.put("path", cookie.path("path").asString());
            saved.put("hostOnly", hostOnly);
            saved.put("secure", cookie.path("secure").asBoolean());
            saved.put("httpOnly", cookie.path("httpOnly").asBoolean());
            if (cookie.path("sameSite").isString())
                saved.put("sameSite", cookie.path("sameSite").asString().toUpperCase(java.util.Locale.ROOT));
            if (cookie.path("expires").asDouble(-1) > 0)
                saved.put(
                        "expiresAt",
                        Instant.ofEpochSecond((long) cookie.path("expires").asDouble())
                                .toString());
            jar.add(saved);
        }
        JsonNode stored = JSON.createObjectNode().set("origins", state.path("origins"));
        String cookieCipher = vault.seal(
                "checkin",
                source.accountId,
                candidateField(context, source.authGeneration, source.credentialVersion, "c"),
                source.credentialVersion,
                JSON.writeValueAsString(Map.of("origin", source.origin, "cookies", jar)));
        String storageCipher = vault.seal(
                "checkin",
                source.accountId,
                candidateField(context, source.authGeneration, source.credentialVersion, "s"),
                source.credentialVersion,
                stored.toString());
        context.checkActive();
        CheckinBrowserSessionCandidate row = new CheckinBrowserSessionCandidate();
        row.setAccountId(source.accountId);
        row.setDefinitionId(context.definitionId());
        row.setExecutionId(context.executionId());
        row.setAttemptId(context.attemptId());
        row.setOwnerEpoch(context.ownerEpoch());
        row.setSourceVersion(source.credentialVersion);
        row.setAuthGeneration(source.authGeneration);
        row.setSessionGeneration(source.sessionGeneration);
        row.setCookieCipher(cookieCipher);
        row.setStorageCipher(storageCipher);
        row.setExpiresAt(jdbc.queryForObject(
                "SELECT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + INTERVAL '1 day'", java.time.LocalDateTime.class));
        if (candidates.insert(row) != 1 || row.getId() == null)
            throw new IllegalStateException("BROWSER_CANDIDATE_INSERT_FAILED");
    }

    /** Called by Handler.persistResult inside the kernel's fenced completion transaction, after Site/Account locks. */
    public void activate(JobContext context) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("BROWSER_CANDIDATE_ACTIVATION_REQUIRES_TRANSACTION");
        if (jdbc.queryForObject(
                        context.reconciliation() ? """
                                  SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON a.execution_id=e.id
                                  WHERE e.id=? AND a.id=? AND e.reconcile_epoch=?
                                    AND a.owner_epoch=? AND a.state='RUNNING'
                                  """ : """
                                  SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON a.execution_id=e.id
                                  WHERE e.id=? AND a.id=? AND e.owner_epoch=?
                                    AND a.owner_epoch=? AND a.state='RUNNING'
                                  """,
                        Integer.class,
                        context.executionId(),
                        context.attemptId(),
                        context.ownerEpoch(),
                        context.ownerEpoch())
                != 1) throw new IllegalStateException("BROWSER_CANDIDATE_STALE_OWNER");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM checkin_browser_session_candidate WHERE execution_id=? AND attempt_id=? AND owner_epoch=? FOR UPDATE",
                context.executionId(),
                context.attemptId(),
                context.ownerEpoch());
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.getFirst();
        long account = ((Number) row.get("account_id")).longValue(),
                version = ((Number) row.get("source_version")).longValue(),
                generation = ((Number) row.get("auth_generation")).longValue();
        if (account != Long.parseLong(context.snapshot().get("accountId").toString()))
            throw new IllegalStateException("BROWSER_CANDIDATE_OWNER_MISMATCH");
        String cookies = vault.open(
                "checkin",
                account,
                candidateField(context, generation, version, "c"),
                row.get("cookie_cipher").toString());
        String storage = vault.open(
                "checkin",
                account,
                candidateField(context, generation, version, "s"),
                row.get("storage_cipher").toString());
        long next = Math.incrementExact(version);
        String cookieCipher = vault.seal("checkin", account, "cookie_jar_cipher", next, cookies);
        String storageCipher = vault.seal("checkin", account, "browser_storage_cipher", next, storage);
        jdbc.update(
                "UPDATE checkin_account SET cookie_jar_cipher=?,browser_storage_cipher=?,credential_version=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=? AND credential_version=? AND auth_generation=? AND session_generation=? AND archived_at IS NULL",
                cookieCipher,
                storageCipher,
                next,
                account,
                version,
                generation,
                row.get("session_generation"));
        // A late result can still prove the remote outcome; a failed source CAS must preserve the newer credentials.
        jdbc.update("DELETE FROM checkin_browser_session_candidate WHERE id=?", row.get("id"));
    }

    private static String candidateField(JobContext context, long generation, long sourceVersion, String suffix) {
        return "bsc_"
                + CheckinBrowserLedger.hash(sourceVersion + ":" + generation + ":" + context.executionId() + ":"
                                + context.attemptId() + ":" + context.ownerEpoch())
                        .substring(0, 48)
                + "_" + suffix;
    }

    public static List<Cookie> cookies(JsonNode entries, String origin, Set<String> origins) {
        if (!entries.isArray() || entries.size() > 100) throw new IllegalArgumentException("BROWSER_COOKIE_LIMIT");
        List<Cookie> result = new ArrayList<>();
        for (JsonNode entry : entries) {
            String name = entry.path("name").asString(),
                    value = entry.path("value").asString();
            String domain = entry.path("domain").asString(),
                    path = entry.path("path").asString();
            boolean hostOnly = entry.path("hostOnly").asBoolean(true);
            if (!name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,256}")
                    || value.length() > 8192
                    || value.indexOf(0) >= 0
                    || domain.isBlank()
                    || !path.startsWith("/")) throw new IllegalArgumentException("BROWSER_COOKIE_INVALID");
            if (origins.stream()
                    .map(URI::create)
                    .noneMatch(uri -> uri.getHost().equalsIgnoreCase(domain)
                            || !hostOnly
                                    && uri.getHost()
                                            .toLowerCase(java.util.Locale.ROOT)
                                            .endsWith("." + domain.toLowerCase(java.util.Locale.ROOT))))
                throw new IllegalArgumentException("BROWSER_COOKIE_DOMAIN_DENIED");
            Cookie cookie = new Cookie(name, value)
                    .setDomain(hostOnly ? domain : "." + domain)
                    .setPath(path)
                    .setSecure(entry.path("secure").asBoolean())
                    .setHttpOnly(entry.path("httpOnly").asBoolean());
            if (entry.path("sameSite").isString())
                cookie.setSameSite(SameSiteAttribute.valueOf(
                        entry.path("sameSite").asString().toUpperCase(java.util.Locale.ROOT)));
            if (entry.path("expiresAt").isString()) {
                Instant expiry = Instant.parse(entry.path("expiresAt").asString());
                if (!expiry.isAfter(Instant.now())) continue;
                cookie.setExpires(expiry.getEpochSecond());
            }
            result.add(cookie);
        }
        return List.copyOf(result);
    }

    /** StorageState is data, never evaluated code; only localStorage at explicitly allowed origins is accepted. */
    public static void validateStorage(JsonNode state, Set<String> allowed) {
        if (!state.isObject()
                || state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 256 * 1024
                || !state.path("origins").isArray()
                || state.path("origins").size() > 32) throw new IllegalArgumentException("BROWSER_STORAGE_INVALID");
        for (Map.Entry<String, JsonNode> field : state.properties())
            if (!Set.of("cookies", "origins").contains(field.getKey()))
                throw new IllegalArgumentException("BROWSER_STORAGE_FIELD_DENIED");
        Set<String> seen = new java.util.HashSet<>();
        for (JsonNode entry : state.path("origins")) {
            String origin = entry.path("origin").asString();
            if (!allowed.contains(origin)
                    || !seen.add(origin)
                    || !entry.path("localStorage").isArray()
                    || entry.path("localStorage").size() > 200)
                throw new IllegalArgumentException("BROWSER_STORAGE_ORIGIN_DENIED");
            for (Map.Entry<String, JsonNode> field : entry.properties())
                if (!Set.of("origin", "localStorage").contains(field.getKey()))
                    throw new IllegalArgumentException("BROWSER_STORAGE_FIELD_DENIED");
            Set<String> keys = new java.util.HashSet<>();
            for (JsonNode item : entry.path("localStorage")) {
                if (!item.path("name").isString()
                        || !item.path("value").isString()
                        || item.size() != 2
                        || !keys.add(item.path("name").asString())
                        || item.path("name").asString().length() > 1024
                        || item.path("value").asString().length() > 65536)
                    throw new IllegalArgumentException("BROWSER_STORAGE_VALUE_INVALID");
            }
        }
    }
}
