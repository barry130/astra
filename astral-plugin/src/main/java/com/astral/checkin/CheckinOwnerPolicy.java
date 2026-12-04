package com.astral.checkin;

import com.astral.auth.security.PermissionChecker;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.common.exception.BusinessException;
import com.astral.job.api.JobCircuitScope;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.plugin.api.PluginRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

/** Account-owned task authorization and execution snapshot boundary. */
@Component
final class CheckinOwnerPolicy implements JobOwnerPolicy {
    private static final String ACCOUNT_VIEW = "admin:checkin:account:view";
    private static final String ACCOUNT_EDIT = "admin:checkin:account:edit";
    private static final String RUN_EXECUTE = "admin:checkin:run:execute";
    private static final String RUN_RECONCILE = "admin:checkin:run:reconcile";

    private final JdbcTemplate jdbc;
    private final PluginRegistry plugins;
    private final JobHandlerRegistry handlers;
    private final PermissionChecker permissions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.astral.dao.mapper.JobAuditEventMapper> browserAudits;

    CheckinOwnerPolicy(
            JdbcTemplate jdbc, PluginRegistry plugins, JobHandlerRegistry handlers, PermissionChecker permissions) {
        this.jdbc = jdbc;
        this.plugins = plugins;
        this.handlers = handlers;
        this.permissions = permissions;
    }

    @Override
    public String namespace() {
        return CheckinPlugin.ID;
    }

    @Override
    public boolean isAvailable() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            return false;
        }
        try {
            handlers.require("CHECKIN");
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    @Override
    public void authorize(String action, long definitionId) {
        switch (action) {
            case "CREATE" -> permissions.require(ACCOUNT_EDIT);
            case "VIEW" -> permissions.require(ACCOUNT_VIEW);
            case "EDIT" -> permissions.require(ACCOUNT_EDIT);
            case "CREDENTIAL" -> permissions.require("admin:checkin:credential:edit");
            case "EXECUTE" -> permissions.require(RUN_EXECUTE);
            case "CANCEL" -> permissions.require(RUN_EXECUTE);
            case "RECONCILE" -> permissions.require(RUN_RECONCILE);
            default -> throw new BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
        }
    }

    @Override
    public JobCircuitScope circuitScope(JobContext context) {
        long siteId = number(context.snapshot(), "siteId");
        long accountId = number(context.snapshot(), "accountId");
        CheckinAccount account = account(accountId, false);
        if (!Objects.equals(account.getSiteId(), siteId)
                || !Objects.equals(account.getJobDefinitionId(), context.definitionId()))
            throw new BusinessException("JOB_OWNER_MISMATCH");
        return JobCircuitScope.definition(namespace(), context.definitionId());
    }

    @Override
    public void authorizeCircuit(String action, JobCircuitScope scope) {
        if (!namespace().equals(scope.ownerNamespace())) throw new BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
        if (scope.kind() == JobCircuitScope.Kind.DEFINITION) {
            List<Long> accounts = jdbc.queryForList(
                    "SELECT id FROM checkin_account WHERE job_definition_id=?", Long.class, scope.definitionId());
            if (accounts.size() != 1) throw new BusinessException("JOB_OWNER_MISMATCH");
            authorize(action, scope.definitionId());
            return;
        }
        if (scope.kind() == JobCircuitScope.Kind.RESOURCE && scope.ref().matches("site:[1-9][0-9]{0,18}")) {
            site(Long.parseLong(scope.ref().substring(5)), false);
            permissions.require("VIEW".equals(action) ? "admin:checkin:site:view" : "admin:checkin:site:edit");
            return;
        }
        throw new BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
    }

    @Override
    public void lockCircuitParents(JobCircuitScope scope) {
        requireTransaction();
        if (scope.kind() == JobCircuitScope.Kind.DEFINITION) {
            List<Long> accounts = jdbc.queryForList(
                    "SELECT id FROM checkin_account WHERE job_definition_id=?", Long.class, scope.definitionId());
            if (accounts.size() != 1) throw new BusinessException("JOB_OWNER_MISMATCH");
            CheckinAccount hint = account(accounts.getFirst(), false);
            site(hint.getSiteId(), true);
            account(hint.getId(), true);
        } else if (scope.kind() == JobCircuitScope.Kind.RESOURCE && scope.ref().matches("site:[1-9][0-9]{0,18}"))
            site(Long.parseLong(scope.ref().substring(5)), true);
        else throw new BusinessException("JOB_OWNER_MISMATCH");
    }

    @Override
    public Map<String, Object> circuitPolicy(JobCircuitScope scope, JobContext context, Map<String, Object> policy) {
        if (scope.kind() == JobCircuitScope.Kind.DEFINITION)
            return JobOwnerPolicy.super.circuitPolicy(scope, context, policy);
        if (!namespace().equals(scope.ownerNamespace())
                || scope.kind() != JobCircuitScope.Kind.RESOURCE
                || !scope.ref().matches("site:[1-9][0-9]{0,18}")) throw new BusinessException("JOB_OWNER_MISMATCH");
        CheckinSite site = site(Long.parseLong(scope.ref().substring(5)), false);
        JsonNode template = CheckinWorkflow.JSON.readTree(Objects.toString(site.getDefaultJobTemplateJson(), "{}"));
        JsonNode shared = template.path("policy").path("circuit");
        if (!shared.isObject()) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return CheckinWorkflow.JSON.convertValue(
                shared, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
    }

    @Override
    public void validateParameters(Map<String, Object> parameters) {
        if (parameters == null
                || !parameters.keySet().stream().allMatch(SetHolder.ALLOWED::contains)
                || !parameters.containsKey("accountId")) {
            throw new IllegalArgumentException("Invalid checkin definition parameters");
        }
        long accountId = positive(parameters.get("accountId"), "accountId");
        String selection =
                parameters.getOrDefault("workflowSelection", "FOLLOW_PUBLISHED").toString();
        if (!List.of("FOLLOW_PUBLISHED", "PINNED").contains(selection)) {
            throw new IllegalArgumentException("Invalid workflow selection");
        }
        if ("PINNED".equals(selection)) {
            positive(parameters.get("workflowVersionId"), "workflowVersionId");
        } else if (parameters.containsKey("workflowVersionId")) {
            throw new IllegalArgumentException("workflowVersionId only applies to PINNED workflows");
        }
        if (accountId <= 0) {
            throw new IllegalArgumentException("Invalid accountId");
        }
    }

    @Override
    public Snapshot freeze(SnapshotRequest request) {
        requireTransaction();
        validateParameters(request.parameters());
        long accountId = positive(request.parameters().get("accountId"), "accountId");
        long codeAccountId = accountId(request.jobCode());
        if (codeAccountId != accountId) {
            throw new BusinessException("JOB_OWNER_MISMATCH");
        }
        CheckinAccount hint = account(accountId, false);
        CheckinSite site = site(hint.getSiteId(), true);
        CheckinAccount account = account(accountId, true);
        if (!Objects.equals(site.getId(), account.getSiteId())) {
            throw new BusinessException("CHECKIN_ACCOUNT_SITE_CHANGED");
        }
        if (site.getArchivedAt() != null
                || account.getArchivedAt() != null
                || !Boolean.TRUE.equals(site.getEnabled())
                || !Boolean.TRUE.equals(account.getEnabled())) {
            throw new JobGateException("CHECKIN_ACCOUNT_INACTIVE", false);
        }
        lockProxyGroup(account);
        String selection = request.parameters()
                .getOrDefault("workflowSelection", "FOLLOW_PUBLISHED")
                .toString();
        long workflowId = "PINNED".equals(selection)
                ? positive(request.parameters().get("workflowVersionId"), "workflowVersionId")
                : Objects.requireNonNull(site.getPublishedWorkflowId(), "publishedWorkflowId");
        Workflow workflow = workflow(site.getId(), workflowId);
        if (workflow.revoked() || workflow.revokedAt()) {
            throw new JobGateException("CHECKIN_WORKFLOW_REVOKED", false);
        }
        boolean cookiePath = "COOKIE_IMPORT".equals(account.getAuthType());
        boolean bearerPath =
                "DEVICE_CODE".equals(account.getAuthType()) && "HTTP_BEARER".equals(account.getSiteAdapterType());
        if (!Objects.equals(workflow.executorType(), site.getExecutorType())
                || !("HTTP".equals(workflow.executorType()) && (cookiePath || bearerPath)
                        || "BROWSER".equals(workflow.executorType()) && cookiePath)) {
            throw new JobGateException("CHECKIN_CAPABILITY_UNAVAILABLE", false);
        }
        if (!sha256(workflow.content()).equals(workflow.contentHash())) {
            throw new BusinessException("CHECKIN_WORKFLOW_HASH_MISMATCH");
        }
        JsonNode content;
        try {
            content = CheckinWorkflow.JSON.readTree(workflow.content());
            if ("BROWSER".equals(workflow.executorType())) {
                handlers.require("CHECKIN_BROWSER");
                CheckinBrowserWorkflow.compile(content, workflow.executorType(), site.getTemplateType());
            } else {
                CheckinWorkflow.compile(content, workflow.executorType(), site.getTemplateType());
            }
        } catch (RuntimeException ex) {
            throw new BusinessException("CHECKIN_WORKFLOW_INVALID");
        }
        ZoneId zone = ZoneId.of(site.getBusinessTimezone());
        Instant scheduled = request.scheduledFor() == null ? Instant.now() : request.scheduledFor();
        var localScheduled = scheduled.atZone(zone);
        LocalDate date = localScheduled.toLocalTime().isBefore(LocalTime.parse(site.getDayResetAt()))
                ? localScheduled.toLocalDate().minusDays(1)
                : localScheduled.toLocalDate();
        Instant runBefore = date.plusDays(1)
                .atTime(LocalTime.parse(site.getDayResetAt()))
                .atZone(zone)
                .toInstant();
        List<String> resourceKeys = new ArrayList<>();
        resourceKeys.add("checkin:account:" + accountId);
        resourceKeys.add("checkin:site:" + site.getId());
        for (String origin : allowedOrigins(site)) {
            resourceKeys.add("origin:" + sha256(origin));
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("definitionId", Long.toString(request.definitionId()));
        snapshot.put("siteId", Long.toString(site.getId()));
        snapshot.put("accountId", Long.toString(accountId));
        snapshot.put("workflowVersionId", Long.toString(workflowId));
        snapshot.put("contentHash", workflow.contentHash());
        snapshot.put("workflowContent", workflow.content());
        snapshot.put("siteVersion", site.getVersion().toString());
        snapshot.put("accountVersion", account.getVersion().toString());
        snapshot.put("credentialVersion", account.getCredentialVersion().toString());
        snapshot.put("authGeneration", account.getAuthGeneration().toString());
        snapshot.put("routeId", "");
        snapshot.put("proxyGroupId", Objects.toString(account.getProxyGroupId(), ""));
        snapshot.put("businessDate", date.toString());
        snapshot.put(
                "businessStartAt",
                date.atTime(LocalTime.parse(site.getDayResetAt()))
                        .atZone(zone)
                        .toInstant()
                        .toString());
        snapshot.put("businessEndAt", runBefore.toString());
        snapshot.put("businessRunBefore", runBefore.toString());
        snapshot.put("expectedSubject", account.getExpectedSubject());
        snapshot.put("baseUrl", site.getBaseUrl());
        snapshot.put("allowedOrigins", allowedOrigins(site));
        snapshot.put("businessTimezone", site.getBusinessTimezone());
        snapshot.put("templateType", site.getTemplateType());
        snapshot.put("executorType", site.getExecutorType());
        snapshot.put("authType", account.getAuthType());
        snapshot.put("sessionGeneration", Objects.toString(account.getSessionGeneration(), "0"));
        snapshot.put("cookieOrigin", bearerPath ? CheckinAuthPolicy.origin(site.getBaseUrl()) : cookieOrigin(account));
        snapshot.put("resourceKeys", List.copyOf(resourceKeys));
        return new Snapshot(
                Map.copyOf(snapshot), "CHECKIN:" + site.getId() + ":" + accountId + ":" + date, date, runBefore);
    }

    @Override
    public void lockExecutionParents(JobContext context) {
        requireTransaction();
        long siteId = number(context.snapshot(), "siteId");
        long accountId = number(context.snapshot(), "accountId");
        CheckinSite site = site(siteId, true);
        CheckinAccount account = account(accountId, true);
        lockProxyGroup(account);
        if (!Objects.equals(account.getSiteId(), siteId)) {
            throw new BusinessException("CHECKIN_ACCOUNT_SITE_CHANGED");
        }
    }

    @Override
    public void checkBeforeExternalAction(JobContext context) {
        checkLiveConfiguration(context);
    }

    @Override
    public void checkBeforeReconciliation(JobContext context) {
        checkLiveConfiguration(context);
    }

    private void checkLiveConfiguration(JobContext context) {
        requireTransaction();
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            throw new JobGateException("JOB_OWNER_UNAVAILABLE", false);
        }
        CheckinSite site = site(number(context.snapshot(), "siteId"), false);
        CheckinAccount account = account(number(context.snapshot(), "accountId"), false);
        if (!Objects.equals(account.getSiteId(), site.getId())
                || site.getArchivedAt() != null
                || account.getArchivedAt() != null
                || !Boolean.TRUE.equals(site.getEnabled())
                || !Boolean.TRUE.equals(account.getEnabled())
                || !Objects.toString(account.getProxyGroupId(), "")
                        .equals(Objects.toString(context.snapshot().get("proxyGroupId"), ""))) {
            throw new JobGateException("CHECKIN_CONFIGURATION_CHANGED", false);
        }
        boolean cookie = "COOKIE_IMPORT".equals(account.getAuthType());
        boolean bearer =
                "DEVICE_CODE".equals(account.getAuthType()) && "HTTP_BEARER".equals(account.getSiteAdapterType());
        boolean credentialCurrent = Objects.equals(
                        Objects.toString(account.getCredentialVersion(), "0"),
                        context.snapshot().get("credentialVersion"))
                && Objects.equals(
                        Objects.toString(account.getAuthGeneration(), "0"),
                        context.snapshot().get("authGeneration"));
        boolean bearerReauthorized = bearer
                && account.getSessionGeneration() != null
                && account.getSessionGeneration() > number(context.snapshot(), "sessionGeneration")
                && Objects.equals(
                        account.getExpectedSubject(), context.snapshot().get("expectedSubject"));
        boolean browserReauthorized = cookie
                && context.reconciliation()
                && "BROWSER".equals(context.snapshot().get("executorType"))
                && account.getSessionGeneration() != null
                && account.getSessionGeneration() > number(context.snapshot(), "sessionGeneration")
                && Objects.equals(
                        account.getExpectedSubject(), context.snapshot().get("expectedSubject"))
                && account.getCookieJarCipher() != null
                && "VALID".equals(account.getSessionHealth())
                && bindBrowserVerificationCredential(context, account);
        boolean credentialReady = cookie
                ? account.getCookieJarCipher() != null && (credentialCurrent || browserReauthorized)
                : bearer
                        && account.getAccessTokenCipher() != null
                        && "VALID".equals(account.getSessionHealth())
                        && (credentialCurrent || bearerReauthorized)
                        && (account.getTokenExpiresAt() == null
                                || account.getTokenExpiresAt().isAfter(dbNow()));
        if (!credentialReady || !"VALID".equals(account.getSessionHealth())) {
            throw new JobGateException("CHECKIN_CREDENTIALS_REVOKED", true);
        }
        try {
            Workflow workflow = workflow(site.getId(), number(context.snapshot(), "workflowVersionId"));
            if (!context.reconciliation() && (workflow.revoked() || workflow.revokedAt())) {
                throw new JobGateException("CHECKIN_WORKFLOW_REVOKED", false);
            }
        } catch (org.springframework.dao.EmptyResultDataAccessException missing) {
            throw new JobGateException("CHECKIN_WORKFLOW_UNAVAILABLE", false);
        }
    }

    private boolean bindBrowserVerificationCredential(JobContext context, CheckinAccount account) {
        List<Map<String, Object>> attempts = jdbc.queryForList(
                "SELECT checkpoint_json FROM job_attempt WHERE id=? AND execution_id=? AND kind='RECONCILE' AND owner_epoch=? AND state='RUNNING' FOR UPDATE",
                context.attemptId(),
                context.executionId(),
                context.ownerEpoch());
        if (attempts.size() != 1) return false;
        String stored = Objects.toString(attempts.getFirst().get("checkpoint_json"), "{}");
        Map<String, Object> checkpoint = new LinkedHashMap<>(CheckinWorkflow.JSON.readValue(
                stored, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {}));
        Map<String, Object> binding = Map.of(
                "sourceVersion",
                context.snapshot().get("credentialVersion").toString(),
                "credentialVersion",
                account.getCredentialVersion().toString(),
                "authGeneration",
                account.getAuthGeneration().toString(),
                "sessionGeneration",
                account.getSessionGeneration().toString());
        if (binding.equals(checkpoint.get("browserVerificationCredential"))) return true;
        // An in-flight verifier never silently switches again after its initial authenticated binding.
        if (checkpoint.containsKey("browserVerificationCredential") || browserAudits == null) return false;
        var mapper = browserAudits.getIfUnique();
        if (mapper == null) return false;
        var event = new com.astral.dao.entity.JobAuditEvent();
        event.setEventId(java.util.UUID.randomUUID().toString());
        event.setActorType("SYSTEM");
        event.setActorId("browser-reconciler");
        event.setNamespace(CheckinPlugin.ID);
        event.setTargetType("EXECUTION");
        event.setTargetRef(Long.toString(context.executionId()));
        event.setAction("BROWSER_CREDENTIAL_REBOUND");
        event.setOldVersion(
                Long.parseLong(context.snapshot().get("credentialVersion").toString()));
        event.setNewVersion(account.getCredentialVersion());
        event.setChangeSummaryJson(CheckinWorkflow.JSON.writeValueAsString(binding));
        if (mapper.insert(event) != 1 || event.getId() == null)
            throw new IllegalStateException("BROWSER_CREDENTIAL_BIND_AUDIT_FAILED");
        checkpoint.put("browserVerificationCredential", binding);
        if (jdbc.update(
                        "UPDATE job_attempt SET checkpoint_json=?,version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=? AND execution_id=? AND owner_epoch=? AND kind='RECONCILE' AND state='RUNNING'",
                        CheckinWorkflow.JSON.writeValueAsString(checkpoint),
                        context.attemptId(),
                        context.executionId(),
                        context.ownerEpoch())
                != 1) throw new IllegalStateException("BROWSER_CREDENTIAL_BIND_CONFLICT");
        return true;
    }

    private void lockProxyGroup(CheckinAccount account) {
        if (!Boolean.TRUE.equals(account.getUseProxyPool())) return;
        if (account.getProxyGroupId() == null
                || jdbc.queryForList(
                                        "SELECT id FROM checkin_proxy_group WHERE id=? AND enabled=TRUE FOR SHARE",
                                        Long.class,
                                        account.getProxyGroupId())
                                .size()
                        != 1) {
            throw new JobGateException("CHECKIN_PROXY_UNAVAILABLE", false);
        }
    }

    private CheckinSite site(long id, boolean lock) {
        return jdbc.queryForObject(
                lock ? "SELECT * FROM checkin_site WHERE id = ? FOR UPDATE" : "SELECT * FROM checkin_site WHERE id = ?",
                (rs, row) -> {
                    CheckinSite value = new CheckinSite();
                    value.setId(rs.getLong("id"));
                    value.setVersion(rs.getInt("version"));
                    value.setSiteCode(rs.getString("site_code"));
                    value.setBaseUrl(rs.getString("base_url"));
                    value.setAllowedOriginsJson(rs.getString("allowed_origins_json"));
                    value.setTemplateType(rs.getString("template_type"));
                    value.setExecutorType(rs.getString("executor_type"));
                    value.setBusinessTimezone(rs.getString("business_timezone"));
                    value.setDayResetAt(rs.getString("day_reset_at"));
                    value.setDefaultJobTemplateJson(rs.getString("default_job_template_json"));
                    value.setPublishedWorkflowId((Long) rs.getObject("published_workflow_id"));
                    value.setEnabled(rs.getBoolean("enabled"));
                    value.setArchivedAt(
                            rs.getTimestamp("archived_at") == null
                                    ? null
                                    : rs.getTimestamp("archived_at").toLocalDateTime());
                    return value;
                },
                id);
    }

    private CheckinAccount account(long id, boolean lock) {
        return jdbc.queryForObject(
                lock
                        ? "SELECT * FROM checkin_account WHERE id = ? FOR UPDATE"
                        : "SELECT * FROM checkin_account WHERE id = ?",
                (rs, row) -> {
                    CheckinAccount value = new CheckinAccount();
                    value.setId(rs.getLong("id"));
                    value.setSiteId(rs.getLong("site_id"));
                    value.setJobDefinitionId(rs.getObject("job_definition_id", Long.class));
                    value.setProxyGroupId(rs.getObject("proxy_group_id", Long.class));
                    value.setVersion(rs.getInt("version"));
                    value.setExpectedSubject(rs.getString("expected_subject"));
                    value.setAuthType(rs.getString("auth_type"));
                    value.setCookieJarCipher(rs.getString("cookie_jar_cipher"));
                    value.setAccessTokenCipher(rs.getString("access_token_cipher"));
                    value.setSiteAdapterType(rs.getString("site_adapter_type"));
                    value.setSessionGeneration(rs.getLong("session_generation"));
                    value.setTokenExpiresAt(
                            rs.getTimestamp("token_expires_at") == null
                                    ? null
                                    : rs.getTimestamp("token_expires_at").toLocalDateTime());
                    value.setCredentialVersion(rs.getLong("credential_version"));
                    value.setAuthGeneration(rs.getLong("auth_generation"));
                    value.setSessionHealth(rs.getString("session_health"));
                    value.setUseProxyPool(rs.getBoolean("use_proxy_pool"));
                    value.setEnabled(rs.getBoolean("enabled"));
                    value.setArchivedAt(
                            rs.getTimestamp("archived_at") == null
                                    ? null
                                    : rs.getTimestamp("archived_at").toLocalDateTime());
                    return value;
                },
                id);
    }

    private Workflow workflow(long siteId, long workflowId) {
        return jdbc.queryForObject(
                """
                SELECT steps_json, content_hash, executor_type, state, revoked_at
                FROM checkin_workflow_version WHERE id = ? AND site_id = ?
                """,
                (rs, row) -> new Workflow(
                        rs.getString("steps_json"),
                        rs.getString("content_hash"),
                        rs.getString("executor_type"),
                        !"PUBLISHED".equals(rs.getString("state")),
                        rs.getTimestamp("revoked_at") != null),
                workflowId,
                siteId);
    }

    private static List<String> allowedOrigins(CheckinSite site) {
        JsonNode values = CheckinWorkflow.JSON.readTree(site.getAllowedOriginsJson());
        if (!values.isArray() || values.isEmpty()) {
            throw new BusinessException("CHECKIN_TARGET_POLICY_UNAVAILABLE");
        }
        return java.util.stream.StreamSupport.stream(values.spliterator(), false)
                .map(JsonNode::asString)
                .map(CheckinAuthPolicy::origin)
                .sorted()
                .toList();
    }

    private static String cookieOrigin(CheckinAccount account) {
        // Cookie import stores its origin inside the authenticated envelope; execution resolves it after opening.
        return "";
    }

    private static long accountId(String jobCode) {
        if (jobCode == null || !jobCode.matches("account:[1-9][0-9]{0,18}")) {
            throw new BusinessException("JOB_OWNER_MISMATCH");
        }
        return Long.parseLong(jobCode.substring("account:".length()));
    }

    private static long positive(Object raw, String field) {
        try {
            long value = Long.parseLong(Objects.requireNonNull(raw, field).toString());
            if (value <= 0) throw new NumberFormatException();
            return value;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static long number(Map<String, Object> values, String key) {
        return positive(values.get(key), key);
    }

    private static String sha256(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private LocalDateTime dbNow() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Checkin ownership requires a transaction");
        }
    }

    private record Workflow(
            String content, String contentHash, String executorType, boolean revoked, boolean revokedAt) {}

    private static final class SetHolder {
        private static final java.util.Set<String> ALLOWED =
                java.util.Set.of("accountId", "workflowSelection", "workflowVersionId");
    }
}
