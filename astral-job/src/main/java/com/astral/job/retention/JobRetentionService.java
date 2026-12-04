package com.astral.job.retention;

import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobRetentionParticipant;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.execution.JobExecutionKernel;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Bounded retention pages; every candidate uses the same parent locks as execution and command writers. */
@Service
public final class JobRetentionService {
    private static final Logger log = LoggerFactory.getLogger(JobRetentionService.class);
    private static final List<String> TERMINAL = List.of("SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED");
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectProvider<JobExecutionKernel> kernels;
    private final Map<String, JobOwnerPolicy> owners;
    private final Map<String, JobRetentionParticipant> participants;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JsonMapper json;

    public JobRetentionService(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            ObjectProvider<JobExecutionKernel> kernels,
            List<JobOwnerPolicy> owners,
            List<JobRetentionParticipant> participants,
            JobAuditService audit,
            JobSettingsService settings,
            JsonMapper json) {
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setTimeout(5);
        this.kernels = kernels;
        this.owners =
                owners.stream().collect(Collectors.toUnmodifiableMap(JobOwnerPolicy::namespace, Function.identity()));
        this.participants = participants.stream()
                .collect(Collectors.toUnmodifiableMap(JobRetentionParticipant::namespace, Function.identity()));
        this.audit = audit;
        this.settings = settings;
        this.json = json;
    }

    public record Cursor(LocalDateTime expiresAt, long id) {
        public Cursor {
            Objects.requireNonNull(expiresAt, "expiresAt");
            if (id <= 0) throw new IllegalArgumentException("Invalid retention cursor");
        }
    }

    public record Batch(
            int scanned,
            int deleted,
            int protectedCount,
            int alreadyGone,
            int failed,
            Cursor nextCursor,
            boolean hasMore) {}

    public record Preview(
            int scanned,
            int eligible,
            int protectedCount,
            int alreadyGone,
            LocalDateTime earliestCutoff,
            Cursor nextCursor,
            boolean hasMore,
            int failed) {}

    private record Page(Batch batch, LocalDateTime earliest) {}

    private record Candidate(long id, LocalDateTime expiresAt) {}

    private record Parents(JobDefinition definition, JobExecution execution) {}

    private enum Deletion {
        DELETED,
        PROTECTED,
        ALREADY_GONE
    }

    /** Trusted runtime entry; HTTP callers enqueue a separate SYSTEM_RETENTION execution. */
    public Batch cleanupExecutions(Cursor after, int limit) {
        return cleanupExecutions(after, limit, () -> {});
    }

    /** A checkpoint runs outside each candidate transaction to enforce the runtime fence and deadline. */
    public Batch cleanupExecutions(Cursor after, int limit, Runnable checkpoint) {
        return runPage(after, limit, checkpoint, false).batch();
    }

    /** Uses the same locked protection checks without changing rows or writing audit events. */
    public Preview previewExecutions(Cursor after, int limit) {
        Page page = runPage(after, limit, () -> {}, true);
        Batch batch = page.batch();
        return new Preview(
                batch.scanned(),
                batch.deleted(),
                batch.protectedCount(),
                batch.alreadyGone(),
                page.earliest(),
                batch.nextCursor(),
                batch.hasMore(),
                batch.failed());
    }

    public record HistoryTarget(
            long id,
            long definitionId,
            String namespace,
            int version,
            String snapshotHash,
            boolean protectedRecord,
            LocalDateTime proposedCutoff) {}

    /** Explicit history preview never mutates a snapshot or its independent receipt/daily-result expiries. */
    public HistoryTarget previewHistoryTarget(long id, Map<String, Object> retention) {
        validateHistoryPolicy(retention);
        return bounded(() -> {
            Parents parents = lockParents(id);
            if (parents == null) return null;
            JobExecution execution = parents.execution();
            int days = JobPolicyRules.integer(retention, "executionDays", 0, 3650);
            return new HistoryTarget(
                    id,
                    execution.getDefinitionId(),
                    parents.definition().getOwnerNamespace(),
                    execution.getVersion(),
                    historyHash(execution.getRetentionSnapshotJson()),
                    historyProtected(parents),
                    days == 0 || execution.getFinishedAt() == null
                            ? null
                            : execution.getFinishedAt().plusDays(days));
        });
    }

    /** Internal planned-job entry; caller must validate its server-issued plan and execution binding first. */
    public boolean applyHistoryTarget(
            HistoryTarget expected, Map<String, Object> retention, long actorId, String requestId) {
        validateHistoryPolicy(retention);
        return bounded(() -> {
            Parents parents = lockParents(expected.id());
            if (parents == null) return false;
            JobExecution execution = parents.execution();
            if (execution.getVersion() != expected.version()
                    || !historyHash(execution.getRetentionSnapshotJson()).equals(expected.snapshotHash())
                    || historyProtected(parents)) return false;
            if (jdbc.update("""
                            UPDATE job_execution
                            SET retention_snapshot_json=?,version=version+1,
                                update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            WHERE id=? AND version=?
                            """, json.writeValueAsString(retention), execution.getId(), expected.version()) != 1)
                throw new IllegalStateException("Historical retention lost its version fence");
            int logDays = JobPolicyRules.integer(retention, "logDays", 0, 3650),
                    artifactDays = JobPolicyRules.integer(retention, "artifactDays", 0, 3650);
            jdbc.update("""
                    UPDATE job_run_log
                    SET expires_at=CASE WHEN ?=0 THEN NULL ELSE occurred_at+?*INTERVAL '1 day' END,
                        version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE execution_id=?
                    """, logDays, logDays, execution.getId());
            jdbc.update("""
                    UPDATE job_artifact
                    SET expires_at=CASE WHEN ?=0 THEN NULL ELSE create_time+?*INTERVAL '1 day' END,
                        version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE execution_id=? AND state='AVAILABLE'
                    """, artifactDays, artifactDays, execution.getId());
            audit.append(
                    actorId,
                    parents.definition().getOwnerNamespace(),
                    "EXECUTION",
                    Long.toString(execution.getId()),
                    "RETENTION_APPLY_HISTORY",
                    (long) expected.version(),
                    (long) expected.version() + 1,
                    requestId,
                    Map.of(
                            "reasonCode",
                            "EXPLICIT_HISTORY_PLAN",
                            "changedFields",
                            List.of("retentionSnapshot", "logExpiry", "artifactExpiry")),
                    JobPolicyRules.integer(retention, "auditDays", 0, 3650));
            return true;
        });
    }

    private static void validateHistoryPolicy(Map<String, Object> policy) {
        if (policy == null
                || !policy.keySet()
                        .equals(JobPolicyRules.object(JobPolicyRules.defaults().get("retention"))
                                .keySet()))
            throw new IllegalArgumentException("Historical retention requires all six explicit fields");
        JobPolicyRules.effective(JobPolicyRules.defaults(), Map.of("retention", policy));
    }

    public long remainingExecutions() {
        return bounded(() -> jdbc.queryForObject("""
                SELECT COUNT(*) FROM (
                    SELECT id,
                           CASE WHEN (retention_snapshot_json::jsonb->>'executionDays') ~ '^[0-9]{1,4}$'
                                  AND (retention_snapshot_json::jsonb->>'executionDays')::int BETWEEN 1 AND 3650
                                THEN finished_at
                                     +(retention_snapshot_json::jsonb->>'executionDays')::int*INTERVAL '1 day'
                           END AS expires_at
                    FROM job_execution WHERE finished_at IS NOT NULL
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """, Long.class));
    }

    private boolean historyProtected(Parents parents) {
        JobExecution execution = parents.execution();
        long id = execution.getId();
        if (!TERMINAL.contains(execution.getState())
                || Boolean.TRUE.equals(execution.getHasPendingEffects())
                || "OPEN".equals(execution.getLogState())) return true;
        JobRetentionParticipant participant =
                participants.get(parents.definition().getOwnerNamespace());
        if (!"system".equals(parents.definition().getOwnerNamespace()) && participant == null
                || participant != null && participant.protectsExecution(execution)) return true;
        return exists("SELECT 1 FROM job_attempt WHERE execution_id=? AND state IN ('RUNNING','UNKNOWN')", id)
                || exists("SELECT 1 FROM job_permit WHERE execution_id=? AND state<>'RELEASED'", id)
                || exists("SELECT 1 FROM job_artifact WHERE execution_id=? AND state IN ('UPLOADING','DELETING')", id)
                || exists(
                        "SELECT 1 FROM job_outbox o WHERE o.aggregate_type='JOB_EXECUTION' AND o.aggregate_id=? AND (o.state NOT IN ('SENT','PARTIAL') OR o.finished_at IS NULL OR EXISTS(SELECT 1 FROM job_event_delivery d WHERE d.event_id=o.event_id AND d.state NOT IN ('SUCCEEDED','FAILED_FINAL','SKIPPED')) OR EXISTS(SELECT 1 FROM job_alert_bucket b WHERE b.state='OPEN' AND (b.first_event_id=o.event_id OR b.last_event_id=o.event_id)))",
                        id);
    }

    private static String historyHash(String value) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Page runPage(Cursor after, int limit, Runnable checkpoint, boolean preview) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Retention pages require no ambient transaction");
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Retention batch must be [1,1000]");
        checkpoint.run();
        LocalDateTime cutoff = bounded(this::now);
        List<Candidate> rows = bounded(() -> candidates(after, limit, cutoff));
        LocalDateTime earliest = rows.isEmpty() ? null : rows.getFirst().expiresAt();
        int scanned = 0;
        int deleted = 0;
        int protectedCount = 0;
        int alreadyGone = 0;
        Cursor next = after;
        for (Candidate candidate : rows.subList(0, Math.min(limit, rows.size()))) {
            checkpoint.run();
            scanned++;
            try {
                Deletion result = bounded(() -> deleteExecution(candidate.id(), cutoff, preview));
                if (result == Deletion.DELETED) deleted++;
                else if (result == Deletion.PROTECTED) protectedCount++;
                else alreadyGone++;
                next = new Cursor(candidate.expiresAt(), candidate.id());
            } catch (RuntimeException failure) {
                Throwable cause = failure instanceof org.springframework.dao.DataAccessException dataAccess
                        ? dataAccess.getMostSpecificCause()
                        : failure.getCause();
                String sqlState = cause instanceof java.sql.SQLException sql ? sql.getSQLState() : null;
                log.warn(
                        "Retention candidate failed executionId={} type={} sqlState={}",
                        candidate.id(),
                        failure.getClass().getSimpleName(),
                        sqlState);
                // Keep the cursor before the failed candidate so the next run sees it again.
                return new Page(new Batch(scanned, deleted, protectedCount, alreadyGone, 1, next, true), earliest);
            }
        }
        return new Page(
                new Batch(scanned, deleted, protectedCount, alreadyGone, 0, next, rows.size() > limit), earliest);
    }

    private List<Candidate> candidates(Cursor after, int limit, LocalDateTime cutoff) {
        var args = new ArrayList<Object>();
        args.add(cutoff);
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.id());
        args.add(limit + 1);
        return jdbc.query(
                """
                SELECT id,expires_at FROM (
                    SELECT id,
                           CASE WHEN (retention_snapshot_json::jsonb->>'executionDays') ~ '^[0-9]{1,4}$'
                                  AND (retention_snapshot_json::jsonb->>'executionDays')::int BETWEEN 1 AND 3650
                                THEN finished_at
                                     +(retention_snapshot_json::jsonb->>'executionDays')::int*INTERVAL '1 day'
                           END AS expires_at
                    FROM job_execution WHERE finished_at IS NOT NULL
                ) candidates
                WHERE expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """,
                (rs, row) -> new Candidate(
                        rs.getLong("id"), rs.getTimestamp("expires_at").toLocalDateTime()),
                args.toArray());
    }

    private <T> T bounded(Supplier<T> action) {
        return transactions.execute(status -> {
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            return action.get();
        });
    }

    private Deletion deleteExecution(long id, LocalDateTime cutoff, boolean preview) {

        Parents parents = lockParents(id);
        if (parents == null) return Deletion.ALREADY_GONE;
        JobExecution execution = parents.execution();
        if (!expired(execution, cutoff) || protectedExecution(parents, cutoff)) return Deletion.PROTECTED;
        if (preview) return Deletion.DELETED;
        audit.append(
                0,
                parents.definition().getOwnerNamespace(),
                "EXECUTION",
                Long.toString(id),
                "RETENTION_DELETE",
                (long) execution.getVersion(),
                null,
                null,
                Map.of(
                        "reasonCode",
                        "FROZEN_RETENTION_EXPIRED",
                        "executionId",
                        Long.toString(id),
                        "changedFields",
                        List.of("logs", "releasedPermits", "attempts", "execution")),
                JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650));
        JobRetentionParticipant participant =
                participants.get(parents.definition().getOwnerNamespace());
        if (participant != null) participant.detachExecution(execution);
        // Durable request identities outlive details, including permanent manual request windows.
        jdbc.update("""
                    UPDATE job_dedup
                    SET execution_id=NULL,version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE execution_id=?
                    """, id);
        jdbc.update("""
                    UPDATE job_execution
                    SET retry_of_execution_id=NULL,version=version+1,
                        update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE retry_of_execution_id=?
                    """, id);
        jdbc.update("DELETE FROM job_run_log WHERE execution_id=?", id);
        jdbc.update("DELETE FROM job_permit WHERE execution_id=? AND state='RELEASED'", id);
        // A DELETED artifact means the storage adapter already confirmed remote absence.
        jdbc.update("DELETE FROM job_artifact WHERE execution_id=? AND state='DELETED'", id);
        jdbc.update("DELETE FROM job_attempt WHERE execution_id=?", id);
        if (jdbc.update("DELETE FROM job_execution WHERE id=?", id) != 1)
            throw new IllegalStateException("Execution retention lost its locked parent");
        return Deletion.DELETED;
    }

    private boolean protectedExecution(Parents parents, LocalDateTime cutoff) {
        JobExecution execution = parents.execution();
        long id = execution.getId();
        if (!TERMINAL.contains(execution.getState())
                || Boolean.TRUE.equals(execution.getHasPendingEffects())
                || "OPEN".equals(execution.getLogState())) return true;
        String namespace = parents.definition().getOwnerNamespace();
        JobRetentionParticipant participant = participants.get(namespace);
        if (!"system".equals(namespace) && participant == null) return true;
        if (participant != null && participant.protectsExecution(execution)) return true;
        if (exists("SELECT 1 FROM job_attempt WHERE execution_id=? AND state IN ('RUNNING','UNKNOWN')", id)
                || exists("SELECT 1 FROM job_permit WHERE execution_id=? AND state<>'RELEASED'", id)
                || exists("SELECT 1 FROM job_artifact WHERE execution_id=? AND state<>'DELETED'", id)
                || exists(
                        "SELECT 1 FROM job_run_log WHERE execution_id=? AND (expires_at IS NULL OR expires_at>?)",
                        id,
                        cutoff)
                || exists(
                        "SELECT 1 FROM job_trigger WHERE type='FIXED_DELAY' AND delay_pending=TRUE AND last_execution_ref=?",
                        Long.toString(id))) return true;
        return exists("""
                SELECT 1 FROM job_outbox o
                WHERE o.aggregate_type='JOB_EXECUTION' AND o.aggregate_id=?
                  AND (o.state NOT IN ('SENT','PARTIAL') OR o.finished_at IS NULL
                       OR EXISTS(SELECT 1 FROM job_event_delivery d
                                 WHERE d.event_id=o.event_id
                                   AND d.state NOT IN ('SUCCEEDED','FAILED_FINAL','SKIPPED'))
                       OR EXISTS(SELECT 1 FROM job_alert_bucket b
                                 WHERE b.first_event_id=o.event_id AND b.state='OPEN'))
                """, id);
    }

    private Parents lockParents(long id) {
        JobExecution hint = one(JobExecution.class, "SELECT * FROM job_execution WHERE id=?", id);
        if (hint == null) return null;
        JobExecutionKernel kernel = kernels.getObject();
        kernel.lockCommandCoordination(hint);
        JobDefinition definition =
                one(JobDefinition.class, "SELECT * FROM job_definition WHERE id=? FOR UPDATE", hint.getDefinitionId());
        if (definition == null) return null;
        kernel.lockCommandTrigger(hint);
        JobOwnerPolicy owner = owners.get(definition.getOwnerNamespace());
        if (owner == null && !"system".equals(definition.getOwnerNamespace()))
            throw new IllegalStateException("Retention owner is unavailable");
        if (owner != null) owner.lockExecutionParents(kernel.identityContext(hint));
        JobExecution execution = one(JobExecution.class, "SELECT * FROM job_execution WHERE id=? FOR UPDATE", id);
        return execution == null ? null : new Parents(definition, execution);
    }

    private boolean expired(JobExecution execution, LocalDateTime cutoff) {
        Map<String, Object> policy = json.readValue(execution.getRetentionSnapshotJson(), OBJECT);
        int days = JobPolicyRules.integer(policy, "executionDays", 0, 3650);
        return days > 0
                && execution.getFinishedAt() != null
                && !execution.getFinishedAt().plusDays(days).isAfter(cutoff);
    }

    private boolean exists(String query, Object... args) {
        return !jdbc.queryForList(query, args).isEmpty();
    }

    private <T> T one(Class<T> type, String query, Object... args) {
        List<T> rows = jdbc.query(query, BeanPropertyRowMapper.newInstance(type), args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }
}
