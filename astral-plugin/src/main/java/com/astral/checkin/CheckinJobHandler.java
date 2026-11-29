package com.astral.checkin;

import com.astral.checkin.CheckinDtos.CookieEntry;
import com.astral.checkin.CheckinDtos.SameSite;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResult;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperation;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperationMapper;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobContext.EffectHandle;
import com.astral.job.api.JobContext.EffectKind;
import com.astral.job.api.JobContext.EffectOutcome;
import com.astral.job.api.JobContext.PendingEffect;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobResult;
import com.astral.job.api.JobResult.Outcome;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.metrics.JobMetrics;
import com.astral.plugin.api.PluginRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Executes frozen HTTP workflows synchronously; each write is journaled before network transmission. */
@Component
public class CheckinJobHandler implements JobHandler {
    private static final int MAX_VARIABLES = 256 * 1024;
    private final JdbcTemplate jdbc;
    private final CheckinHttpTransport transport;
    private final CheckinOperationMapper operations;
    private final CheckinDailyResultMapper dailyResults;
    private final JobCredentialVault vault;
    private final PluginRegistry plugins;
    private final CheckinProxyService proxies;

    public CheckinJobHandler(
            JdbcTemplate jdbc,
            CheckinHttpTransport transport,
            CheckinOperationMapper operations,
            CheckinDailyResultMapper dailyResults,
            JobCredentialVault vault,
            PluginRegistry plugins,
            CheckinProxyService proxies) {
        this.jdbc = jdbc;
        this.transport = transport;
        this.operations = operations;
        this.dailyResults = dailyResults;
        this.vault = vault;
        this.plugins = plugins;
        this.proxies = proxies;
    }

    @Override
    public String type() {
        return "CHECKIN";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type",
                "object",
                "required",
                List.of("accountId"),
                "properties",
                Map.of(
                        "accountId",
                        Map.of("type", "string", "format", "decimal-id"),
                        "workflowSelection",
                        Map.of("enum", List.of("FOLLOW_PUBLISHED", "PINNED")),
                        "workflowVersionId",
                        Map.of("type", "string", "format", "decimal-id")));
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.HTTP, Capability.READ_ONLY, Capability.IDEMPOTENT, Capability.RECONCILABLE);
    }

    @Override
    public void validate(Map<String, Object> parameters) {
        if (parameters == null || !parameters.containsKey("accountId")) {
            throw new IllegalArgumentException("accountId is required");
        }
        positive(parameters.get("accountId"));
        String selection =
                parameters.getOrDefault("workflowSelection", "FOLLOW_PUBLISHED").toString();
        if (!Set.of("FOLLOW_PUBLISHED", "PINNED").contains(selection)) {
            throw new IllegalArgumentException("Invalid workflowSelection");
        }
        if ("PINNED".equals(selection)) positive(parameters.get("workflowVersionId"));
    }

    @Override
    public JobResult execute(JobContext context) {
        String accountId = text(context.snapshot(), "accountId");
        String siteId = text(context.snapshot(), "siteId");
        String date = text(context.snapshot(), "businessDate");
        Frozen frozen = null;
        try {
            if (!plugins.isEnabled(CheckinPlugin.ID)) return blocked("PLUGIN_DISABLED");
            if (!context.pendingEffects().isEmpty()) {
                return new JobResult(
                        Outcome.UNKNOWN,
                        "UNRESOLVED_EFFECT",
                        "UNKNOWN",
                        null,
                        Map.of("pending", context.pendingEffects().size()),
                        Map.of());
            }
            frozen = frozen(context);
            var identity = query(frozen, context, frozen.workflow().identity(), "IDENTITY_MISMATCH");
            String subject = string(identity, frozen.workflow().identity().subject());
            if (!subject.equals(frozen.expectedSubject())) {
                return new JobResult(
                        Outcome.AUTH_REQUIRED,
                        "IDENTITY_MISMATCH",
                        "AUTHENTICATION",
                        null,
                        Map.of(),
                        Map.of("accountId", accountId));
            }
            var today = probeToday(frozen, context);
            if (!today.subject().equals(frozen.expectedSubject())
                    || !today.date().equals(date)) {
                return blocked("TODAY_IDENTITY_OR_DATE_MISMATCH");
            }
            if (today.done()) return alreadyDone(frozen, subject);
            Map<String, CheckinWorkflowValues.Value> variables = new LinkedHashMap<>();
            variables.put("subject", new CheckinWorkflowValues.Value(subject, false));
            variables.put("businessDate", new CheckinWorkflowValues.Value(date, false));
            if (frozen.accessToken() != null) {
                variables.put("accessToken", new CheckinWorkflowValues.Value(frozen.accessToken(), true));
            }
            RunState state = new RunState(frozen, context, variables);
            for (int i = 0; i < frozen.workflow().steps().size(); i++) {
                CheckinWorkflow.Step step = frozen.workflow().steps().get(i);
                try {
                    state.step(step);
                } catch (StepFailure failure) {
                    context.log("CHECKIN_STEP_FAILED", "WARN", Map.of("stepId", step.id(), "reason", failure.code()));
                    if (!step.continueOnFailure()) {
                        return new JobResult(
                                failure.unknown() ? Outcome.UNKNOWN : Outcome.RETRYABLE_FAILURE,
                                failure.code(),
                                failure.unknown() ? "UNKNOWN" : "REMOTE",
                                null,
                                Map.of("stepId", step.id()),
                                Map.of());
                    }
                }
                if (state.branchTarget() != null) {
                    i = frozen.workflow().ids().get(state.branchTarget()) - 1;
                    state.clearBranch();
                }
            }
            TodayResult verified = probeToday(frozen, context);
            if (!verified.subject().equals(frozen.expectedSubject())
                    || !verified.date().equals(date)) {
                return blocked("VERIFY_IDENTITY_OR_DATE_MISMATCH");
            }
            if (!verified.done()) {
                return new JobResult(
                        Outcome.UNKNOWN,
                        "EFFECT_NOT_VERIFIED",
                        "UNKNOWN",
                        null,
                        Map.of("businessDate", date),
                        Map.of());
            }
            return success(frozen, verified.subject(), state.lastOperationId());
        } catch (JobGateException gate) {
            return new JobResult(
                    gate.authorizationRequired() ? Outcome.AUTH_REQUIRED : Outcome.BLOCKED,
                    gate.reasonCode(),
                    gate.authorizationRequired() ? "AUTHENTICATION" : "CONFIGURATION",
                    null,
                    Map.of(),
                    Map.of());
        } catch (CheckinHttpTransport.Failure failure) {
            return new JobResult(Outcome.RETRYABLE_FAILURE, failure.getMessage(), "NETWORK", null, Map.of(), Map.of());
        } catch (CheckinCredentialFailure failure) {
            return new JobResult(
                    Outcome.AUTH_REQUIRED,
                    "CREDENTIALS_UNAVAILABLE",
                    "AUTHENTICATION",
                    null,
                    Map.of(),
                    Map.of("accountId", accountId));
        } catch (ProxyPoolEmpty unavailable) {
            return new JobResult(Outcome.BLOCKED, "PROXY_UNAVAILABLE", "CONFIGURATION", null, Map.of(), Map.of());
        } catch (ProxyGateMismatch mismatch) {
            return new JobResult(
                    Outcome.AUTH_REQUIRED,
                    "PROXY_ROUTE_INVALID",
                    "AUTHENTICATION",
                    null,
                    Map.of(),
                    Map.of("accountId", accountId));
        } catch (org.springframework.dao.TransientDataAccessException busy) {
            throw busy;
        } catch (RuntimeException failure) {
            context.log(
                    "CHECKIN_EXECUTION_ERROR",
                    "ERROR",
                    Map.of(
                            "exceptionType",
                            failure.getClass().getSimpleName(),
                            "location",
                            failure.getStackTrace().length == 0
                                    ? "unknown"
                                    : failure.getStackTrace()[0].getClassName() + "."
                                            + failure.getStackTrace()[0].getMethodName()));
            return new JobResult(
                    Outcome.FINAL_FAILURE, "CHECKIN_EXECUTION_FAILED", "INTERNAL", null, Map.of(), Map.of());
        } finally {
            // The transport is synchronous and closes its per-request client before returning or throwing.
            context.reportStopped();
            // Never release unconditionally: unresolved effects keep the lease isolated for reconciliation,
            // and the proxy service itself confirms release only from durable terminal evidence.
            if (frozen != null && context.pendingEffects().isEmpty()) {
                proxies.release(frozen.route());
            }
        }
    }

    @Override
    public JobResult reconcile(JobContext context) {
        List<PendingEffect> pending = context.pendingEffects();
        if (pending.isEmpty()) return blocked("NO_EFFECT_TO_RECONCILE");
        try {
            Frozen frozen = frozen(context);
            TodayResult result = probeToday(frozen, context);
            if (!result.subject().equals(frozen.expectedSubject())
                    || !result.date().equals(text(context.snapshot(), "businessDate"))) {
                return new JobResult(
                        Outcome.UNKNOWN,
                        "REMOTE_IDENTITY_UNCONFIRMED",
                        "UNKNOWN",
                        null,
                        Map.of("pending", pending.size()),
                        Map.of());
            }
            if (!result.done()) {
                return new JobResult(
                        Outcome.UNKNOWN,
                        "REMOTE_EFFECT_UNCONFIRMED",
                        "UNKNOWN",
                        null,
                        Map.of("pending", pending.size()),
                        Map.of());
            }
            for (PendingEffect effect : pending) {
                context.confirmEffect(
                        effect.handle(),
                        EffectOutcome.CONFIRMED_SUCCESS,
                        Map.of("evidence", "DAILY_RESULT", "businessDate", result.date()),
                        () -> updateOperation(
                                effect.handle().effectId(),
                                "CONFIRMED_SUCCESS",
                                "{\"businessDate\":\"" + result.date() + "\"}"));
            }
            return success(frozen, result.subject(), pending.getFirst().handle().effectId());
        } catch (JobGateException gate) {
            return new JobResult(Outcome.UNKNOWN, gate.reasonCode(), "UNKNOWN", null, Map.of(), Map.of());
        } catch (ProxyPoolEmpty unavailable) {
            return new JobResult(Outcome.BLOCKED, "PROXY_UNAVAILABLE", "CONFIGURATION", null, Map.of(), Map.of());
        } catch (ProxyGateMismatch mismatch) {
            return new JobResult(
                    Outcome.AUTH_REQUIRED, "PROXY_ROUTE_INVALID", "AUTHENTICATION", null, Map.of(), Map.of());
        } catch (RuntimeException failure) {
            return new JobResult(Outcome.UNKNOWN, "RECONCILIATION_UNAVAILABLE", "UNKNOWN", null, Map.of(), Map.of());
        }
    }

    @Override
    public void persistResult(JobContext context, JobResult result) {
        if (result.outcome() != Outcome.SUCCESS && result.outcome() != Outcome.ALREADY_DONE) return;
        String siteId = text(context.snapshot(), "siteId");
        String accountId = text(context.snapshot(), "accountId");
        LocalDate date = LocalDate.parse(text(context.snapshot(), "businessDate"));
        // Serialize same-day persistence on the account parent row (design 11.6): the concurrent
        // loser re-checks inside the lock and returns without writing, so its transaction stays
        // valid and its own commit (outbox/SQL) continues; no statement is ever left aborted.
        jdbc.queryForObject(
                "SELECT id FROM checkin_account WHERE id=? FOR UPDATE", Long.class, Long.parseLong(accountId));
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_daily_result WHERE site_id=? AND account_id=? AND business_date=?",
                        Integer.class,
                        Long.parseLong(siteId),
                        Long.parseLong(accountId),
                        date)
                > 0) return;
        LocalDateTime now = dbNow();
        CheckinDailyResult row = new CheckinDailyResult();
        row.setSiteId(Long.parseLong(siteId));
        row.setAccountId(Long.parseLong(accountId));
        row.setBusinessDate(date);
        row.setStatus(result.outcome() == Outcome.ALREADY_DONE ? "VERIFIED_ALREADY_DONE" : "VERIFIED_SUCCESS");
        row.setExecutionId(context.executionId());
        row.setExecutionRef(Long.toString(context.executionId()));
        Object operation = result.evidence().get("operationId");
        row.setOperationId(operation == null ? null : operation.toString());
        row.setRemoteSubject(result.evidence().get("subject").toString());
        row.setVerifiedAt(now);
        row.setExpiresAt(now.plusDays(400));
        row.setRetentionSource("DEFAULT");
        row.setRetentionVersion(1);
        row.setEvidenceJson("{\"source\":\"today-endpoint\"}");
        row.setRewardSummaryJson(null);
        if (dailyResults.insert(row) != 1 || row.getId() == null) {
            throw new IllegalStateException("Daily result persistence failed");
        }
    }

    private Frozen frozen(JobContext context) {
        Map<String, Object> snapshot = context.snapshot();
        String content = text(snapshot, "workflowContent");
        if (!sha256(content).equals(text(snapshot, "contentHash"))) {
            throw new CheckinHttpTransport.Failure("WORKFLOW_HASH_MISMATCH");
        }
        JsonNode root = CheckinWorkflow.JSON.readTree(content);
        CheckinWorkflow.Compiled workflow =
                CheckinWorkflow.compile(root, text(snapshot, "executorType"), text(snapshot, "templateType"));
        long accountId = Long.parseLong(text(snapshot, "accountId"));
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT auth_type,site_adapter_type,cookie_jar_cipher,access_token_cipher,credential_version FROM checkin_account WHERE id = ?",
                accountId);
        String authType = String.valueOf(row.getOrDefault("auth_type", ""));
        String accessToken = null;
        String origin;
        List<CookieEntry> jar = new ArrayList<>();
        if ("DEVICE_CODE".equals(authType) && "HTTP_BEARER".equals(row.get("site_adapter_type"))) {
            Object envelope = row.get("access_token_cipher");
            if (envelope == null) throw new CheckinCredentialFailure();
            try {
                accessToken = vault.open(CheckinPlugin.ID, accountId, "access_token_cipher", envelope.toString());
            } catch (RuntimeException failure) {
                throw new CheckinCredentialFailure();
            }
            if (accessToken == null || accessToken.isBlank()) throw new CheckinCredentialFailure();
            origin = CheckinAuthPolicy.origin(text(snapshot, "baseUrl"));
        } else {
            Object envelope = row.get("cookie_jar_cipher");
            if (envelope == null) throw new CheckinCredentialFailure();
            String plain;
            try {
                plain = vault.open(CheckinPlugin.ID, accountId, "cookie_jar_cipher", envelope.toString());
            } catch (RuntimeException failure) {
                throw new CheckinCredentialFailure();
            }
            JsonNode cookies = CheckinWorkflow.JSON.readTree(plain);
            origin = cookies.path("origin").asString();
            JsonNode entries = cookies.path("cookies");
            if (!entries.isArray() || entries.isEmpty()) throw new CheckinCredentialFailure();
            for (JsonNode cookie : entries) {
                String sameSite = cookie.path("sameSite").isMissingNode()
                        ? null
                        : cookie.path("sameSite").asString();
                String expires = cookie.path("expiresAt").isMissingNode()
                        ? null
                        : cookie.path("expiresAt").asString();
                jar.add(new CookieEntry(
                        cookie.path("name").asString(),
                        cookie.path("value").asString(),
                        cookie.path("domain").asString(),
                        cookie.path("path").asString(),
                        cookie.path("hostOnly").asBoolean(),
                        cookie.path("secure").asBoolean(),
                        cookie.path("httpOnly").asBoolean(),
                        sameSite == null ? null : SameSite.valueOf(sameSite),
                        expires == null ? null : Instant.parse(expires)));
            }
        }
        Set<String> origins = snapshot.get("allowedOrigins") instanceof List<?> list
                ? list.stream().map(Object::toString).collect(java.util.stream.Collectors.toUnmodifiableSet())
                : Set.of();
        if (!origins.contains(CheckinAuthPolicy.origin(origin))) throw new CheckinCredentialFailure();
        long credentialVersion = ((Number) row.get("credential_version")).longValue();
        // The frozen proxy group comes from the immutable execution snapshot (never re-read from the live
        // account); the live row is only re-verified inside the proxy service under the account lock.
        Long proxyGroupId = proxyGroup(snapshot);
        long sessionGeneration = sessionGeneration(snapshot);
        if (proxyGroupId != null && !proxies.available(proxyGroupId)) {
            // Pool exhaustion is a resource shortage, never a credential gate failure.
            JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.unavailable", "kind", "pool"));
            throw new ProxyPoolEmpty();
        }
        ProxyRoute route;
        try {
            route = proxies.acquire(accountId, proxyGroupId, context.executionId(), null, sessionGeneration);
        } catch (CheckinProxyService.ProxyUnavailable invalidRoute) {
            // Ownership/version revocation is a gate failure; it must not masquerade as pool exhaustion.
            JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.unavailable", "kind", "gate"));
            throw new ProxyGateMismatch();
        }
        JobMetrics.committed(
                () -> JobMetrics.increment("checkin.proxy.acquire", "route", route.isDirect() ? "direct" : "pool"));
        return new Frozen(
                snapshot,
                workflow,
                origins,
                origin,
                new CheckinCookieJar(origins, jar),
                accessToken,
                credentialVersion,
                text(snapshot, "expectedSubject"),
                proxyGroupId,
                sessionGeneration,
                route);
    }

    private TodayResult probeToday(Frozen frozen, JobContext context) {
        CheckinHttpTransport.Response response =
                get(frozen, context, frozen.workflow().today().path());
        if (response.status() != 200 || !contentType(response, "application/json")) {
            throw new CheckinHttpTransport.Failure("TODAY_PROBE_FAILED");
        }
        JsonNode payload = CheckinWorkflow.JSON.readTree(response.body());
        String subject = string(payload, frozen.workflow().today().subject());
        String date = string(payload, frozen.workflow().today().date());
        JsonNode done = payload.at(frozen.workflow().today().done());
        if (!done.isBoolean()) throw new CheckinHttpTransport.Failure("TODAY_PROBE_INVALID");
        return new TodayResult(subject, date, done.booleanValue());
    }

    private JsonNode query(Frozen frozen, JobContext context, CheckinWorkflow.Probe probe, String failureCode) {
        CheckinHttpTransport.Response response = get(frozen, context, probe.path());
        if (response.status() != 200 || !contentType(response, "application/json")) {
            throw new CheckinHttpTransport.Failure(failureCode);
        }
        try {
            return CheckinWorkflow.JSON.readTree(response.body());
        } catch (RuntimeException malformed) {
            throw new CheckinHttpTransport.Failure(failureCode);
        }
    }

    private CheckinHttpTransport.Response get(Frozen frozen, JobContext context, String path) {
        URI target = frozen.originUri().resolve(CheckinWorkflow.relative(path, "workflow.path"));
        // Every network step re-runs the full fence: kernel ownership plus credential and route currency.
        Runnable fence = () -> {
            context.beforeRead();
            assertBearerCurrent(frozen);
        };
        return transport.send(
                frozen.origins(),
                target,
                "GET",
                frozen.accessToken() == null
                        ? Map.of("Accept", "application/json")
                        : Map.of("Accept", "application/json", "Authorization", "Bearer " + frozen.accessToken()),
                new byte[0],
                frozen.cookies(),
                context.deadline(),
                fence,
                false,
                frozen.route(),
                true,
                fence);
    }

    private void assertBearerCurrent(Frozen frozen) {
        if (frozen.accessToken() == null) return;
        long accountId = Long.parseLong(text(frozen.snapshot(), "accountId"));
        Map<String, Object> live = jdbc.queryForMap(
                "SELECT credential_version,auth_type,site_adapter_type,session_health,expected_subject,"
                        + "(token_expires_at IS NULL OR token_expires_at>CURRENT_TIMESTAMP AT TIME ZONE 'UTC') AS token_live "
                        + "FROM checkin_account WHERE id=?",
                accountId);
        boolean current = "DEVICE_CODE".equals(live.get("auth_type"))
                && "HTTP_BEARER".equals(live.get("site_adapter_type"))
                && "VALID".equals(live.get("session_health"))
                && Boolean.TRUE.equals(live.get("token_live"))
                && Long.toString(frozen.credentialVersion())
                        .equals(live.get("credential_version").toString())
                && text(frozen.snapshot(), "expectedSubject").equals(live.get("expected_subject"));
        if (!current) throw new CheckinCredentialFailure();
    }

    private JobResult alreadyDone(Frozen frozen, String subject) {
        return new JobResult(
                Outcome.ALREADY_DONE,
                "ALREADY_DONE",
                null,
                null,
                Map.of(),
                Map.of(
                        "siteId",
                        text(frozen.snapshot(), "siteId"),
                        "accountId",
                        text(frozen.snapshot(), "accountId"),
                        "businessDate",
                        text(frozen.snapshot(), "businessDate"),
                        "subject",
                        subject));
    }

    private JobResult success(Frozen frozen, String subject, String operationId) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("siteId", text(frozen.snapshot(), "siteId"));
        evidence.put("accountId", text(frozen.snapshot(), "accountId"));
        evidence.put("businessDate", text(frozen.snapshot(), "businessDate"));
        evidence.put("subject", subject);
        if (operationId != null) evidence.put("operationId", operationId);
        return new JobResult(Outcome.SUCCESS, "CHECKIN_CONFIRMED", null, null, Map.of(), evidence);
    }

    private static JobResult blocked(String code) {
        return new JobResult(Outcome.BLOCKED, code, "CONFIGURATION", null, Map.of(), Map.of());
    }

    private static String text(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (value == null || value.toString().isBlank()) throw new CheckinHttpTransport.Failure("SNAPSHOT_INVALID");
        return value.toString();
    }

    private static String string(JsonNode node, tools.jackson.core.JsonPointer pointer) {
        JsonNode value = node.at(pointer);
        if (!value.isString() || value.asString().isBlank()) throw new CheckinHttpTransport.Failure("IDENTITY_INVALID");
        return value.asString();
    }

    private static boolean contentType(CheckinHttpTransport.Response response, String expected) {
        return response.values("Content-Type").stream()
                .anyMatch(value -> value.toLowerCase(java.util.Locale.ROOT)
                        .split(";", 2)[0]
                        .strip()
                        .equals(expected));
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private LocalDateTime dbNow() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
    }

    /**
     * Journal writes are fenced: only PREPARED/SENT/UNKNOWN rows move forward. A late confirm from a
     * stale attempt or reconciliation can never overwrite or resurrect a terminal
     * CONFIRMED_SUCCESS/CONFIRMED_FAILURE record (design 11.6 state contract).
     */
    private void updateOperation(String operationId, String state, String evidenceJson) {
        jdbc.update(
                "UPDATE checkin_operation SET state=?, evidence_json=?, confirmed_at=? "
                        + "WHERE operation_id=? AND state IN ('PREPARED','SENT','UNKNOWN')",
                state,
                evidenceJson,
                dbNow(),
                operationId);
    }

    private static Long proxyGroup(Map<String, Object> snapshot) {
        Object raw = snapshot.get("proxyGroupId");
        return raw == null || raw.toString().isBlank() ? null : positive(raw);
    }

    private static long sessionGeneration(Map<String, Object> snapshot) {
        Object raw = snapshot.get("sessionGeneration");
        return raw == null || raw.toString().isBlank() ? 0L : Long.parseLong(raw.toString());
    }

    /** No usable proxy node right now; a resource shortage, never a credential gate failure. */
    private static final class ProxyPoolEmpty extends RuntimeException {}

    /** The frozen route no longer matches live ownership; a gate failure, never pool exhaustion. */
    private static final class ProxyGateMismatch extends RuntimeException {}

    /** Isolates the route of an effect that reached the network but cannot be confirmed. */
    private void quarantineUnknown(Frozen frozen) {
        proxies.quarantine(frozen.route());
        JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.quarantine", "reason", "unknown"));
    }

    private static long positive(Object raw) {
        long value = Long.parseLong(String.valueOf(raw));
        if (value <= 0) throw new IllegalArgumentException("Invalid accountId");
        return value;
    }

    private record Frozen(
            Map<String, Object> snapshot,
            CheckinWorkflow.Compiled workflow,
            Set<String> origins,
            String cookieOrigin,
            CheckinCookieJar cookies,
            String accessToken,
            long credentialVersion,
            String expectedSubject,
            Long proxyGroupId,
            long sessionGeneration,
            ProxyRoute route) {
        URI originUri() {
            return URI.create(cookieOrigin);
        }
    }

    private record TodayResult(String subject, String date, boolean done) {}

    private final class RunState {
        private final Frozen frozen;
        private final JobContext context;
        private final Map<String, CheckinWorkflowValues.Value> variables;
        private String lastOperationId;
        private String branchTarget;

        RunState(Frozen frozen, JobContext context, Map<String, CheckinWorkflowValues.Value> variables) {
            this.frozen = frozen;
            this.context = context;
            this.variables = variables;
        }

        void step(CheckinWorkflow.Step step) {
            switch (step.type()) {
                case REQUEST, NAVIGATE -> request(step);
                case EXTRACT -> extract(step);
                case SET_VARIABLE -> set(step);
                case ASSERT -> assertion(step);
                case BRANCH -> branch(step);
                case WAIT_FOR -> waitFor(step);
                case CLEAR_SITE_SESSION -> frozen.cookies().clearOrigin(URI.create(frozen.cookieOrigin()));
            }
            context.log(
                    "CHECKIN_STEP_COMPLETED",
                    "INFO",
                    Map.of("stepId", step.id(), "type", step.type().name()));
        }

        String lastOperationId() {
            return lastOperationId;
        }

        String branchTarget() {
            return branchTarget;
        }

        void clearBranch() {
            branchTarget = null;
        }

        private void request(CheckinWorkflow.Step step) {
            JsonNode definition = step.parameters();
            String method = step.type() == CheckinWorkflow.Type.NAVIGATE
                    ? "GET"
                    : definition.path("method").asString("GET");
            String path = CheckinWorkflowValues.interpolate(
                    definition.path("url").asString(), variables, CheckinWorkflowValues.Sink.URL);
            URI relative = CheckinWorkflow.relative(path, "step.url");
            URI target = frozen.originUri().resolve(relative);
            Map<String, String> headers = new LinkedHashMap<>();
            JsonNode headerNode = definition.path("headers");
            if (frozen.accessToken() != null) {
                headers.put("Authorization", "Bearer " + frozen.accessToken());
            }
            for (var header : headerNode.properties()) {
                CheckinWorkflowValues.Sink sink = "authorization".equalsIgnoreCase(header.getKey())
                        ? CheckinWorkflowValues.Sink.AUTHORIZATION_HEADER
                        : CheckinWorkflowValues.Sink.HEADER;
                headers.put(
                        header.getKey(),
                        CheckinWorkflowValues.interpolate(header.getValue().asString(), variables, sink));
            }
            if (frozen.accessToken() != null) {
                headers.put("Authorization", "Bearer " + frozen.accessToken());
            }
            byte[] body = new byte[0];
            if (definition.has("body")) {
                body = renderBody(
                        definition.path("body"), definition.path("bodyMode").asString(), variables);
            }
            boolean mutates = step.effect() != EffectKind.READ_ONLY;
            AtomicBoolean sent = new AtomicBoolean();
            EffectHandle handle = null;
            String hash = sha256(
                    method + "\n" + target.toASCIIString() + "\n" + sha256(new String(body, StandardCharsets.UTF_8)));
            if (mutates) {
                String accountId = text(frozen.snapshot(), "accountId");
                String siteId = text(frozen.snapshot(), "siteId");
                Map<String, Object> reference = Map.of(
                        "operationId",
                        "pending",
                        "accountId",
                        accountId,
                        "siteId",
                        siteId,
                        "businessDate",
                        text(frozen.snapshot(), "businessDate"),
                        "requestHash",
                        hash);
                handle = context.prepareEffect(step.id(), step.effect(), reference, prepared -> {
                    CheckinOperation operation = new CheckinOperation();
                    operation.setOperationId(prepared.effectId());
                    operation.setExecutionId(context.executionId());
                    operation.setExecutionRef(Long.toString(context.executionId()));
                    operation.setAttemptNo(1);
                    operation.setSiteId(Long.parseLong(siteId));
                    operation.setAccountId(Long.parseLong(accountId));
                    operation.setCredentialVersion(frozen.credentialVersion());
                    operation.setBusinessDate(LocalDate.parse(text(frozen.snapshot(), "businessDate")));
                    operation.setStepId(step.id());
                    operation.setEffectType(step.effect().name());
                    operation.setState("PREPARED");
                    operation.setRequestHash(hash);
                    operation.setProxyLeaseId(frozen.route().leaseId());
                    operation.setEvidenceJson("{}");
                    operation.setCreateTime(dbNow());
                    if (operations.insert(operation) != 1 || operation.getId() == null) {
                        throw new IllegalStateException("Operation journal insert failed");
                    }
                });
                lastOperationId = handle.effectId();
            }
            JobContext.EffectHandle effectHandle = handle;
            // Writes fence with the kernel ownership gate; read-only steps use the rate-budgeted read gate.
            // Both re-verify credential currency at every network step (lead ruling 2026-11-20).
            Runnable beforeNetwork = mutates
                    ? () -> {
                        context.checkActive();
                        assertBearerCurrent(frozen);
                    }
                    : () -> {
                        context.beforeRead();
                        assertBearerCurrent(frozen);
                    };
            CheckinHttpTransport.Response response;
            try {
                response = transport.send(
                        frozen.origins(),
                        target,
                        method,
                        headers,
                        body,
                        frozen.cookies(),
                        context.deadline(),
                        () -> {
                            assertBearerCurrent(frozen);
                            if (mutates && sent.compareAndSet(false, true)) {
                                context.markEffectSent(
                                        effectHandle,
                                        () -> jdbc.update(
                                                "UPDATE checkin_operation SET state='SENT',sent_at=? WHERE operation_id=? AND state='PREPARED'",
                                                dbNow(),
                                                effectHandle.effectId()));
                            } else if (!mutates) {
                                context.beforeRead();
                            }
                        },
                        mutates,
                        frozen.route(),
                        !mutates,
                        beforeNetwork);
            } catch (RuntimeException failure) {
                if (mutates && sent.get()) {
                    context.confirmEffect(
                            effectHandle,
                            EffectOutcome.UNKNOWN,
                            Map.of("transport", "UNKNOWN"),
                            () -> updateOperation(effectHandle.effectId(), "UNKNOWN", "{\"transport\":\"UNKNOWN\"}"));
                    quarantineUnknown(frozen);
                    throw new StepFailure("EFFECT_UNKNOWN", true);
                }
                if (mutates && !sent.get()) {
                    context.confirmEffect(
                            effectHandle,
                            EffectOutcome.CONFIRMED_FAILURE,
                            Map.of("transport", "NOT_SENT"),
                            () -> updateOperation(
                                    effectHandle.effectId(), "CONFIRMED_FAILURE", "{\"transport\":\"NOT_SENT\"}"));
                }
                throw failure;
            }
            if (mutates) {
                JsonNode result;
                try {
                    result = CheckinWorkflow.JSON.readTree(response.body());
                } catch (RuntimeException invalidJson) {
                    context.confirmEffect(
                            effectHandle,
                            EffectOutcome.UNKNOWN,
                            Map.of("httpStatus", response.status(), "evidence", "INVALID_RESPONSE"),
                            () -> updateOperation(
                                    effectHandle.effectId(),
                                    "UNKNOWN",
                                    "{\"httpStatus\":" + response.status() + ",\"evidence\":\"INVALID_RESPONSE\"}"));
                    quarantineUnknown(frozen);
                    throw new StepFailure("EFFECT_RESULT_UNPARSEABLE", true);
                }
                JsonNode value = result.at(tools.jackson.core.JsonPointer.compile(
                        definition.path("resultPointer").asString()));
                int expectedStatus = definition.path("expectedStatus").asInt(-1);
                boolean statusConfirmed = expectedStatus < 0
                        ? response.status() >= 200 && response.status() < 300
                        : response.status() == expectedStatus;
                boolean confirmed = statusConfirmed && jsonEquivalent(value, definition.path("resultValue"));
                EffectOutcome outcome = confirmed
                        ? EffectOutcome.CONFIRMED_SUCCESS
                        : response.status() >= 500 || response.status() >= 300
                                ? EffectOutcome.UNKNOWN
                                : EffectOutcome.CONFIRMED_FAILURE;
                String state = outcome == EffectOutcome.CONFIRMED_SUCCESS
                        ? "CONFIRMED_SUCCESS"
                        : outcome == EffectOutcome.CONFIRMED_FAILURE ? "CONFIRMED_FAILURE" : "UNKNOWN";
                context.confirmEffect(
                        effectHandle,
                        outcome,
                        Map.of("httpStatus", response.status(), "requestHash", hash),
                        () -> updateOperation(
                                effectHandle.effectId(),
                                state,
                                "{\"httpStatus\":" + response.status() + ",\"requestHash\":\"" + hash + "\"}"));
                if (outcome == EffectOutcome.UNKNOWN) {
                    quarantineUnknown(frozen);
                }
                if (outcome != EffectOutcome.CONFIRMED_SUCCESS) {
                    throw new StepFailure(
                            outcome == EffectOutcome.UNKNOWN ? "EFFECT_UNKNOWN" : "ACTION_REJECTED",
                            outcome == EffectOutcome.UNKNOWN);
                }
            } else {
                int expected = definition.path("expectedStatus").asInt(200);
                if (response.status() != expected && (response.status() < 200 || response.status() >= 300)) {
                    throw new StepFailure("READ_REQUEST_FAILED", false);
                }
                lastResponse = response;
            }
        }

        private CheckinHttpTransport.Response lastResponse;

        private void extract(CheckinWorkflow.Step step) {
            JsonNode definition = step.parameters();
            String source = definition.has("sourceVariable")
                    ? variables
                            .get(definition.path("sourceVariable").asString())
                            .content()
                    : lastResponse == null ? "" : new String(lastResponse.body(), StandardCharsets.UTF_8);
            boolean sensitive = definition.path("sensitive").asBoolean(false);
            String extractor = definition.path("extractor").asString();
            CheckinWorkflowValues.Value value = switch (extractor) {
                case "JSON_POINTER" ->
                    CheckinWorkflowValues.json(
                            CheckinWorkflow.JSON.readTree(source),
                            tools.jackson.core.JsonPointer.compile(
                                    definition.path("pointer").asString()),
                            sensitive);
                case "REGEX" ->
                    CheckinWorkflowValues.regex(
                            source,
                            definition.path("pattern").asString(),
                            definition.path("captureGroup").asInt(),
                            sensitive);
                case "HTML_CSS" ->
                    CheckinWorkflowValues.html(
                            source,
                            definition.path("selector").asString(),
                            definition.has("attribute")
                                    ? definition.path("attribute").asString()
                                    : null,
                            sensitive);
                default -> throw new StepFailure("UNSUPPORTED_EXTRACTOR", false);
            };
            put(definition.path("variable").asString(), value);
        }

        private void set(CheckinWorkflow.Step step) {
            JsonNode definition = step.parameters();
            put(
                    definition.path("variable").asString(),
                    new CheckinWorkflowValues.Value(
                            definition.path("value").isString()
                                    ? definition.path("value").asString()
                                    : definition.path("value").toString(),
                            definition.path("sensitive").asBoolean(false)));
        }

        private void assertion(CheckinWorkflow.Step step) {
            JsonNode definition = step.parameters();
            CheckinWorkflowValues.Value actual =
                    variables.get(definition.path("variable").asString());
            String operator = definition.path("operator").asString();
            if ("EXISTS".equals(operator)
                    ? actual == null
                    : actual == null
                            || !jsonEquivalent(
                                    CheckinWorkflow.JSON.readTree(actual.content()), definition.path("value"))) {
                throw new StepFailure("ASSERTION_FAILED", false);
            }
            if ("NOT_EQUALS".equals(operator)
                    && actual != null
                    && jsonEquivalent(CheckinWorkflow.JSON.readTree(actual.content()), definition.path("value"))) {
                throw new StepFailure("ASSERTION_FAILED", false);
            }
        }

        private void branch(CheckinWorkflow.Step step) {
            JsonNode definition = step.parameters();
            CheckinWorkflowValues.Value actual =
                    variables.get(definition.path("variable").asString());
            boolean condition = "EXISTS".equals(definition.path("operator").asString())
                    ? actual != null
                    : actual != null
                            && jsonEquivalent(
                                    CheckinWorkflow.JSON.readTree(actual.content()), definition.path("value"));
            if ("NOT_EQUALS".equals(definition.path("operator").asString())) condition = !condition;
            branchTarget = definition.path(condition ? "ifTrue" : "ifFalse").asString();
        }

        private void waitFor(CheckinWorkflow.Step step) {
            long remaining = Duration.between(Instant.now(), context.deadline()).toMillis();
            long wait = Math.min(step.parameters().path("delayMs").asLong(), remaining);
            if (wait <= 0) throw new StepFailure("EXECUTION_DEADLINE", false);
            try {
                Thread.sleep(wait);
                context.checkActive();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new StepFailure("EXECUTION_INTERRUPTED", false);
            }
        }

        private void put(String name, CheckinWorkflowValues.Value value) {
            if (!variables.containsKey(name) && variables.size() >= 128) throw new StepFailure("VARIABLE_LIMIT", false);
            variables.put(name, value);
            int total = variables.values().stream()
                    .mapToInt(entry -> entry.content().length())
                    .sum();
            if (total > MAX_VARIABLES) throw new StepFailure("VARIABLE_LIMIT", false);
        }

        private byte[] renderBody(JsonNode body, String mode, Map<String, CheckinWorkflowValues.Value> values) {
            if ("FORM".equals(mode)) {
                List<String> fields = new ArrayList<>();
                body.properties().forEach(entry -> {
                    String key = java.net.URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8);
                    String value = CheckinWorkflowValues.interpolate(
                            entry.getValue().asString(), values, CheckinWorkflowValues.Sink.BODY);
                    fields.add(key + "=" + java.net.URLEncoder.encode(value, StandardCharsets.UTF_8));
                });
                return String.join("&", fields).getBytes(StandardCharsets.UTF_8);
            }
            ObjectNode rendered = (ObjectNode) body.deepCopy();
            for (var entry : rendered.properties()) {
                if (entry.getValue().isString()) {
                    rendered.put(
                            entry.getKey(),
                            CheckinWorkflowValues.interpolate(
                                    entry.getValue().asString(), values, CheckinWorkflowValues.Sink.BODY));
                }
            }
            return CheckinWorkflow.JSON.writeValueAsString(rendered).getBytes(StandardCharsets.UTF_8);
        }
    }

    private static boolean jsonEquivalent(JsonNode actual, JsonNode expected) {
        return !actual.isMissingNode() && actual.equals(expected);
    }

    private static final class CheckinCredentialFailure extends RuntimeException {}

    private static final class StepFailure extends RuntimeException {
        private final String code;
        private final boolean unknown;

        StepFailure(String code, boolean unknown) {
            super(code);
            this.code = code;
            this.unknown = unknown;
        }

        String code() {
            return code;
        }

        boolean unknown() {
            return unknown;
        }
    }
}
