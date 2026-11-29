package com.astral.job.retention;

import com.astral.auth.security.PermissionChecker;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.execution.JobExecutionKernel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Human-confirmed history changes run as a separate registered SYSTEM_RETENTION execution. */
@Service
public final class JobRetentionHistoryService {
    public static final String JOB_CODE = "system:retention";
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JobRetentionLocks locks;
    private final JobRetentionService retention;
    private final ObjectProvider<JobExecutionKernel> kernels;
    private final Map<String, JobOwnerPolicy> owners;
    private final JobCommandReceiptMapper receipts;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final PermissionChecker permissions;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    public JobRetentionHistoryService(
            JdbcTemplate jdbc,
            JobRetentionLocks locks,
            JobRetentionService retention,
            ObjectProvider<JobExecutionKernel> kernels,
            List<JobOwnerPolicy> owners,
            JobCommandReceiptMapper receipts,
            JobAuditService audit,
            JobSettingsService settings,
            PermissionChecker permissions,
            JsonMapper json,
            PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.retention = retention;
        this.kernels = kernels;
        this.owners =
                owners.stream().collect(Collectors.toUnmodifiableMap(JobOwnerPolicy::namespace, Function.identity()));
        this.receipts = receipts;
        this.audit = audit;
        this.settings = settings;
        this.permissions = permissions;
        this.json = json;
        transactions = new JobTransactionTemplate(manager);
        transactions.setTimeout(5);
    }

    public record HistoryPreview(
            List<String> executionIds,
            Map<String, Object> retention,
            List<JobRetentionService.HistoryTarget> targets,
            int affected,
            int protectedCount,
            int missing,
            LocalDateTime earliestCutoff,
            String contentHash) {}

    public record Apply(
            String requestId,
            String contentHash,
            List<String> executionIds,
            Map<String, Object> retention,
            String reason) {}

    public record Planned(String executionId, String requestId, boolean duplicateRequest) {}

    public record HistoryResult(int applied, int protectedCount) {}

    public HistoryPreview preview(List<String> executionIds, Map<String, Object> overrides) {
        permissions.require("admin:job:settings:edit");
        List<String> ids = ids(executionIds);
        Map<String, Object> policy = normalize(overrides);
        List<JobRetentionService.HistoryTarget> targets = new ArrayList<>();
        int protectedCount = 0, missing = 0;
        LocalDateTime earliest = null;
        for (String id : ids) {
            JobRetentionService.HistoryTarget target = retention.previewHistoryTarget(Long.parseLong(id), policy);
            if (target == null) {
                missing++;
                continue;
            }
            authorize(target);
            targets.add(target);
            if (target.protectedRecord()) protectedCount++;
            if (target.proposedCutoff() != null
                    && (earliest == null || target.proposedCutoff().isBefore(earliest)))
                earliest = target.proposedCutoff();
        }
        String hash = hash(json.writeValueAsString(
                Map.of("executionIds", ids, "retention", new TreeMap<>(policy), "targets", targets)));
        return new HistoryPreview(
                ids,
                policy,
                List.copyOf(targets),
                targets.size() - protectedCount,
                protectedCount,
                missing,
                earliest,
                hash);
    }

    public Planned apply(Apply command, long actorId) {
        permissions.require("admin:job:settings:edit");
        if (actorId < 1
                || command == null
                || command.requestId() == null
                || command.requestId().isBlank()
                || command.requestId().length() > 128
                || command.contentHash() == null
                || !command.contentHash().matches("[0-9a-f]{64}")
                || command.reason() == null
                || command.reason().isBlank()
                || command.reason().length() > 1000)
            throw new IllegalArgumentException("Invalid historical retention command");
        List<String> ids = ids(command.executionIds());
        Map<String, Object> policy = normalize(command.retention());
        String requestHash = hash(json.writeValueAsString(
                Map.of("ids", ids, "retention", new TreeMap<>(policy), "contentHash", command.contentHash())));
        Planned previous = transactions.execute(tx -> {
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            systemDefinition(true);
            return prior(command.requestId(), requestHash, actorId);
        });
        if (previous != null) return previous;
        // Preview owns short independent target transactions. Never retain the system Definition across them.
        HistoryPreview current = preview(ids, policy);
        if (!current.contentHash().equals(command.contentHash())) throw new BusinessException("JOB_PREVIEW_STALE");
        return transactions.execute(tx -> {
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            JobDefinition definition = systemDefinition(true);
            Planned replay = prior(command.requestId(), requestHash, actorId);
            if (replay != null) return replay;
            JobCommandReceipt receipt = new JobCommandReceipt();
            receipt.setNamespace("system");
            receipt.setCommandKind("RETENTION_HISTORY");
            receipt.setTargetRef("HISTORY");
            receipt.setRequestId(command.requestId());
            receipt.setRequestHash(requestHash);
            receipt.setActorId(actorId);
            receipt.setState("PENDING");
            receipt.setResultJson("{}");
            receipt.setVersion(1);
            receipts.insert(receipt);
            var execution = kernels.getObject()
                    .enqueue(
                            definition.getId(),
                            new JobExecutionKernel.ManualRequest(
                                    "retention-history:" + hash(command.requestId()),
                                    definition.getVersion(),
                                    Map.of("mode", "HISTORY", "planRequestId", command.requestId()),
                                    null,
                                    null));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("executionId", execution.executionId());
            result.put("actorId", Long.toString(actorId));
            result.put("preview", current);
            int days = JobPolicyRules.integer(settings.current().group("retention"), "dedupDays", 0, 3650);
            jdbc.update(
                    "UPDATE job_command_receipt SET state='COMPLETED',result_json=?,expires_at=?,version=version+1,update_time=? WHERE id=?",
                    json.writeValueAsString(result),
                    days == 0 ? null : now().plusDays(days),
                    now(),
                    receipt.getId());
            audit.append(
                    actorId,
                    "system",
                    "DEFINITION",
                    definition.getId().toString(),
                    "RETENTION_HISTORY_PLANNED",
                    (long) definition.getVersion(),
                    (long) definition.getVersion(),
                    command.requestId(),
                    Map.of("reason", command.reason(), "changedFields", List.of("historicalRetentionPlan")),
                    JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650));
            return new Planned(execution.executionId(), command.requestId(), false);
        });
    }

    public HistoryResult executePlan(long executionId, String requestId, Runnable checkpoint) {
        Map<String, Object> stored = loadPlan(executionId, requestId);
        HistoryPreview plan = json.convertValue(stored.get("preview"), HistoryPreview.class);
        long actor = Long.parseLong(stored.get("actorId").toString());
        int changed = 0, protectedCount = 0;
        for (var target : plan.targets()) {
            checkpoint.run();
            if (target.protectedRecord()) {
                protectedCount++;
                continue;
            }
            if (retention.applyHistoryTarget(target, plan.retention(), actor, requestId)) changed++;
            else protectedCount++;
        }
        return new HistoryResult(changed, protectedCount);
    }
    /** Bound to this execution, so the general execute endpoint cannot forge a history job by supplying a preview hash. */
    public Map<String, Object> loadPlan(long executionId, String requestId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT state,result_json FROM job_command_receipt WHERE namespace='system' AND command_kind='RETENTION_HISTORY' AND target_ref='HISTORY' AND request_id=?",
                requestId);
        if (rows.size() != 1 || !"COMPLETED".equals(rows.getFirst().get("state")))
            throw new BusinessException("JOB_RETENTION_PLAN_REQUIRED");
        Map<String, Object> result = object(rows.getFirst().get("result_json"));
        if (!Long.toString(executionId).equals(Objects.toString(result.get("executionId"), "")))
            throw new BusinessException("JOB_RETENTION_PLAN_REQUIRED");
        return result;
    }

    public Planned enqueueCleanup(String requestId, long actorId) {
        permissions.require("admin:job:settings:edit");
        if (actorId < 1 || requestId == null || requestId.isBlank() || requestId.length() > 100)
            throw new IllegalArgumentException("Invalid cleanup request");
        JobDefinition definition = systemDefinition(false);
        var execution = kernels.getObject()
                .enqueue(
                        definition.getId(),
                        new JobExecutionKernel.ManualRequest(
                                "cleanup:" + requestId,
                                definition.getVersion(),
                                Map.of("mode", "CLEANUP"),
                                null,
                                null));
        return new Planned(execution.executionId(), requestId, execution.duplicateRequest());
    }

    private Planned prior(String requestId, String requestHash, long actorId) {
        List<JobCommandReceipt> rows = jdbc.query(
                "SELECT * FROM job_command_receipt WHERE namespace='system' AND command_kind='RETENTION_HISTORY' AND target_ref='HISTORY' AND request_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                requestId);
        if (rows.isEmpty()) return null;
        JobCommandReceipt stored = rows.getFirst();
        if (!Objects.equals(stored.getActorId(), actorId) || !requestHash.equals(stored.getRequestHash()))
            throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
        if ("TOMBSTONE".equals(stored.getState())
                || stored.getExpiresAt() != null && !now().isBefore(stored.getExpiresAt()))
            throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
        Map<String, Object> result = object(stored.getResultJson());
        if (result.get("executionId") == null) throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
        return new Planned(result.get("executionId").toString(), requestId, true);
    }

    private void authorize(JobRetentionService.HistoryTarget target) {
        JobOwnerPolicy owner = owners.get(target.namespace());
        if (owner != null) owner.authorize("EDIT", target.definitionId());
        else if (!"system".equals(target.namespace())) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
    }

    private JobDefinition systemDefinition(boolean lock) {
        List<JobDefinition> rows = jdbc.query(
                "SELECT * FROM job_definition WHERE owner_namespace='system' AND job_code=?",
                BeanPropertyRowMapper.newInstance(JobDefinition.class),
                JOB_CODE);
        if (rows.size() != 1 || !"SYSTEM_RETENTION".equals(rows.getFirst().getHandlerType()))
            throw new BusinessException("JOB_RETENTION_UNAVAILABLE");
        return lock ? locks.definition(rows.getFirst().getId()) : rows.getFirst();
    }

    private Map<String, Object> normalize(Map<String, Object> overrides) {
        if (overrides == null) throw new IllegalArgumentException("Explicit retention policy is required");
        return JobPolicyRules.object(
                JobPolicyRules.effective(settings.current().values(), Map.of("retention", overrides))
                        .get("retention"));
    }

    private static List<String> ids(List<String> values) {
        if (values == null
                || values.isEmpty()
                || values.size() > 1000
                || values.stream().anyMatch(value -> value == null || !value.matches("[1-9][0-9]{0,18}"))
                || values.stream().distinct().count() != values.size())
            throw new IllegalArgumentException("Select one to one thousand unique execution IDs");
        return values.stream()
                .sorted(java.util.Comparator.comparingLong(Long::parseLong))
                .toList();
    }

    private Map<String, Object> object(Object value) {
        return value == null ? Map.of() : json.readValue(value.toString(), OBJECT);
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
