package com.astral.checkin;

import com.astral.dao.entity.JobExecution;
import com.astral.job.api.JobRetentionParticipant;
import com.astral.job.artifact.JobArtifactService;
import com.astral.job.database.JobTransactionTemplate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Retention uses persisted ownership and local locks even while checkin is disabled; it never invokes business actions. */
@Component
public final class CheckinRetentionParticipant implements JobRetentionParticipant, JobArtifactService.ReferencePolicy {
    private static final Logger LOG = LoggerFactory.getLogger(CheckinRetentionParticipant.class);
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED");
    private static final Set<String> AUTH_TERMINAL = Set.of("VERIFIED", "FAILED", "EXPIRED", "CANCELLED");
    private static final Map<String, String> REMAINING_SQL =
            Map.of("DAILY_RESULTS", """
            SELECT COUNT(*) FROM checkin_daily_result
            WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
            """, "OPERATIONS", """
            SELECT COUNT(*) FROM checkin_operation
            WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
            """, "AUTH_TEMP", """
            SELECT COUNT(*) FROM checkin_auth_attempt
            WHERE expires_at IS NOT NULL AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
            """);
    private static final Map<String, String> CANDIDATE_SQL =
            Map.of("DAILY_RESULTS", """
            SELECT id,expires_at FROM checkin_daily_result
            WHERE expires_at IS NOT NULL AND expires_at<=?
              AND (CAST(? AS timestamp) IS NULL
                   OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
            ORDER BY expires_at,id LIMIT ?
            """, "OPERATIONS", """
            SELECT id,expires_at FROM checkin_operation
            WHERE expires_at IS NOT NULL AND expires_at<=?
              AND (CAST(? AS timestamp) IS NULL
                   OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
            ORDER BY expires_at,id LIMIT ?
            """, "AUTH_TEMP", """
            SELECT id,expires_at FROM checkin_auth_attempt
            WHERE expires_at IS NOT NULL AND expires_at<=?
              AND (CAST(? AS timestamp) IS NULL
                   OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
            ORDER BY expires_at,id LIMIT ?
            """);
    private static final Map<String, String> ROW_SQL = Map.of(
            "DAILY_RESULTS", "SELECT * FROM checkin_daily_result WHERE id=?",
            "OPERATIONS", "SELECT * FROM checkin_operation WHERE id=?",
            "AUTH_TEMP", "SELECT * FROM checkin_auth_attempt WHERE id=?");
    private static final Map<String, String> ROW_LOCK_SQL = Map.of(
            "DAILY_RESULTS", "SELECT * FROM checkin_daily_result WHERE id=? FOR UPDATE",
            "OPERATIONS", "SELECT * FROM checkin_operation WHERE id=? FOR UPDATE",
            "AUTH_TEMP", "SELECT * FROM checkin_auth_attempt WHERE id=? FOR UPDATE");
    private static final Map<String, String> DELETE_SQL = Map.of(
            "DAILY_RESULTS", "DELETE FROM checkin_daily_result WHERE id=?",
            "OPERATIONS", "DELETE FROM checkin_operation WHERE id=?",
            "AUTH_TEMP", "DELETE FROM checkin_auth_attempt WHERE id=?");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.astral.checkin.browser.CheckinBrowserRetentionExtension browserRetention;

    public CheckinRetentionParticipant(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transactions = new JobTransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setTimeout(5);
    }

    @Override
    public String namespace() {
        return "checkin";
    }

    @Override
    public void lockDefinitionParents(long definitionId) {
        requireTransaction();
        List<Map<String, Object>> accounts =
                jdbc.queryForList("SELECT id,site_id FROM checkin_account WHERE job_definition_id=?", definitionId);
        if (accounts.size() != 1) throw new IllegalStateException("Checkin retention ownership unavailable");
        Map<String, Object> hint = accounts.getFirst();
        jdbc.queryForList("SELECT id FROM checkin_site WHERE id=? FOR UPDATE", Long.class, hint.get("site_id"));
        List<Long> locked = jdbc.queryForList(
                "SELECT id FROM checkin_account WHERE id=? AND site_id=? AND job_definition_id=? FOR UPDATE",
                Long.class,
                hint.get("id"),
                hint.get("site_id"),
                definitionId);
        if (locked.size() != 1) throw new IllegalStateException("Checkin retention parent changed");
    }

    @Override
    public boolean protectsExecution(JobExecution execution) {
        requireTransaction();
        return exists(
                        "SELECT 1 FROM checkin_operation WHERE execution_id=? AND state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')",
                        execution.getId())
                || exists(
                        "SELECT 1 FROM checkin_proxy_lease WHERE execution_id=? AND state<>'RELEASED'",
                        execution.getId());
    }

    @Override
    public void detachExecution(JobExecution execution) {
        requireTransaction();
        if (protectsExecution(execution))
            throw new IllegalStateException("Checkin unresolved fact prevents retention detach");
        jdbc.update("UPDATE checkin_daily_result SET execution_id=NULL WHERE execution_id=?", execution.getId());
        jdbc.update("UPDATE checkin_operation SET execution_id=NULL WHERE execution_id=?", execution.getId());
        jdbc.update("DELETE FROM checkin_proxy_lease WHERE execution_id=? AND state='RELEASED'", execution.getId());
        // execution_ref, verified_at and first expires_at remain immutable independent ledger history.
    }

    @Override
    public boolean hasLiveReferences(JobArtifactService.Reference artifact) {
        requireTransaction();
        String reference = "artifact:" + artifact.artifactId();
        String numeric = Long.toString(artifact.artifactId());
        return exists("""
                        SELECT 1 FROM checkin_operation
                        WHERE (execution_id=? OR execution_ref=?)
                          AND (state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')
                               OR expires_at IS NULL
                               OR expires_at>CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                          AND (POSITION(? IN COALESCE(evidence_json,''))>0
                               OR evidence_json::jsonb->>'artifactId'=?)
                        """, artifact.executionId(), Long.toString(artifact.executionId()), reference, numeric)
                || exists("""
                        SELECT 1 FROM checkin_daily_result
                        WHERE (expires_at IS NULL
                               OR expires_at>CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                          AND (execution_id=? OR execution_ref=?)
                          AND (POSITION(? IN evidence_json)>0
                               OR evidence_json::jsonb->>'artifactId'=?)
                        """, artifact.executionId(), Long.toString(artifact.executionId()), reference, numeric);
    }

    @Override
    public List<String> ledgers() {
        return browserRetention == null
                ? List.of("DAILY_RESULTS", "OPERATIONS", "AUTH_TEMP")
                : List.of(
                        "DAILY_RESULTS",
                        "OPERATIONS",
                        "AUTH_TEMP",
                        com.astral.checkin.browser.CheckinBrowserRetentionExtension.LEDGER);
    }

    @Override
    public long remainingDue(String ledger) {
        if (com.astral.checkin.browser.CheckinBrowserRetentionExtension.LEDGER.equals(ledger)
                && browserRetention != null) return browserRetention.remainingDue();
        return bounded(() -> jdbc.queryForObject(remainingSql(ledger), Long.class));
    }

    @Override
    public Batch cleanupLedger(String ledger, Cursor after, int limit, boolean preview, Runnable checkpoint) {
        if (com.astral.checkin.browser.CheckinBrowserRetentionExtension.LEDGER.equals(ledger)
                && browserRetention != null) return browserRetention.cleanup(after, limit, preview, checkpoint);
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Plugin retention pages require no ambient transaction");
        if (limit < 1 || limit > 1000 || !ledgers().contains(ledger))
            throw new IllegalArgumentException("Invalid plugin retention page");
        checkpoint.run();
        LocalDateTime cutoff = bounded(this::now);
        List<Object> args = new ArrayList<>();
        args.add(cutoff);
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.id());
        args.add(limit + 1);
        List<Map<String, Object>> candidates = bounded(() -> jdbc.queryForList(candidateSql(ledger), args.toArray()));
        int scanned = 0, deleted = 0, protectedCount = 0, gone = 0;
        Cursor next = after;
        for (Map<String, Object> candidate : candidates.subList(0, Math.min(limit, candidates.size()))) {
            checkpoint.run();
            scanned++;
            long id = number(candidate, "id");
            try {
                int result = bounded(() -> remove(ledger, id, cutoff, preview));
                if (result == 1) deleted++;
                else if (result == 0) protectedCount++;
                else gone++;
                next = new Cursor(time(candidate.get("expires_at")), id);
            } catch (RuntimeException failure) {
                LOG.warn(
                        "Checkin retention deferred ledger={} id={} cause={}",
                        ledger,
                        id,
                        failure.getClass().getSimpleName());
                return new Batch(scanned, deleted, protectedCount, gone, 1, next, true);
            }
        }
        return new Batch(scanned, deleted, protectedCount, gone, 0, next, candidates.size() > limit);
    }

    private int remove(String ledger, long id, LocalDateTime cutoff, boolean preview) {
        Map<String, Object> hint = row(ledger, id, false);
        if (hint == null) return -1;
        if (!lockAccount(number(hint, "account_id"))) return 0;
        if (hint.get("execution_id") != null) {
            List<Map<String, Object>> executions = jdbc.queryForList(
                    "SELECT state,has_pending_effects FROM job_execution WHERE id=? FOR UPDATE",
                    hint.get("execution_id"));
            if (!executions.isEmpty()
                    && (!TERMINAL.contains(text(executions.getFirst(), "state"))
                            || Boolean.TRUE.equals(executions.getFirst().get("has_pending_effects")))) return 0;
        }
        Map<String, Object> row = row(ledger, id, true);
        if (row == null) return -1;
        if (row.get("expires_at") == null || time(row.get("expires_at")).isAfter(cutoff)) return 0;
        if ("DAILY_RESULTS".equals(ledger)) {
            if (row.get("operation_id") != null
                    && exists(
                            "SELECT 1 FROM checkin_operation WHERE operation_id=? AND state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')",
                            row.get("operation_id"))) return 0;
            if (auditReference("daily-result:" + id, cutoff)) return 0;
        } else if ("OPERATIONS".equals(ledger)) {
            if (!Set.of("CONFIRMED_SUCCESS", "CONFIRMED_FAILURE").contains(text(row, "state"))) return 0;
            if (exists("SELECT 1 FROM checkin_daily_result WHERE operation_id=?", row.get("operation_id"))
                    || auditReference("operation:" + row.get("operation_id"), cutoff)) return 0;
            if (exists(
                    "SELECT 1 FROM checkin_operation WHERE state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE') AND POSITION(? IN COALESCE(evidence_json,''))>0",
                    row.get("operation_id"))) return 0;
        } else {
            if (!AUTH_TERMINAL.contains(text(row, "state"))
                    || row.get("lease_until") != null
                            && time(row.get("lease_until")).isAfter(cutoff)) return 0;
            if (exists("SELECT 1 FROM checkin_proxy_lease WHERE auth_attempt_id=? AND state<>'RELEASED'", id)
                    || auditReference("auth-attempt:" + id, cutoff)) return 0;
            if (exists(
                    "SELECT 1 FROM job_command_receipt WHERE namespace LIKE 'checkin%' AND (state='PENDING' OR expires_at IS NULL OR expires_at>?) AND (result_json::jsonb->>'attemptId'=? OR result_json::jsonb->>'authAttemptId'=?)",
                    cutoff, Long.toString(id), Long.toString(id))) return 0;
        }
        if (preview) return 1;
        if ("AUTH_TEMP".equals(ledger))
            jdbc.update("DELETE FROM checkin_proxy_lease WHERE auth_attempt_id=? AND state='RELEASED'", id);
        if (jdbc.update(deleteSql(ledger), id) != 1)
            throw new IllegalStateException("Checkin retention lost locked ledger");
        return 1;
    }

    private boolean lockAccount(long accountId) {
        List<Map<String, Object>> hints = jdbc.queryForList("SELECT * FROM checkin_account WHERE id=?", accountId);
        Map<String, Object> hint = hints.isEmpty() ? null : hints.getFirst();
        if (hint == null) return false;
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))", "astral:job:graph:checkin");
        Object definition = hint.get("job_definition_id");
        if (definition == null) return false;
        for (long calendar : jdbc.queryForList(
                "SELECT DISTINCT calendar_id FROM job_trigger WHERE definition_id=? AND calendar_id IS NOT NULL ORDER BY calendar_id",
                Long.class,
                definition))
            jdbc.queryForList(
                    "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))", "astral:job:calendar:" + calendar);
        List<Long> definitions = jdbc.queryForList(
                "SELECT id FROM job_definition WHERE id=? AND owner_namespace='checkin' FOR UPDATE",
                Long.class,
                definition);
        if (definitions.isEmpty()) return false;
        jdbc.queryForList(
                "SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id FOR UPDATE", Long.class, definition);
        jdbc.queryForList("SELECT id FROM checkin_site WHERE id=? FOR UPDATE", Long.class, hint.get("site_id"));
        return !jdbc.queryForList(
                        "SELECT id FROM checkin_account WHERE id=? AND site_id=? AND job_definition_id=? FOR UPDATE",
                        Long.class,
                        accountId,
                        hint.get("site_id"),
                        definition)
                .isEmpty();
    }

    @Override
    public boolean protectsCommandReceipt(Map<String, Object> receipt) {
        requireTransaction();
        String kind = text(receipt, "command_kind");
        String target = text(receipt, "target_ref");
        if ("PENDING".equals(receipt.get("state"))) return true;
        if (Set.of("CANCEL", "RESOLVE", "RETRY", "CANCEL_RECONCILE").contains(kind)
                && target.matches("[1-9][0-9]{0,18}")) {
            List<Map<String, Object>> executions = jdbc.queryForList(
                    "SELECT state,has_pending_effects FROM job_execution WHERE id=?", Long.parseLong(target));
            return !executions.isEmpty()
                    && (!TERMINAL.contains(text(executions.getFirst(), "state"))
                            || Boolean.TRUE.equals(executions.getFirst().get("has_pending_effects")));
        }
        if (!target.matches("[1-9][0-9]{0,18}")) return true;
        long accountId = Long.parseLong(target);
        if (!lockAccount(accountId)) return true;
        return exists("""
                SELECT 1 FROM checkin_auth_attempt
                WHERE account_id=?
                  AND (state NOT IN ('VERIFIED','FAILED','EXPIRED','CANCELLED')
                       OR lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                """, accountId);
    }

    @Override
    public boolean protectsAudit(Map<String, Object> audit) {
        requireTransaction();
        String target = text(audit, "target_ref");
        String type = text(audit, "target_type");
        if ("EXECUTION".equals(type) && target.matches("[1-9][0-9]{0,18}"))
            return exists(
                    "SELECT 1 FROM checkin_operation WHERE execution_ref=? AND state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')",
                    target);
        if (Set.of("ACCOUNT", "CHECKIN_ACCOUNT").contains(type) && target.matches("[1-9][0-9]{0,18}")) {
            long accountId = Long.parseLong(target);
            if (!lockAccount(accountId)) return true;
            return exists(
                            "SELECT 1 FROM checkin_operation WHERE account_id=? AND state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')",
                            accountId)
                    || exists(
                            "SELECT 1 FROM checkin_auth_attempt WHERE account_id=? AND state NOT IN ('VERIFIED','FAILED','EXPIRED','CANCELLED')",
                            accountId);
        }
        String evidence = Objects.toString(audit.get("evidence_refs"), "")
                + Objects.toString(audit.get("change_summary_json"), "");
        return exists(
                "SELECT 1 FROM checkin_operation WHERE state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE') AND POSITION(operation_id IN ?)>0",
                evidence);
    }

    @Override
    public boolean ownsOutboxType(String aggregateType) {
        return "CHECKIN_ACCOUNT".equals(aggregateType);
    }

    @Override
    public boolean protectsOutbox(Map<String, Object> outbox) {
        requireTransaction();
        if (!ownsOutboxType(text(outbox, "aggregate_type"))) return true;
        long accountId = number(outbox, "aggregate_id");
        if (!lockAccount(accountId)) return true;
        return exists(
                        "SELECT 1 FROM checkin_auth_attempt WHERE account_id=? AND state NOT IN ('VERIFIED','FAILED','EXPIRED','CANCELLED')",
                        accountId)
                || exists(
                        "SELECT 1 FROM checkin_operation WHERE account_id=? AND state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')",
                        accountId);
    }

    private boolean auditReference(String reference, LocalDateTime cutoff) {
        return exists(
                "SELECT 1 FROM job_audit_event WHERE (expires_at IS NULL OR expires_at>?) AND (POSITION(? IN COALESCE(evidence_refs,''))>0 OR POSITION(? IN COALESCE(change_summary_json,''))>0)",
                cutoff,
                reference,
                reference);
    }

    private static String remainingSql(String ledger) {
        return Objects.requireNonNull(REMAINING_SQL.get(ledger), "Unknown Checkin ledger");
    }

    private static String candidateSql(String ledger) {
        return Objects.requireNonNull(CANDIDATE_SQL.get(ledger), "Unknown Checkin ledger");
    }

    private static String deleteSql(String ledger) {
        return Objects.requireNonNull(DELETE_SQL.get(ledger), "Unknown Checkin ledger");
    }

    private Map<String, Object> row(String ledger, long id, boolean lock) {
        String sql = lock ? ROW_LOCK_SQL.get(ledger) : ROW_SQL.get(ledger);
        if (sql == null) throw new IllegalArgumentException("Unknown Checkin ledger");
        List<Map<String, Object>> rows = jdbc.queryForList(sql, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private boolean exists(String sql, Object... args) {
        return !jdbc.queryForList(sql, args).isEmpty();
    }

    private static long number(Map<String, Object> row, String key) {
        return Long.parseLong(row.get(key).toString());
    }

    private static String text(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }

    private static LocalDateTime time(Object value) {
        return value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) value;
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

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Checkin retention requires caller transaction");
    }
}
