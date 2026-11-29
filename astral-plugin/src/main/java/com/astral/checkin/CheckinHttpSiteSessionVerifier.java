package com.astral.checkin;

import com.astral.checkin.CheckinDtos.CookieEntry;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinService.SiteSessionVerifier;
import com.astral.checkin.proxy.ProxyRoute;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Read-only identity probe using the site's frozen published HTTP workflow. */
@Component
final class CheckinHttpSiteSessionVerifier implements SiteSessionVerifier {
    private final JdbcTemplate jdbc;
    private final CheckinHttpTransport transport;

    CheckinHttpSiteSessionVerifier(JdbcTemplate jdbc, CheckinHttpTransport transport) {
        this.jdbc = jdbc;
        this.transport = transport;
    }

    @Override
    public String type() {
        return "HTTP_COOKIE";
    }

    @Override
    public String verifySubject(
            CheckinSite site,
            URI targetOrigin,
            List<CookieEntry> candidate,
            ProxyRoute route,
            Runnable beforeNetwork,
            Duration timeout) {
        if (site == null
                || site.getPublishedWorkflowId() == null
                || route == null
                || beforeNetwork == null
                || timeout == null
                || timeout.isNegative()
                || timeout.isZero()
                || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new CheckinHttpTransport.Failure("TARGET_VERIFICATION_UNAVAILABLE");
        }
        Set<String> origins = origins(site.getAllowedOriginsJson());
        URI origin;
        try {
            origin = CheckinAuthPolicy.httpsUri(CheckinAuthPolicy.origin(targetOrigin.toASCIIString()));
        } catch (IllegalArgumentException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_NOT_ALLOWED");
        }
        if (!origins.contains(CheckinAuthPolicy.originOf(origin))) {
            throw new CheckinHttpTransport.Failure("TARGET_NOT_ALLOWED");
        }
        String executor = site.getExecutorType();
        String template = site.getTemplateType();
        String json = jdbc.query(
                """
                SELECT steps_json FROM checkin_workflow_version
                WHERE id = ? AND site_id = ? AND state = 'PUBLISHED' AND revoked_at IS NULL
                """, result -> result.next() ? result.getString(1) : null, site.getPublishedWorkflowId(), site.getId());
        if (json == null) {
            throw new CheckinHttpTransport.Failure("PUBLISHED_WORKFLOW_UNAVAILABLE");
        }
        JsonNode workflow;
        try {
            workflow = CheckinWorkflow.JSON.readTree(json);
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("PUBLISHED_WORKFLOW_INVALID");
        }
        CheckinWorkflow.Compiled compiled;
        try {
            compiled = CheckinWorkflow.compile(workflow, executor, template);
        } catch (CheckinWorkflow.Invalid ex) {
            throw new CheckinHttpTransport.Failure("PUBLISHED_WORKFLOW_INVALID");
        }
        CheckinCookieJar jar = new CheckinCookieJar(origins, candidate);
        URI endpoint = origin.resolve(compiled.identity().path());
        Instant deadline = Instant.now().plus(timeout);
        CheckinHttpTransport.Response response = transport.send(
                origins,
                endpoint,
                "GET",
                Map.of("Accept", "application/json"),
                new byte[0],
                jar,
                deadline,
                () -> {},
                false,
                route,
                true,
                beforeNetwork);
        if (response.status() != 200 || !contentType(response, "application/json")) {
            throw new CheckinHttpTransport.Failure("TARGET_IDENTITY_UNVERIFIED");
        }
        JsonNode payload;
        try {
            payload = CheckinWorkflow.JSON.readTree(response.body());
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_IDENTITY_UNVERIFIED");
        }
        JsonNode subject = payload.at(compiled.identity().subject());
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
            if (!node.isArray() || node.isEmpty() || node.size() > 32) {
                throw new IllegalArgumentException();
            }
            return java.util.stream.StreamSupport.stream(node.spliterator(), false)
                    .map(JsonNode::asString)
                    .map(CheckinAuthPolicy::origin)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("TARGET_POLICY_UNAVAILABLE");
        }
    }

    private static boolean contentType(CheckinHttpTransport.Response response, String expected) {
        return response.values("Content-Type").stream()
                .anyMatch(value -> value.toLowerCase(java.util.Locale.ROOT)
                        .split(";", 2)[0]
                        .strip()
                        .equals(expected));
    }
}
