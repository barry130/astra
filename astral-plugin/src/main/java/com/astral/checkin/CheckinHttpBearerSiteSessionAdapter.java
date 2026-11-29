package com.astral.checkin;

import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Read-only Bearer identity probe from the site's active published HTTP workflow. */
@Component
final class CheckinHttpBearerSiteSessionAdapter implements CheckinSiteSessionAdapter {
    static final String TYPE = "HTTP_BEARER";
    private final JdbcTemplate jdbc;
    private final CheckinHttpTransport transport;
    private final CheckinProxyService proxies;

    CheckinHttpBearerSiteSessionAdapter(
            JdbcTemplate jdbc, CheckinHttpTransport transport, CheckinProxyService proxies) {
        this.jdbc = jdbc;
        this.transport = transport;
        this.proxies = proxies;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public boolean supportsProvider(String providerAdapterType) {
        return "RFC8628".equals(providerAdapterType);
    }

    @Override
    public String verifySubject(
            CheckinSite site,
            CheckinAccount account,
            CheckinProvider provider,
            String accessToken,
            ProxyRoute route,
            Runnable beforeNetwork,
            Duration timeout) {
        if (site == null
                || account == null
                || provider == null
                || accessToken == null
                || accessToken.isBlank()
                || site.getPublishedWorkflowId() == null
                || !"HTTP".equals(site.getExecutorType())
                || !TYPE.equals(account.getSiteAdapterType())
                || !supportsProvider(provider.getAdapterType())
                || route == null
                || beforeNetwork == null
                || timeout == null
                || timeout.isZero()
                || timeout.isNegative()
                || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new CheckinHttpTransport.Failure("TARGET_VERIFICATION_UNAVAILABLE");
        }
        Set<String> origins = origins(site.getAllowedOriginsJson());
        URI base;
        try {
            base = CheckinAuthPolicy.httpsUri(site.getBaseUrl());
        } catch (IllegalArgumentException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_NOT_ALLOWED");
        }
        URI origin;
        try {
            origin = CheckinAuthPolicy.httpsUri(CheckinAuthPolicy.origin(base.toASCIIString()));
        } catch (IllegalArgumentException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_NOT_ALLOWED");
        }
        if (!origins.contains(CheckinAuthPolicy.originOf(origin))
                || site.getArchivedAt() != null
                || account.getArchivedAt() != null
                || Boolean.TRUE.equals(account.getUseProxyPool()) == route.isDirect()) {
            throw new CheckinHttpTransport.Failure("TARGET_NOT_ALLOWED");
        }
        String workflowJson = jdbc.query(
                "SELECT steps_json FROM checkin_workflow_version WHERE id=? AND site_id=? "
                        + "AND state='PUBLISHED' AND revoked_at IS NULL",
                rs -> rs.next() ? rs.getString(1) : null,
                site.getPublishedWorkflowId(),
                site.getId());
        if (workflowJson == null) throw new CheckinHttpTransport.Failure("PUBLISHED_WORKFLOW_UNAVAILABLE");
        CheckinWorkflow.Compiled workflow;
        try {
            JsonNode content = CheckinWorkflow.JSON.readTree(workflowJson);
            workflow = CheckinWorkflow.compile(content, site.getExecutorType(), site.getTemplateType());
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("PUBLISHED_WORKFLOW_INVALID");
        }
        URI endpoint = origin.resolve(workflow.identity().path());
        Runnable fence = () -> {
            beforeNetwork.run();
            proxies.fence(route, true);
        };
        CheckinHttpTransport.Response response = transport.send(
                origins,
                endpoint,
                "GET",
                java.util.Map.of("Accept", "application/json", "Authorization", "Bearer " + accessToken),
                new byte[0],
                new CheckinCookieJar(origins, List.of()),
                Instant.now().plus(timeout),
                () -> {},
                false,
                route,
                true,
                fence);
        if (response.status() != 200 || !json(response)) {
            throw new CheckinHttpTransport.Failure("TARGET_IDENTITY_UNVERIFIED");
        }
        JsonNode payload;
        try {
            payload = CheckinWorkflow.JSON.readTree(response.body());
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_IDENTITY_UNVERIFIED");
        }
        JsonNode subject = payload.at(workflow.identity().subject());
        if (!subject.isString()
                || subject.asString().isBlank()
                || subject.asString().length() > 512) {
            throw new CheckinHttpTransport.Failure("TARGET_IDENTITY_UNVERIFIED");
        }
        return subject.asString();
    }

    private static Set<String> origins(String json) {
        try {
            JsonNode node = CheckinWorkflow.JSON.readTree(json);
            if (!node.isArray() || node.isEmpty() || node.size() > 32) throw new IllegalArgumentException();
            return StreamSupport.stream(node.spliterator(), false)
                    .map(JsonNode::asString)
                    .map(CheckinAuthPolicy::origin)
                    .collect(Collectors.toUnmodifiableSet());
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_POLICY_UNAVAILABLE");
        }
    }

    private static boolean json(CheckinHttpTransport.Response response) {
        return response.values("Content-Type").stream()
                .anyMatch(value ->
                        value.toLowerCase(Locale.ROOT).split(";", 2)[0].strip().equals("application/json"));
    }
}
