package com.astral.job.retention;

import com.astral.job.api.JobContext;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobResult;
import com.astral.job.artifact.JobArtifactService;
import com.astral.job.config.JobPolicyRules;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** One bounded phase per attempt; YIELD checkpoints survive restart without an in-memory cleanup queue. */
@Component
public final class JobRetentionHandler implements JobHandler {
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final ObjectProvider<JobRetentionService> executionServices;
    private final ObjectProvider<JobRetentionLedgerService> ledgerServices;
    private final ObjectProvider<JobRetentionHistoryService> historyServices;
    private final ObjectProvider<JobArtifactService> artifacts;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public JobRetentionHandler(
            ObjectProvider<JobRetentionService> executionServices,
            ObjectProvider<JobRetentionLedgerService> ledgerServices,
            ObjectProvider<JobRetentionHistoryService> historyServices,
            ObjectProvider<JobArtifactService> artifacts,
            JdbcTemplate jdbc,
            JsonMapper json) {
        this.executionServices = executionServices;
        this.ledgerServices = ledgerServices;
        this.historyServices = historyServices;
        this.artifacts = artifacts;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public String type() {
        return "SYSTEM_RETENTION";
    }

    @Override
    public String displayName() {
        return "System retention";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type",
                "object",
                "additionalProperties",
                false,
                "properties",
                Map.of(
                        "mode",
                        Map.of("enum", List.of("CLEANUP", "HISTORY")),
                        "planRequestId",
                        Map.of("type", "string", "maxLength", 128),
                        "batchSize",
                        Map.of("type", "integer", "minimum", 1, "maximum", 1000)));
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.IDEMPOTENT, Capability.RECONCILABLE);
    }

    @Override
    public void validate(Map<String, Object> parameters) {
        if (!Set.of("mode", "planRequestId", "batchSize").containsAll(parameters.keySet()))
            throw new IllegalArgumentException("Unknown retention parameter");
        String mode = parameters.getOrDefault("mode", "CLEANUP").toString();
        if (!Set.of("CLEANUP", "HISTORY").contains(mode)) throw new IllegalArgumentException("Unknown retention mode");
        if (parameters.containsKey("batchSize")) JobPolicyRules.integer(parameters, "batchSize", 1, 1000);
        if ("HISTORY".equals(mode)
                && (!(parameters.get("planRequestId") instanceof String request)
                        || request.isBlank()
                        || request.length() > 128))
            throw new IllegalArgumentException("A server-issued history plan is required");
        if ("CLEANUP".equals(mode) && parameters.containsKey("planRequestId"))
            throw new IllegalArgumentException("Cleanup does not accept a history plan");
    }

    @Override
    public JobResult execute(JobContext context) {
        validate(context.parameters());
        context.checkActive();
        Map<String, Object> progress = previous(context);
        Map<String, Object> totals = new LinkedHashMap<>(JobPolicyRules.object(progress.get("totals")));
        if ("HISTORY".equals(context.parameters().get("mode"))
                && !Boolean.TRUE.equals(progress.get("historyApplied"))) {
            var result = historyServices
                    .getObject()
                    .executePlan(
                            context.executionId(),
                            context.parameters().get("planRequestId").toString(),
                            context::checkActive);
            progress.put("historyApplied", true);
            totals.put("historyApplied", result.applied());
            totals.put("historyProtected", result.protectedCount());
        }
        List<String> phases = phases();
        String phase = progress.getOrDefault("phase", phases.getFirst()).toString();
        if (!phases.contains(phase))
            throw new IllegalStateException("Persisted retention phase is no longer registered");
        int limit = context.parameters().containsKey("batchSize")
                ? JobPolicyRules.integer(context.parameters(), "batchSize", 1, 1000)
                : 1000;
        boolean more = false;
        Instant wakeup = Instant.now().plusMillis(250);
        int scanned = 0, deleted = 0, protectedCount = 0, failed = 0;
        Map<String, Object> nextCursor = Map.of();
        if ("ARTIFACTS".equals(phase)) {
            JobArtifactService service = artifacts.getIfAvailable();
            if (service != null) {
                Map<String, Object> saved = JobPolicyRules.object(progress.get("cursor"));
                JobArtifactService.Cursor cursor = saved.isEmpty()
                        ? null
                        : new JobArtifactService.Cursor(
                                LocalDateTime.parse(saved.get("expiresAt").toString()),
                                Long.parseLong(saved.get("id").toString()));
                var result =
                        service.cleanupDue("retention:" + context.executionId(), cursor, limit, context::checkActive);
                scanned = result.scanned();
                deleted = result.deleted();
                protectedCount = result.protectedCount();
                failed = result.failed();
                more = result.hasMore();
                if (result.nextCursor() != null)
                    nextCursor = Map.of(
                            "expiresAt",
                            result.nextCursor().expiresAt().toString(),
                            "id",
                            result.nextCursor().id());
                if (result.retryAt() != null) wakeup = result.retryAt().toInstant(java.time.ZoneOffset.UTC);
            }
        } else if ("EXECUTIONS".equals(phase)) {
            JobRetentionService.Cursor cursor = executionCursor(progress);
            var result = executionServices.getObject().cleanupExecutions(cursor, limit, context::checkActive);
            scanned = result.scanned();
            deleted = result.deleted();
            protectedCount = result.protectedCount();
            failed = result.failed();
            more = result.hasMore();
            if (result.nextCursor() != null)
                nextCursor = Map.of(
                        "expiresAt",
                        result.nextCursor().expiresAt().toString(),
                        "id",
                        result.nextCursor().id());
        } else {
            JobRetentionLedgerService.Cursor cursor = ledgerCursor(progress);
            var result = ledgerServices.getObject().page(phase, cursor, limit, false, context::checkActive);
            scanned = result.scanned();
            deleted = result.deleted();
            protectedCount = result.protectedCount();
            failed = result.failed();
            more = result.hasMore();
            if (result.nextCursor() != null)
                nextCursor = Map.of(
                        "expiresAt",
                        result.nextCursor().expiresAt().toString(),
                        "id",
                        result.nextCursor().id());
        }
        context.checkActive();
        increment(totals, "scanned", scanned);
        increment(totals, "deleted", deleted);
        increment(totals, "protected", protectedCount);
        increment(totals, "failed", failed);
        Map<String, Object> remaining = new LinkedHashMap<>(JobPolicyRules.object(totals.get("remainingDue")));
        remaining.put(
                phase,
                "EXECUTIONS".equals(phase)
                        ? executionServices.getObject().remainingExecutions()
                        : ledgerServices.getObject().remainingDue(phase));
        totals.put("remainingDue", Map.copyOf(remaining));
        progress.put("totals", Map.copyOf(totals));
        progress.put("phase", phase);
        progress.put("cursor", nextCursor);
        if (failed > 0)
            return new JobResult(
                    JobResult.Outcome.RETRYABLE_FAILURE,
                    "RETENTION_BATCH_FAILED",
                    "RETENTION",
                    null,
                    Map.of("retention", progress),
                    Map.of("phase", phase, "totals", totals));
        int current = phases.indexOf(phase);
        if (!more && current == phases.size() - 1)
            return new JobResult(
                    JobResult.Outcome.SUCCESS,
                    "RETENTION_COMPLETED",
                    null,
                    null,
                    Map.of("retention", progress),
                    Map.of("totals", totals, "allPhasesVisited", true));
        if (!more) {
            progress.put("phase", phases.get(current + 1));
            progress.put("cursor", Map.of());
        }
        return new JobResult(
                JobResult.Outcome.YIELD,
                "RETENTION_CONTINUE",
                null,
                wakeup,
                Map.of("retention", progress),
                Map.of("phase", phase, "totals", totals));
    }

    @Override
    public JobResult reconcile(JobContext context) {
        // A reconciler never starts another cleanup action or remote delete. Operators can rerun the idempotent job
        // after stop proof.
        return new JobResult(
                JobResult.Outcome.UNKNOWN,
                "RETENTION_STOP_UNCONFIRMED",
                null,
                null,
                Map.of(),
                Map.of("resumeRequired", true));
    }

    public List<String> phases() {
        List<String> phases = new ArrayList<>(List.of("ARTIFACTS", "LOGS", "RELEASED_PERMITS", "EXECUTIONS"));
        List<String> independent = ledgerServices.getObject().phases();
        for (String phase : List.of(
                "MANUAL_DEDUP",
                "COMMAND_RECEIPTS",
                "DELIVERIES",
                "OUTBOX",
                "DEPENDENCY_RECEIPTS",
                "CLOSED_SUBSCRIPTIONS")) phases.add(phase);
        independent.stream().filter(phase -> phase.startsWith("PLUGIN:")).forEach(phases::add);
        phases.add("AUDIT");
        return List.copyOf(phases);
    }

    private Map<String, Object> previous(JobContext context) {
        List<String> rows = jdbc.queryForList(
                "SELECT checkpoint_json FROM job_attempt WHERE execution_id=? AND id<>? AND kind='EXECUTE' AND checkpoint_json::jsonb->'handler'->'retention' IS NOT NULL ORDER BY attempt_no DESC LIMIT 1",
                String.class,
                context.executionId(),
                context.attemptId());
        if (rows.isEmpty()) return new LinkedHashMap<>();
        Map<String, Object> root = json.readValue(rows.getFirst(), OBJECT);
        return new LinkedHashMap<>(
                JobPolicyRules.object(JobPolicyRules.object(root.get("handler")).get("retention")));
    }

    private static JobRetentionService.Cursor executionCursor(Map<String, Object> progress) {
        Map<String, Object> cursor = JobPolicyRules.object(progress.get("cursor"));
        return cursor.isEmpty()
                ? null
                : new JobRetentionService.Cursor(
                        LocalDateTime.parse(cursor.get("expiresAt").toString()),
                        Long.parseLong(cursor.get("id").toString()));
    }

    private static JobRetentionLedgerService.Cursor ledgerCursor(Map<String, Object> progress) {
        Map<String, Object> cursor = JobPolicyRules.object(progress.get("cursor"));
        return cursor.isEmpty()
                ? null
                : new JobRetentionLedgerService.Cursor(
                        LocalDateTime.parse(cursor.get("expiresAt").toString()),
                        Long.parseLong(cursor.get("id").toString()));
    }

    private static void increment(Map<String, Object> totals, String key, int value) {
        long old = totals.get(key) instanceof Number number ? number.longValue() : 0;
        totals.put(key, Math.addExact(old, value));
    }
}
