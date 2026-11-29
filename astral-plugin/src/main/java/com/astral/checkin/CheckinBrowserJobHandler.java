package com.astral.checkin;

import com.astral.checkin.browser.CheckinBrowserCredentials;
import com.astral.checkin.browser.CheckinBrowserLedger;
import com.astral.checkin.browser.CheckinBrowserRequestValues;
import com.astral.checkin.browser.CheckinBrowserSession;
import com.astral.checkin.browser.ManagedCheckinChrome;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobContext.EffectHandle;
import com.astral.job.api.JobContext.EffectKind;
import com.astral.job.api.JobContext.EffectOutcome;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobResult;
import com.astral.job.api.JobResult.Outcome;
import com.astral.job.artifact.JobArtifactService;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Browser-only execution: no protocol fallback for clicks, and no effect can be replayed during reconciliation. */
@Component
public final class CheckinBrowserJobHandler implements JobHandler {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ManagedCheckinChrome chrome;
    private final CheckinBrowserCredentials credentials;
    private final CheckinBrowserLedger ledger;
    private final CheckinProxyService proxies;
    private final ObjectProvider<JobArtifactService> artifacts;

    public CheckinBrowserJobHandler(
            ManagedCheckinChrome chrome,
            CheckinBrowserCredentials credentials,
            CheckinBrowserLedger ledger,
            CheckinProxyService proxies,
            ObjectProvider<JobArtifactService> artifacts) {
        this.chrome = chrome;
        this.credentials = credentials;
        this.ledger = ledger;
        this.proxies = proxies;
        this.artifacts = artifacts;
    }

    @Override
    public String type() {
        return "CHECKIN_BROWSER";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.BROWSER, Capability.READ_ONLY, Capability.IDEMPOTENT, Capability.RECONCILABLE);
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
    public void validate(Map<String, Object> parameters) {
        if (parameters == null
                || !parameters.keySet().stream()
                        .allMatch(Set.of("accountId", "workflowSelection", "workflowVersionId")::contains)
                || !parameters.getOrDefault("accountId", "").toString().matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("BROWSER_PARAMETERS_INVALID");
        String selection =
                parameters.getOrDefault("workflowSelection", "FOLLOW_PUBLISHED").toString();
        if (!Set.of("PINNED", "FOLLOW_PUBLISHED").contains(selection)
                || "PINNED".equals(selection)
                        && !parameters
                                .getOrDefault("workflowVersionId", "")
                                .toString()
                                .matches("[1-9][0-9]{0,18}")
                || !"PINNED".equals(selection) && parameters.containsKey("workflowVersionId"))
            throw new IllegalArgumentException("BROWSER_WORKFLOW_SELECTION_INVALID");
    }

    @Override
    public JobResult execute(JobContext context) {
        if (!context.pendingEffects().isEmpty()) return result(Outcome.UNKNOWN, "BROWSER_PENDING_EFFECT");
        return run(context, false);
    }

    @Override
    public JobResult reconcile(JobContext context) {
        if (context.pendingEffects().isEmpty()) return result(Outcome.BLOCKED, "BROWSER_NO_PENDING_EFFECT");
        return run(context, true);
    }

    @Override
    public void persistResult(JobContext context, JobResult result) {
        ledger.persistResult(context, result);
        if (result.outcome() == Outcome.SUCCESS || result.outcome() == Outcome.ALREADY_DONE)
            credentials.activate(context);
    }

    private JobResult run(JobContext context, boolean verification) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("BROWSER_IO_IN_TRANSACTION");
        ProxyRoute route = null;
        CheckinBrowserSession browser = null;
        boolean stopped = false;
        JobResult result = null;
        try {
            context.checkActive();
            String document = text(context, "workflowContent");
            if (!CheckinBrowserLedger.hash(document).equals(text(context, "contentHash")))
                return result(Outcome.BLOCKED, "BROWSER_WORKFLOW_HASH_MISMATCH");
            CheckinBrowserWorkflow.Compiled workflow = CheckinBrowserWorkflow.compile(
                    JSON.readTree(document), text(context, "executorType"), text(context, "templateType"));
            if (verification && workflow.completion() != null)
                return result(Outcome.UNKNOWN, "BROWSER_RESPONSE_RECEIPT_UNAVAILABLE");
            Set<String> origins = ((List<?>) context.snapshot().get("allowedOrigins"))
                    .stream().map(Object::toString).collect(java.util.stream.Collectors.toUnmodifiableSet());
            CheckinBrowserCredentials.Session session = credentials.load(context, origins);
            Long group = context.snapshot().get("proxyGroupId") == null
                            || context.snapshot().get("proxyGroupId").toString().isBlank()
                    ? null
                    : Long.valueOf(context.snapshot().get("proxyGroupId").toString());
            if (!java.util.Objects.equals(session.proxyGroupId, group))
                return result(Outcome.BLOCKED, "BROWSER_PROXY_CONFIGURATION_CHANGED");
            route = proxies.acquire(session.accountId, group, context.executionId(), null, session.sessionGeneration);
            ProxyRoute pinnedRoute = route;
            Runnable fence = () -> {
                context.checkActive();
                credentials.fence(session);
                proxies.fence(pinnedRoute, verification);
            };
            proxies.markUsed(route, verification);
            browser = chrome.open(session.accountId, origins, route, context.deadline(), fence, session.userAgent);
            try (JobContext.Scope scope = context.manage(browser)) {
                try {
                    browser.beforeRequest(context::beforeRead);
                    browser.install(session.cookies, session.storage);
                    String subject = identity(browser, workflow.identity(), context);
                    if (!text(context, "expectedSubject").equals(subject))
                        return result(
                                verification ? Outcome.UNKNOWN : Outcome.AUTH_REQUIRED, "BROWSER_IDENTITY_MISMATCH");
                    if (workflow.completion() != null) {
                        Map<String, Object> previous = ledger.confirmedDailyReceipt(context);
                        if (!previous.isEmpty()) {
                            result = new JobResult(
                                    Outcome.ALREADY_DONE, "BROWSER_CONFIRMED_RECEIPT", null, null, Map.of(), previous);
                        } else {
                            Execution execution = new Execution(browser, workflow, context, session, route);
                            execution.steps();
                            if (execution.responseDate == null
                                    || !subject.equals(identity(browser, workflow.identity(), context)))
                                return result(Outcome.UNKNOWN, "BROWSER_RESPONSE_IDENTITY_UNCONFIRMED");
                            Map<String, Object> evidence = new LinkedHashMap<>();
                            evidence.put("source", "browser-response");
                            evidence.put("subject", subject);
                            evidence.put("businessDate", text(context, "businessDate"));
                            evidence.put("responseDate", execution.responseDate.toString());
                            evidence.put("workflowVersionId", text(context, "workflowVersionId"));
                            evidence.put("contentHash", text(context, "contentHash"));
                            evidence.put("operationId", execution.lastOperation);
                            for (EffectHandle handle : execution.handles)
                                ledger.confirm(context, handle, EffectOutcome.CONFIRMED_SUCCESS, evidence);
                            result = new JobResult(
                                    Outcome.SUCCESS,
                                    "BROWSER_RESPONSE_VERIFIED",
                                    null,
                                    null,
                                    Map.of(),
                                    Map.copyOf(evidence));
                        }
                    } else {
                        Proof before = today(browser, workflow.today(), context);
                        if (!matches(context, before))
                            return result(
                                    verification ? Outcome.UNKNOWN : Outcome.BLOCKED, "BROWSER_REMOTE_DATE_MISMATCH");
                        if (verification) {
                            if (!before.done()) return result(Outcome.UNKNOWN, "BROWSER_REMOTE_EFFECT_UNCONFIRMED");
                            Map<String, Object> evidence = evidence(context, before, null);
                            for (var pending : context.pendingEffects())
                                ledger.confirm(context, pending.handle(), EffectOutcome.CONFIRMED_SUCCESS, evidence);
                            result = new JobResult(
                                    Outcome.SUCCESS, "BROWSER_RECONCILED", null, null, Map.of(), evidence);
                        } else if (before.done()) {
                            result = new JobResult(
                                    Outcome.ALREADY_DONE,
                                    "BROWSER_ALREADY_DONE",
                                    null,
                                    null,
                                    Map.of(),
                                    evidence(context, before, null));
                        } else {
                            browser.sensitive(false);
                            Execution execution = new Execution(browser, workflow, context, session, route);
                            execution.steps();
                            Proof after = today(browser, workflow.today(), context);
                            if (!matches(context, after) || !after.done())
                                return result(Outcome.UNKNOWN, "BROWSER_EFFECT_UNCONFIRMED");
                            Map<String, Object> evidence = evidence(context, after, execution.lastOperation);
                            for (EffectHandle handle : execution.handles)
                                ledger.confirm(context, handle, EffectOutcome.CONFIRMED_SUCCESS, evidence);
                            result = new JobResult(Outcome.SUCCESS, "BROWSER_VERIFIED", null, null, Map.of(), evidence);
                        }
                    }
                    if (result != null
                            && (result.outcome() == Outcome.SUCCESS || result.outcome() == Outcome.ALREADY_DONE)) {
                        String state = browser.storageState();
                        credentials.stage(context, session, state, origins);
                    }
                } catch (RuntimeException failure) {
                    captureFailure(context, browser);
                    throw failure;
                }
            }
            stopped = true;
            return result;
        } catch (Exception failure) {
            context.log(
                    "BROWSER_EXECUTION_ERROR",
                    "WARN",
                    browser == null
                            ? Map.of(
                                    "stage",
                                    "COMPILE_OR_STARTUP",
                                    "exceptionType",
                                    failure.getClass().getSimpleName())
                            : browser.networkDiagnostics());
            boolean pending = !context.pendingEffects().isEmpty();
            if (pending) {
                for (var effect : context.pendingEffects()) {
                    try {
                        ledger.confirm(
                                context,
                                effect.handle(),
                                EffectOutcome.UNKNOWN,
                                Map.of("source", "BROWSER", "reason", "UNCONFIRMED"));
                    } catch (RuntimeException stale) {
                        /* The host lease may already be lost; its journal remains authoritative. */
                    }
                }
                return result(Outcome.UNKNOWN, "BROWSER_EFFECT_UNKNOWN");
            }
            if (verification) return result(Outcome.UNKNOWN, "BROWSER_VERIFICATION_UNAVAILABLE");
            if (failure instanceof JobGateException gate)
                return result(
                        gate.authorizationRequired() ? Outcome.AUTH_REQUIRED : Outcome.BLOCKED, gate.reasonCode());
            return result(Outcome.RETRYABLE_FAILURE, "BROWSER_EXECUTION_FAILED");
        } finally {
            if (browser != null) {
                // This closes only the context/process created above; stop evidence is withheld on physical close
                // failure.
                browser.close();
                stopped = true;
            } else stopped = true;
            if (!verification && stopped) context.reportStopped();
            if (route != null) {
                if (!context.pendingEffects().isEmpty()) {
                    for (var effect : context.pendingEffects()) {
                        try {
                            ledger.confirm(
                                    context,
                                    effect.handle(),
                                    EffectOutcome.UNKNOWN,
                                    Map.of("source", "BROWSER", "reason", "UNCONFIRMED"));
                        } catch (RuntimeException stale) {
                            /* Preserve the durable host journal after lease loss. */
                        }
                    }
                    proxies.quarantine(route);
                } else if (stopped) proxies.release(route);
            }
        }
    }

    private void captureFailure(JobContext context, CheckinBrowserSession browser) {
        try {
            byte[] image = browser.failureScreenshot();
            if (image != null) {
                var artifact = artifacts
                        .getObject()
                        .create(context, "browser-failure-" + context.attemptId(), "image/png", image);
                context.log("BROWSER_FAILURE_ARTIFACT", "WARN", Map.of("artifactId", artifact.artifactId()));
            }
        } catch (RuntimeException unavailable) {
            context.log("BROWSER_SCREENSHOT_UNAVAILABLE", "WARN", Map.of("reason", "PRIVATE_STORE_OR_AUTH_PAGE"));
        }
    }

    private String identity(CheckinBrowserSession browser, CheckinBrowserWorkflow.Probe probe, JobContext context) {
        return browser.identity(text(context, "baseUrl"), probe);
    }

    private Proof today(CheckinBrowserSession browser, CheckinBrowserWorkflow.Probe probe, JobContext context) {
        browser.allowWrites(false);
        browser.navigate(text(context, "baseUrl"), probe.path(), probe.waitUntil(), probe.timeoutMs());
        return new Proof(
                browser.read(probe.subject(), probe.timeoutMs()),
                browser.read(probe.date(), probe.timeoutMs()),
                scalar(probe.doneValue()).equals(browser.read(probe.done(), probe.timeoutMs())));
    }

    private static boolean matches(JobContext context, Proof proof) {
        return text(context, "expectedSubject").equals(proof.subject())
                && text(context, "businessDate").equals(proof.date());
    }

    private static Map<String, Object> evidence(JobContext context, Proof proof, String operation) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("source", "browser-dom");
        evidence.put("subject", proof.subject());
        evidence.put("businessDate", proof.date());
        evidence.put("workflowVersionId", text(context, "workflowVersionId"));
        evidence.put("contentHash", text(context, "contentHash"));
        if (operation != null) evidence.put("operationId", operation);
        return Map.copyOf(evidence);
    }

    private static JobResult result(Outcome outcome, String reason) {
        return new JobResult(
                outcome, reason, outcome == Outcome.UNKNOWN ? "UNKNOWN" : "BROWSER", null, Map.of(), Map.of());
    }

    private static String text(JobContext context, String key) {
        return context.snapshot().get(key).toString();
    }

    private static String scalar(JsonNode value) {
        return value.isString() ? value.asString() : value.toString();
    }

    private record Proof(String subject, String date, boolean done) {}

    private record Value(String text, boolean secret) {}

    private final class Execution {
        private final CheckinBrowserSession browser;
        private final CheckinBrowserWorkflow.Compiled workflow;
        private final JobContext context;
        private final CheckinBrowserCredentials.Session credentials;
        private final ProxyRoute route;
        private final Map<String, Value> variables = new LinkedHashMap<>();
        private final List<EffectHandle> handles = new ArrayList<>();
        private String lastOperation;
        private Instant responseDate;

        private Execution(
                CheckinBrowserSession browser,
                CheckinBrowserWorkflow.Compiled workflow,
                JobContext context,
                CheckinBrowserCredentials.Session credentials,
                ProxyRoute route) {
            this.browser = browser;
            this.workflow = workflow;
            this.context = context;
            this.credentials = credentials;
            this.route = route;
            variables.put("subject", new Value(text(context, "expectedSubject"), false));
            variables.put("businessDate", new Value(text(context, "businessDate"), false));
            credentials.secrets.forEach((key, value) -> {
                if (!Set.of("subject", "businessDate", "accessToken").contains(key))
                    variables.put(key, new Value(value, true));
            });
        }

        private void steps() {
            int visits = 0;
            for (int index = 0; index < workflow.steps().size(); index++) {
                if (++visits > CheckinBrowserWorkflow.MAX_VISITS)
                    throw new IllegalStateException("BROWSER_VISIT_LIMIT");
                CheckinBrowserWorkflow.Step step = workflow.steps().get(index);
                boolean mutates = step.effect() != EffectKind.READ_ONLY;
                EffectHandle handle = null;
                try {
                    context.checkActive();
                    if (mutates) {
                        handle = ledger.prepare(context, step, credentials.credentialVersion, route.leaseId());
                        ledger.sent(context, handle);
                        handles.add(handle);
                        lastOperation = handle.effectId();
                    }
                    if (Set.of("LOGIN", "LOGOUT").contains(java.util.Objects.toString(step.role(), "")))
                        browser.sensitive(true);
                    browser.allowWrites(mutates);
                    if (step.action() instanceof CheckinBrowserWorkflow.Navigate action)
                        browser.navigate(
                                text(context, "baseUrl"),
                                render(action.path(), true),
                                action.waitUntil(),
                                step.timeoutMs());
                    else if (step.action() instanceof CheckinBrowserWorkflow.Click action) {
                        browser.click(action.selector(), step.timeoutMs());
                        if (action.waitForSelector() != null)
                            browser.waitFor(action.waitForSelector(), action.waitState(), null, step.timeoutMs());
                        if (action.expectedPath() != null)
                            browser.expectedPath(
                                    text(context, "baseUrl"), render(action.expectedPath(), true), step.timeoutMs());
                    } else if (step.action() instanceof CheckinBrowserWorkflow.Fill action) {
                        String value =
                                action.secretRef() == null ? render(action.value(), false) : secret(action.secretRef());
                        if (action.secretRef() != null) browser.sensitive(true);
                        browser.fill(action.selector(), value, step.timeoutMs());
                    } else if (step.action() instanceof CheckinBrowserWorkflow.WaitFor action)
                        browser.waitFor(
                                action.selector(),
                                action.state(),
                                action.text() == null ? null : render(action.text(), false),
                                step.timeoutMs());
                    else if (step.action() instanceof CheckinBrowserWorkflow.Extract action)
                        variables.put(
                                action.variable(),
                                new Value(browser.read(action.source(), step.timeoutMs()), action.sensitive()));
                    else if (step.action() instanceof CheckinBrowserWorkflow.SetVariable action)
                        variables.put(action.variable(), new Value(scalar(action.value()), action.sensitive()));
                    else if (step.action() instanceof CheckinBrowserWorkflow.Condition action) {
                        Value value = variables.get(action.variable());
                        boolean equals = value != null
                                && action.value() != null
                                && value.text().equals(scalar(action.value()));
                        boolean matches = switch (action.operator()) {
                            case EXISTS -> value != null;
                            case EQUALS -> equals;
                            case NOT_EQUALS -> !equals;
                        };
                        if (step.type() == CheckinBrowserWorkflow.Type.ASSERT && !matches)
                            throw new IllegalStateException("BROWSER_ASSERT_FAILED");
                        if (step.type() == CheckinBrowserWorkflow.Type.BRANCH)
                            index = workflow.ids().get(matches ? action.thenStep() : action.elseStep()) - 1;
                    } else if (step.action() instanceof CheckinBrowserWorkflow.ClearSession action)
                        browser.clear(action.origin());
                    else if (step.action() instanceof CheckinBrowserWorkflow.Request action) {
                        Map<String, String> headers = new LinkedHashMap<>();
                        java.util.function.Function<String, String> values = key ->
                                variables.containsKey(key) ? variables.get(key).text() : null;
                        action.headers()
                                .forEach((key, value) ->
                                        headers.put(key, CheckinBrowserRequestValues.header(value, values)));
                        String body = CheckinBrowserRequestValues.body(action.body(), headers, values);
                        int status;
                        if (workflow.completion() != null) {
                            Instant sent = Instant.now();
                            var response = browser.protocolResponse(
                                    text(context, "baseUrl"),
                                    render(action.path(), true),
                                    action.method(),
                                    headers,
                                    body,
                                    step.timeoutMs());
                            responseDate = response.confirm(
                                    workflow.completion(),
                                    Instant.parse(text(context, "businessStartAt")),
                                    Instant.parse(text(context, "businessEndAt")),
                                    sent,
                                    Instant.now());
                            status = response.status();
                        } else {
                            status = browser.protocolRequest(
                                    text(context, "baseUrl"),
                                    render(action.path(), true),
                                    action.method(),
                                    headers,
                                    body,
                                    step.timeoutMs());
                        }
                        if (!action.expectedStatuses().contains(status))
                            throw new IllegalStateException("BROWSER_PROTOCOL_STATUS");
                    } else if (step.action() instanceof CheckinBrowserWorkflow.Verify) {
                        Proof proof = today(browser, workflow.today(), context);
                        if (!matches(context, proof) || !proof.done())
                            throw new IllegalStateException("BROWSER_VERIFY_FAILED");
                    }
                    if (variables.values().stream()
                                    .mapToInt(value -> value.text().getBytes(StandardCharsets.UTF_8).length)
                                    .sum()
                            > CheckinBrowserWorkflow.MAX_VARIABLE_BYTES)
                        throw new IllegalStateException("BROWSER_VARIABLE_LIMIT");
                    context.log(
                            "BROWSER_STEP_COMPLETED",
                            "INFO",
                            Map.of("stepId", step.id(), "type", step.type().name()));
                } catch (RuntimeException failure) {
                    if (handle != null || !step.continueOnFailure()) throw failure;
                    context.log("BROWSER_STEP_FAILED", "WARN", Map.of("stepId", step.id()));
                } finally {
                    browser.allowWrites(false);
                }
            }
        }

        private String secret(String name) {
            Value value = variables.get(name);
            if (value == null || !value.secret()) throw new IllegalArgumentException("BROWSER_SECRET_UNAVAILABLE");
            return value.text();
        }

        private String render(String template, boolean url) {
            StringBuilder rendered = new StringBuilder();
            int position = 0;
            while (position < template.length()) {
                int opening = template.indexOf("${", position);
                if (opening < 0) {
                    rendered.append(template, position, template.length());
                    break;
                }
                rendered.append(template, position, opening);
                int closing = template.indexOf('}', opening + 2);
                if (closing < 0) throw new IllegalArgumentException("BROWSER_TEMPLATE_INVALID");
                Value value = variables.get(template.substring(opening + 2, closing));
                if (value == null || url && value.secret())
                    throw new IllegalArgumentException("BROWSER_VARIABLE_UNAVAILABLE");
                rendered.append(
                        url
                                ? URLEncoder.encode(value.text(), StandardCharsets.UTF_8)
                                        .replace("+", "%20")
                                : value.text());
                position = closing + 1;
            }
            return rendered.toString();
        }
    }
}
