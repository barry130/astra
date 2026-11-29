package com.astral.checkin.browser;

import com.astral.checkin.CheckinBrowserWorkflow;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Cookie candidates are probed read-only in an owned browser before the service's activation CAS. */
@Component
public final class CheckinBrowserAuthorizer {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ManagedCheckinChrome chrome;
    private final CheckinProxyService proxies;
    private final JdbcTemplate jdbc;

    public CheckinBrowserAuthorizer(ManagedCheckinChrome chrome, CheckinProxyService proxies, JdbcTemplate jdbc) {
        this.chrome = chrome;
        this.proxies = proxies;
        this.jdbc = jdbc;
    }

    public String verify(
            long accountId,
            long attemptId,
            long generation,
            long baseVersion,
            int siteVersion,
            int accountVersion,
            long sessionGeneration,
            Long groupId,
            long siteId,
            String baseUrl,
            String cookieJson,
            JsonNode storage,
            Set<String> origins,
            Instant deadline,
            AtomicReference<ProxyRoute> routeReference) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("BROWSER_IO_IN_TRANSACTION");
        List<Map<String, Object>> workflows = jdbc.queryForList(
                "SELECT w.steps_json,w.content_hash,s.template_type FROM checkin_site s JOIN checkin_workflow_version w ON w.id=s.published_workflow_id AND w.site_id=s.id WHERE s.id=? AND s.version=? AND s.executor_type='BROWSER' AND w.state='PUBLISHED' AND w.revoked_at IS NULL",
                siteId,
                siteVersion);
        if (workflows.size() != 1) throw new IllegalStateException("BROWSER_AUTH_WORKFLOW_UNAVAILABLE");
        Map<String, Object> row = workflows.getFirst();
        String content = row.get("steps_json").toString();
        if (!CheckinBrowserLedger.hash(content).equals(row.get("content_hash")))
            throw new IllegalStateException("BROWSER_AUTH_WORKFLOW_HASH");
        var workflow = CheckinBrowserWorkflow.compile(
                JSON.readTree(content), "BROWSER", row.get("template_type").toString());
        ProxyRoute route = proxies.acquire(accountId, groupId, null, attemptId, sessionGeneration);
        routeReference.set(route);
        Runnable fence = () -> {
            Integer valid = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM checkin_site s JOIN checkin_account a ON a.site_id=s.id JOIN checkin_auth_attempt t ON t.account_id=a.id WHERE s.id=? AND s.version=? AND s.archived_at IS NULL AND a.id=? AND a.version=? AND a.credential_version=? AND a.auth_generation=? AND a.session_generation=? AND a.archived_at IS NULL AND t.id=? AND t.generation=? AND t.state='PENDING' AND t.expires_at>CURRENT_TIMESTAMP AT TIME ZONE 'UTC'",
                    Integer.class,
                    siteId,
                    siteVersion,
                    accountId,
                    accountVersion,
                    baseVersion,
                    generation,
                    sessionGeneration,
                    attemptId,
                    generation);
            if (valid == null || valid != 1) throw new IllegalStateException("BROWSER_AUTH_CANDIDATE_REVOKED");
            proxies.fence(route, true);
        };
        fence.run();
        proxies.markUsed(route, true);
        JsonNode jar = JSON.readTree(cookieJson);
        try (var browser = chrome.open(accountId, origins, route, deadline, fence, null)) {
            browser.install(
                    CheckinBrowserCredentials.cookies(
                            jar.path("cookies"), jar.path("origin").asString(), origins),
                    storage);
            return browser.identity(baseUrl, workflow.identity());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("BROWSER_AUTH_WORKER_FAILED", failure);
        }
    }

    public void promote(ProxyRoute route, long sessionGeneration) {
        if (route != null) proxies.promoteAuth(route, sessionGeneration);
    }

    public void release(ProxyRoute route) {
        if (route != null) proxies.release(route);
    }
}
