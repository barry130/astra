package com.astral.job.retention;

import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.job.api.JobRetentionParticipant;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Independent ledgers are actually deleted; a protected execution does not freeze unrelated completed records. */
@Service
public final class JobRetentionLedgerService {
    private static final Logger LOG = LoggerFactory.getLogger(JobRetentionLedgerService.class);
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED");
    private static final Map<String, String> ROW_SQL = Map.ofEntries(
            Map.entry("job_run_log", "SELECT * FROM job_run_log WHERE id=?"),
            Map.entry("job_permit", "SELECT * FROM job_permit WHERE id=?"),
            Map.entry("job_dedup", "SELECT * FROM job_dedup WHERE id=?"),
            Map.entry("job_command_receipt", "SELECT * FROM job_command_receipt WHERE id=?"),
            Map.entry("job_event_delivery", "SELECT * FROM job_event_delivery WHERE id=?"),
            Map.entry("job_outbox", "SELECT * FROM job_outbox WHERE id=?"),
            Map.entry("job_dependency_subscription", "SELECT * FROM job_dependency_subscription WHERE id=?"),
            Map.entry("job_audit_event", "SELECT * FROM job_audit_event WHERE id=?"),
            Map.entry("job_circuit", "SELECT * FROM job_circuit WHERE id=?"));
    private static final Map<String, String> ROW_LOCK_SQL = Map.ofEntries(
            Map.entry("job_run_log", "SELECT * FROM job_run_log WHERE id=? FOR UPDATE"),
            Map.entry("job_permit", "SELECT * FROM job_permit WHERE id=? FOR UPDATE"),
            Map.entry("job_dedup", "SELECT * FROM job_dedup WHERE id=? FOR UPDATE"),
            Map.entry("job_command_receipt", "SELECT * FROM job_command_receipt WHERE id=? FOR UPDATE"),
            Map.entry("job_event_delivery", "SELECT * FROM job_event_delivery WHERE id=? FOR UPDATE"),
            Map.entry("job_outbox", "SELECT * FROM job_outbox WHERE id=? FOR UPDATE"),
            Map.entry("job_dependency_subscription", "SELECT * FROM job_dependency_subscription WHERE id=? FOR UPDATE"),
            Map.entry("job_audit_event", "SELECT * FROM job_audit_event WHERE id=? FOR UPDATE"),
            Map.entry("job_circuit", "SELECT * FROM job_circuit WHERE id=? FOR UPDATE"));
    private static final Map<String, String> ERASE_SQL = Map.ofEntries(
            Map.entry("job_run_log", "DELETE FROM job_run_log WHERE id=?"),
            Map.entry("job_permit", "DELETE FROM job_permit WHERE id=?"),
            Map.entry("job_dedup", "DELETE FROM job_dedup WHERE id=?"),
            Map.entry("job_command_receipt", "DELETE FROM job_command_receipt WHERE id=?"),
            Map.entry("job_event_delivery", "DELETE FROM job_event_delivery WHERE id=?"),
            Map.entry("job_outbox", "DELETE FROM job_outbox WHERE id=?"),
            Map.entry("job_dependency_subscription", "DELETE FROM job_dependency_subscription WHERE id=?"),
            Map.entry("job_audit_event", "DELETE FROM job_audit_event WHERE id=?"));

    public enum Ledger {
        LOGS,
        RELEASED_PERMITS,
        MANUAL_DEDUP,
        COMMAND_RECEIPTS,
        DEPENDENCY_RECEIPTS,
        DELIVERIES,
        OUTBOX,
        CLOSED_SUBSCRIPTIONS,
        AUDIT
    }

    public record Cursor(LocalDateTime expiresAt, long id) {
        public Cursor {
            if (expiresAt == null || id < 1) throw new IllegalArgumentException("Invalid ledger cursor");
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

    private record Candidate(long id, LocalDateTime expiry) {}

    private enum Outcome {
        DELETED,
        PROTECTED,
        GONE
    }

    private final JdbcTemplate jdbc;
    private final JobRetentionLocks locks;
    private final Map<String, JobRetentionParticipant> participants;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    public JobRetentionLedgerService(
            JdbcTemplate jdbc,
            JobRetentionLocks locks,
            List<JobRetentionParticipant> participants,
            JobAuditService audit,
            JobSettingsService settings,
            JsonMapper json,
            PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.participants = participants.stream()
                .collect(Collectors.toUnmodifiableMap(JobRetentionParticipant::namespace, Function.identity()));
        this.audit = audit;
        this.settings = settings;
        this.json = json;
        transactions = new JobTransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setTimeout(5);
    }

    public List<String> phases() {
        List<String> result = new ArrayList<>();
        for (Ledger ledger : Ledger.values()) result.add(ledger.name());
        participants.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            for (String ledger : entry.getValue().ledgers()) result.add("PLUGIN:" + entry.getKey() + ":" + ledger);
        });
        return List.copyOf(result);
    }

    public Batch page(String phase, Cursor after, int limit, boolean preview, Runnable checkpoint) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Ledger retention requires no ambient transaction");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Ledger retention batch must be [1,1000]");
        Objects.requireNonNull(checkpoint, "checkpoint");
        checkpoint.run();
        if (phase.startsWith("PLUGIN:")) {
            String[] parts = phase.split(":", 3);
            JobRetentionParticipant participant = participants.get(parts[1]);
            if (participant == null || !participant.ledgers().contains(parts[2]))
                throw new IllegalArgumentException("Unknown plugin ledger");
            var batch = participant.cleanupLedger(
                    parts[2],
                    after == null ? null : new JobRetentionParticipant.Cursor(after.expiresAt(), after.id()),
                    limit,
                    preview,
                    checkpoint);
            return new Batch(
                    batch.scanned(),
                    batch.deleted(),
                    batch.protectedCount(),
                    batch.alreadyGone(),
                    batch.failed(),
                    batch.nextCursor() == null
                            ? null
                            : new Cursor(
                                    batch.nextCursor().expiresAt(),
                                    batch.nextCursor().id()),
                    batch.hasMore());
        }
        Ledger ledger = Ledger.valueOf(phase);
        LocalDateTime cutoff = bounded(this::now);
        List<Candidate> candidates = bounded(() -> candidates(ledger, after, limit, cutoff));
        int scanned = 0, deleted = 0, protectedCount = 0, gone = 0;
        Cursor next = after;
        for (Candidate candidate : candidates.subList(0, Math.min(limit, candidates.size()))) {
            checkpoint.run();
            scanned++;
            try {
                Outcome result = bounded(() -> remove(ledger, candidate.id(), cutoff, preview));
                if (result == Outcome.DELETED) deleted++;
                else if (result == Outcome.PROTECTED) protectedCount++;
                else gone++;
                next = new Cursor(candidate.expiry(), candidate.id());
            } catch (RuntimeException failure) {
                LOG.warn(
                        "Retention ledger candidate deferred phase={} id={} cause={}",
                        ledger,
                        candidate.id(),
                        failure.getClass().getSimpleName());
                return new Batch(scanned, deleted, protectedCount, gone, 1, next, true);
            }
        }
        return new Batch(scanned, deleted, protectedCount, gone, 0, next, candidates.size() > limit);
    }

    private List<Candidate> candidates(Ledger ledger, Cursor after, int limit, LocalDateTime cutoff) {
        List<Object> args = new ArrayList<>();
        args.add(cutoff);
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.id());
        args.add(limit + 1);
        return jdbc.query(
                candidateSql(ledger),
                (rs, n) -> new Candidate(
                        rs.getLong("id"), rs.getTimestamp("expires_at").toLocalDateTime()),
                args.toArray());
    }

    private static String candidateSql(Ledger ledger) {
        return switch (ledger) {
            case LOGS -> """
                    SELECT id,expires_at FROM (SELECT id,expires_at FROM job_run_log) retained
                    WHERE expires_at IS NOT NULL AND expires_at<=?
                      AND (CAST(? AS timestamp) IS NULL
                           OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                    ORDER BY expires_at,id LIMIT ?
                    """;
            case RELEASED_PERMITS -> """
                SELECT id,expires_at FROM (
                    SELECT p.id,
                           CASE WHEN (e.retention_snapshot_json::jsonb->>'logDays') ~ '^[0-9]{1,4}$'
                                  AND (e.retention_snapshot_json::jsonb->>'logDays')::int BETWEEN 1 AND 3650
                                THEN e.finished_at
                                     +(e.retention_snapshot_json::jsonb->>'logDays')::int*INTERVAL '1 day'
                           END AS expires_at
                    FROM job_permit p JOIN job_execution e ON e.id=p.execution_id
                    WHERE p.state='RELEASED'
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case MANUAL_DEDUP -> """
                SELECT id,expires_at FROM (
                    SELECT id,window_expires_at AS expires_at FROM job_dedup WHERE kind='MANUAL'
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case COMMAND_RECEIPTS -> """
                SELECT id,expires_at FROM (
                    SELECT id,expires_at FROM job_command_receipt WHERE state<>'PENDING'
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case DEPENDENCY_RECEIPTS -> """
                SELECT id,expires_at FROM (
                    SELECT d.id,d.create_time AS expires_at FROM job_dedup d
                    WHERE d.kind='DEPENDENCY'
                      AND NOT EXISTS(SELECT 1 FROM job_outbox o
                                     WHERE o.event_id=split_part(d.execution_key,':',4))
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case DELIVERIES -> """
                SELECT id,expires_at FROM (SELECT id,expires_at FROM job_event_delivery) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case OUTBOX -> """
                SELECT id,expires_at FROM (SELECT id,expires_at FROM job_outbox) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case CLOSED_SUBSCRIPTIONS -> """
                SELECT id,expires_at FROM (
                    SELECT id,effective_to AS expires_at FROM job_dependency_subscription
                    WHERE effective_to IS NOT NULL
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
            case AUDIT -> """
                SELECT id,expires_at FROM (SELECT id,expires_at FROM job_audit_event) retained
                WHERE expires_at IS NOT NULL AND expires_at<=?
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """;
        };
    }

    private static String remainingSql(Ledger ledger) {
        return switch (ledger) {
            case LOGS -> """
                SELECT COUNT(*) FROM (SELECT id,expires_at FROM job_run_log) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case RELEASED_PERMITS -> """
                SELECT COUNT(*) FROM (
                    SELECT p.id,
                           CASE WHEN (e.retention_snapshot_json::jsonb->>'logDays') ~ '^[0-9]{1,4}$'
                                  AND (e.retention_snapshot_json::jsonb->>'logDays')::int BETWEEN 1 AND 3650
                                THEN e.finished_at
                                     +(e.retention_snapshot_json::jsonb->>'logDays')::int*INTERVAL '1 day'
                           END AS expires_at
                    FROM job_permit p JOIN job_execution e ON e.id=p.execution_id
                    WHERE p.state='RELEASED'
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case MANUAL_DEDUP -> """
                SELECT COUNT(*) FROM (
                    SELECT id,window_expires_at AS expires_at FROM job_dedup WHERE kind='MANUAL'
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case COMMAND_RECEIPTS -> """
                SELECT COUNT(*) FROM (
                    SELECT id,expires_at FROM job_command_receipt WHERE state<>'PENDING'
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case DEPENDENCY_RECEIPTS -> """
                SELECT COUNT(*) FROM (
                    SELECT d.id,d.create_time AS expires_at FROM job_dedup d
                    WHERE d.kind='DEPENDENCY'
                      AND NOT EXISTS(SELECT 1 FROM job_outbox o
                                     WHERE o.event_id=split_part(d.execution_key,':',4))
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case DELIVERIES -> """
                SELECT COUNT(*) FROM (SELECT id,expires_at FROM job_event_delivery) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case OUTBOX -> """
                SELECT COUNT(*) FROM (SELECT id,expires_at FROM job_outbox) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case CLOSED_SUBSCRIPTIONS -> """
                SELECT COUNT(*) FROM (
                    SELECT id,effective_to AS expires_at FROM job_dependency_subscription
                    WHERE effective_to IS NOT NULL
                ) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
            case AUDIT -> """
                SELECT COUNT(*) FROM (SELECT id,expires_at FROM job_audit_event) retained
                WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                """;
        };
    }

    public long remainingDue(String phase) {
        if (phase.startsWith("PLUGIN:")) {
            String[] parts = phase.split(":", 3);
            JobRetentionParticipant participant = participants.get(parts[1]);
            if (participant == null) throw new IllegalArgumentException("Unknown retention participant");
            return participant.remainingDue(parts[2]);
        }
        if ("ARTIFACTS".equals(phase)) return bounded(() -> jdbc.queryForObject("""
                    SELECT COUNT(*) FROM job_artifact
                    WHERE state<>'DELETED'
                      AND ((expires_at IS NOT NULL
                            AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                           OR (state IN ('UPLOADING','DELETING')
                               AND create_time<CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - INTERVAL '1 hour'))
                    """, Long.class));
        return bounded(() -> jdbc.queryForObject(remainingSql(Ledger.valueOf(phase)), Long.class));
    }

    private Outcome remove(Ledger ledger, long id, LocalDateTime cutoff, boolean preview) {
        return switch (ledger) {
            case LOGS, RELEASED_PERMITS -> removeExecutionChild(ledger, id, cutoff, preview);
            case MANUAL_DEDUP, DEPENDENCY_RECEIPTS -> removeDedup(ledger, id, cutoff, preview);
            case COMMAND_RECEIPTS -> removeReceipt(id, cutoff, preview);
            case DELIVERIES -> removeDelivery(id, cutoff, preview);
            case OUTBOX -> removeOutbox(id, cutoff, preview);
            case CLOSED_SUBSCRIPTIONS -> removeSubscription(id, cutoff, preview);
            case AUDIT -> removeAudit(id, cutoff, preview);
        };
    }

    private Outcome removeExecutionChild(Ledger ledger, long id, LocalDateTime cutoff, boolean preview) {
        String table = ledger == Ledger.LOGS ? "job_run_log" : "job_permit";
        Map<String, Object> hint = row(table, id, false);
        if (hint == null) return Outcome.GONE;
        var parents = locks.execution(number(hint, "execution_id"));
        if (parents == null) return Outcome.PROTECTED;
        Map<String, Object> row = row(table, id, true);
        if (row == null) return Outcome.GONE;
        JobRetentionParticipant participant =
                participants.get(parents.definition().getOwnerNamespace());
        if (live(parents.execution())
                || "OPEN".equals(parents.execution().getLogState())
                || participant != null && participant.protectsExecution(parents.execution())) return Outcome.PROTECTED;
        if (ledger == Ledger.LOGS && !due(row.get("expires_at"), cutoff)
                || ledger == Ledger.RELEASED_PERMITS && !"RELEASED".equals(row.get("state"))) return Outcome.PROTECTED;
        return erase(table, id, preview);
    }

    private Outcome removeDedup(Ledger ledger, long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row("job_dedup", id, false);
        if (hint == null) return Outcome.GONE;
        long definitionId;
        String eventId = null;
        if (ledger == Ledger.MANUAL_DEDUP) {
            String identity = text(hint, "request_identity");
            String[] split = identity.split(":", 3);
            if (split.length != 3 || !"MANUAL".equals(split[0])) return Outcome.PROTECTED;
            definitionId = Long.parseLong(split[1]);
        } else {
            String[] split = text(hint, "execution_key").split(":", 4);
            if (split.length != 4 || !"DEPENDENCY".equals(split[0])) return Outcome.PROTECTED;
            List<Long> definitions = jdbc.queryForList(
                    "SELECT definition_id FROM job_trigger WHERE id=?", Long.class, Long.parseLong(split[1]));
            if (definitions.isEmpty()) return Outcome.PROTECTED;
            definitionId = definitions.getFirst();
            eventId = split[3];
        }
        JobDefinition definition = locks.definition(definitionId);
        if (definition == null) return Outcome.PROTECTED;
        JobExecution execution =
                hint.get("execution_id") == null ? null : execution(number(hint, "execution_id"), true);
        Map<String, Object> row = row("job_dedup", id, true);
        if (row == null) return Outcome.GONE;
        JobRetentionParticipant participant = participants.get(definition.getOwnerNamespace());
        if (execution != null && (live(execution) || participant != null && participant.protectsExecution(execution)))
            return Outcome.PROTECTED;
        if (row.get("protected_until") != null && !due(row.get("protected_until"), cutoff)) return Outcome.PROTECTED;
        if (ledger == Ledger.MANUAL_DEDUP && !due(row.get("window_expires_at"), cutoff)) return Outcome.PROTECTED;
        if (eventId != null
                && (exists("SELECT 1 FROM job_outbox WHERE event_id=?", eventId)
                        || exists("SELECT 1 FROM job_event_delivery WHERE event_id=?", eventId)))
            return Outcome.PROTECTED;
        return erase("job_dedup", id, preview);
    }

    private Outcome removeReceipt(long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row("job_command_receipt", id, false);
        if (hint == null) return Outcome.GONE;
        String namespace = text(hint, "namespace");
        locks.namespace(namespace);
        String kind = text(hint, "command_kind"), target = text(hint, "target_ref");
        Object plannedExecution = object(hint.get("result_json")).get("executionId");
        if ("RETENTION_HISTORY".equals(kind) && plannedExecution != null && numeric(plannedExecution.toString())) {
            var parents = locks.execution(Long.parseLong(plannedExecution.toString()));
            if (parents != null && live(parents.execution())) return Outcome.PROTECTED;
        }
        if ("DELIVERY_REPLAY".equals(kind) && numeric(target)) {
            Map<String, Object> delivery = row("job_event_delivery", Long.parseLong(target), false);
            if (delivery != null) {
                Map<String, Object> event = event(text(delivery, "event_id"), false);
                if (event != null && !lockEventParents(event)) return Outcome.PROTECTED;
                event(text(delivery, "event_id"), true);
                row("job_event_delivery", Long.parseLong(target), true);
                if (!Set.of("SUCCEEDED", "FAILED_FINAL", "SKIPPED").contains(text(delivery, "state"))
                        || quotaPending(delivery)) return Outcome.PROTECTED;
            }
        } else if ("CIRCUIT_RESET".equals(kind) && numeric(target)) {
            Map<String, Object> circuit = row("job_circuit", Long.parseLong(target), false);
            if (circuit != null) {
                if (circuit.get("definition_id") != null) locks.definition(number(circuit, "definition_id"));
                else if (!"system".equals(namespace)) return Outcome.PROTECTED;
                jdbc.queryForList(
                        "SELECT id FROM job_resource WHERE resource_key=? FOR UPDATE",
                        Long.class,
                        "circuit:" + text(circuit, "circuit_key") + ":probe");
                row("job_circuit", Long.parseLong(target), true);
            }
        } else if ("system".equals(namespace) && numeric(target)) {
            JobExecution targetExecution = execution(Long.parseLong(target), false);
            if (targetExecution != null) {
                var parents = locks.execution(targetExecution.getId());
                if (parents != null && live(parents.execution())) return Outcome.PROTECTED;
            }
        } else if (!"system".equals(namespace)) {
            JobRetentionParticipant participant = participants.get(namespace);
            if (participant == null || participant.protectsCommandReceipt(hint)) return Outcome.PROTECTED;
        }
        Map<String, Object> row = row("job_command_receipt", id, true);
        if (row == null) return Outcome.GONE;
        if ("PENDING".equals(row.get("state")) || !due(row.get("expires_at"), cutoff)) return Outcome.PROTECTED;
        return erase("job_command_receipt", id, preview);
    }

    private Outcome removeDelivery(long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row("job_event_delivery", id, false);
        if (hint == null) return Outcome.GONE;
        Map<String, Object> event = event(text(hint, "event_id"), false);
        if (event == null) return Outcome.PROTECTED;
        if (!lockEventParents(event)) return Outcome.PROTECTED;
        event(text(hint, "event_id"), true);
        Map<String, Object> row = row("job_event_delivery", id, true);
        if (row == null) return Outcome.GONE;
        if (!due(row.get("expires_at"), cutoff)
                || !Set.of("SUCCEEDED", "FAILED_FINAL", "SKIPPED").contains(text(row, "state"))
                || quotaPending(row)) return Outcome.PROTECTED;
        if (openAlert(text(row, "event_id"))) return Outcome.PROTECTED;
        return erase("job_event_delivery", id, preview);
    }

    private Outcome removeOutbox(long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row("job_outbox", id, false);
        if (hint == null) return Outcome.GONE;
        if (!lockEventParents(hint)) return Outcome.PROTECTED;
        Map<String, Object> row = row("job_outbox", id, true);
        if (row == null) return Outcome.GONE;
        String eventId = text(row, "event_id");
        if (!due(row.get("expires_at"), cutoff)
                || !Set.of("SENT", "PARTIAL").contains(text(row, "state"))
                || row.get("finished_at") == null
                || openAlert(eventId)) return Outcome.PROTECTED;
        if (exists("SELECT 1 FROM job_event_delivery WHERE event_id=?", eventId)) return Outcome.PROTECTED;
        // Dependency receipts are removed in their own phase only after the source event is no longer retained.
        return erase("job_outbox", id, preview);
    }

    private Outcome removeSubscription(long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row("job_dependency_subscription", id, false);
        if (hint == null) return Outcome.GONE;
        List<Long> definitions = jdbc.queryForList(
                "SELECT definition_id FROM job_trigger WHERE id=?", Long.class, number(hint, "trigger_id"));
        if (definitions.isEmpty()) return Outcome.PROTECTED;
        if (locks.definition(definitions.getFirst()) == null) return Outcome.PROTECTED;
        Map<String, Object> row = row("job_dependency_subscription", id, true);
        if (row == null) return Outcome.GONE;
        if (!due(row.get("effective_to"), cutoff)) return Outcome.PROTECTED;
        String prefix = "DEPENDENCY:" + text(row, "trigger_id") + ":" + text(row, "subscription_version") + ":";
        if (exists("SELECT 1 FROM job_dedup WHERE kind='DEPENDENCY' AND execution_key LIKE ?", prefix + "%"))
            return Outcome.PROTECTED;
        if (exists(
                "SELECT 1 FROM job_outbox o CROSS JOIN LATERAL jsonb_array_elements(COALESCE(o.payload_json::jsonb->'dependencyRecipients','[]'::jsonb)) receiver WHERE receiver->>'triggerId'=? AND receiver->>'subscriptionVersion'=?",
                text(row, "trigger_id"),
                text(row, "subscription_version"))) return Outcome.PROTECTED;
        if (exists(
                "SELECT 1 FROM job_event_delivery WHERE kind='DEPENDENCY' AND target_snapshot_json::jsonb->>'triggerId'=? AND target_snapshot_json::jsonb->>'subscriptionVersion'=?",
                text(row, "trigger_id"),
                text(row, "subscription_version"))) return Outcome.PROTECTED;
        return erase("job_dependency_subscription", id, preview);
    }

    private Outcome removeAudit(long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row("job_audit_event", id, false);
        if (hint == null) return Outcome.GONE;
        String namespace = text(hint, "namespace");
        locks.namespace(namespace);
        if ("EXECUTION".equals(hint.get("target_type")) && numeric(text(hint, "target_ref"))) {
            var parents = locks.execution(Long.parseLong(text(hint, "target_ref")));
            if (parents != null && live(parents.execution())) return Outcome.PROTECTED;
        }
        if (!"system".equals(namespace)) {
            JobRetentionParticipant participant = participants.get(namespace);
            if (participant == null || participant.protectsAudit(hint)) return Outcome.PROTECTED;
        }
        Map<String, Object> summary = object(hint.get("change_summary_json"));
        Object executionId = summary.get("executionId");
        if (executionId != null && numeric(executionId.toString())) {
            JobExecution execution = execution(Long.parseLong(executionId.toString()), false);
            if (execution != null && live(execution)) return Outcome.PROTECTED;
        }
        String evidence = Objects.toString(hint.get("evidence_refs"), "");
        if (!evidence.isBlank() && !"[]".equals(evidence)) {
            if (exists(
                    "SELECT 1 FROM job_execution WHERE state NOT IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED') AND POSITION('execution:'||id::text IN ?)>0",
                    evidence)) return Outcome.PROTECTED;
            if (exists(
                    "SELECT 1 FROM job_artifact a JOIN job_execution e ON e.id=a.execution_id WHERE e.state NOT IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED') AND POSITION('artifact:'||a.id::text IN ?)>0",
                    evidence)) return Outcome.PROTECTED;
        }
        Map<String, Object> row = row("job_audit_event", id, true);
        if (row == null) return Outcome.GONE;
        if (!due(row.get("expires_at"), cutoff)) return Outcome.PROTECTED;
        return erase("job_audit_event", id, preview);
    }

    private boolean lockEventParents(Map<String, Object> event) {
        if ("JOB_EXECUTION".equals(event.get("aggregate_type"))) {
            JobExecution source = execution(number(event, "aggregate_id"), false);
            if (source != null) {
                var parents = locks.execution(source.getId());
                if (parents == null || live(parents.execution())) return false;
                JobRetentionParticipant participant =
                        participants.get(parents.definition().getOwnerNamespace());
                return participant == null || !participant.protectsExecution(parents.execution());
            }
        }
        List<JobRetentionParticipant> aggregateOwners = participants.values().stream()
                .filter(participant -> participant.ownsOutboxType(text(event, "aggregate_type")))
                .toList();
        if (aggregateOwners.size() > 1) throw new IllegalStateException("Ambiguous retention aggregate ownership");
        if (aggregateOwners.size() == 1) return !aggregateOwners.getFirst().protectsOutbox(event);
        Map<String, Object> payload = object(event.get("payload_json"));
        Object definitionId = payload.get("definitionId");
        if (definitionId != null && numeric(definitionId.toString()))
            return locks.definition(Long.parseLong(definitionId.toString())) != null;
        if ("JOB_EXECUTION".equals(event.get("aggregate_type"))) {
            var parents = locks.execution(number(event, "aggregate_id"));
            return parents != null;
        }
        Object namespace = payload.get("ownerNamespace");
        if (namespace instanceof String ns && !ns.isBlank()) {
            locks.namespace(ns);
            return "system".equals(ns);
        }
        return false;
    }

    private Outcome erase(String table, long id, boolean preview) {
        if (preview) return Outcome.DELETED;
        String sql = ERASE_SQL.get(table);
        if (sql == null) throw new IllegalArgumentException("Unknown retention table");
        int changed = jdbc.update(sql, id);
        if (changed != 1) throw new IllegalStateException("Retention lost its locked ledger row");
        return Outcome.DELETED;
    }

    private boolean live(JobExecution execution) {
        if (!TERMINAL.contains(execution.getState()) || Boolean.TRUE.equals(execution.getHasPendingEffects()))
            return true;
        return exists(
                "SELECT 1 FROM job_attempt WHERE execution_id=? AND state IN ('RUNNING','UNKNOWN')", execution.getId());
    }

    private boolean openAlert(String eventId) {
        return exists(
                "SELECT 1 FROM job_alert_bucket WHERE state='OPEN' AND (first_event_id=? OR last_event_id=?)",
                eventId,
                eventId);
    }

    private boolean quotaPending(Map<String, Object> row) {
        return Set.of("RESERVED", "RELEASE_PENDING", "CONSUME_PENDING")
                .contains(Objects.toString(row.get("quota_state"), ""));
    }

    private Map<String, Object> row(String table, long id, boolean lock) {
        String sql = (lock ? ROW_LOCK_SQL : ROW_SQL).get(table);
        if (sql == null) throw new IllegalArgumentException("Unknown retention table");
        List<Map<String, Object>> rows = jdbc.queryForList(sql, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Map<String, Object> event(String eventId, boolean lock) {
        String sql = lock
                ? "SELECT * FROM job_outbox WHERE event_id=? FOR UPDATE"
                : "SELECT * FROM job_outbox WHERE event_id=?";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, eventId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private JobExecution execution(long id, boolean lock) {
        String sql =
                lock ? "SELECT * FROM job_execution WHERE id=? FOR UPDATE" : "SELECT * FROM job_execution WHERE id=?";
        List<JobExecution> rows = jdbc.query(
                sql, org.springframework.jdbc.core.BeanPropertyRowMapper.newInstance(JobExecution.class), id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private boolean exists(String sql, Object... args) {
        return !jdbc.queryForList(sql, args).isEmpty();
    }

    private static boolean due(Object value, LocalDateTime cutoff) {
        if (value == null) return false;
        LocalDateTime time =
                value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) value;
        return !time.isAfter(cutoff);
    }

    private static boolean numeric(String value) {
        return value != null && value.matches("[1-9][0-9]{0,18}");
    }

    private static long number(Map<String, Object> row, String key) {
        return Long.parseLong(row.get(key).toString());
    }

    private static String text(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }

    private Map<String, Object> object(Object value) {
        return value == null || value.toString().isBlank() ? Map.of() : json.readValue(value.toString(), OBJECT);
    }

    private <T> T bounded(Supplier<T> action) {
        return transactions.execute(status -> {
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            return action.get();
        });
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }
}
