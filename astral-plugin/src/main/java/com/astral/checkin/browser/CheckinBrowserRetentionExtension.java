package com.astral.checkin.browser;

import com.astral.job.api.JobRetentionParticipant.Batch;
import com.astral.job.api.JobRetentionParticipant.Cursor;
import com.astral.job.database.JobTransactionTemplate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Delegated from the one checkin retention participant; no duplicate namespace registration. */
@Component
public final class CheckinBrowserRetentionExtension {
    public static final String LEDGER = "BROWSER_SESSION_CANDIDATES";
    private final JdbcTemplate jdbc;
    private final JobTransactionTemplate transactions;

    public CheckinBrowserRetentionExtension(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(manager);
        this.transactions.setTimeout(5);
    }

    public long remainingDue() {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM checkin_browser_session_candidate WHERE expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'",
                Long.class);
    }

    public Batch cleanup(Cursor after, int limit, boolean preview, Runnable checkpoint) {
        if (TransactionSynchronizationManager.isActualTransactionActive() || limit < 1 || limit > 1000)
            throw new IllegalArgumentException("Invalid browser retention page");
        List<Object> args = new ArrayList<>();
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.expiresAt());
        args.add(after == null ? null : after.id());
        args.add(limit + 1);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id,expires_at FROM checkin_browser_session_candidate
                WHERE expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                  AND (CAST(? AS timestamp) IS NULL
                       OR (expires_at,id)>(CAST(? AS timestamp),CAST(? AS bigint)))
                ORDER BY expires_at,id LIMIT ?
                """, args.toArray());
        int scanned = 0, deleted = 0, protectedCount = 0, gone = 0;
        Cursor next = after;
        for (var row : rows.subList(0, Math.min(limit, rows.size()))) {
            checkpoint.run();
            long id = ((Number) row.get("id")).longValue();
            int result = transactions.execute(status -> remove(id, preview));
            scanned++;
            if (result > 0) deleted++;
            else if (result == 0) protectedCount++;
            else gone++;
            Object time = row.get("expires_at");
            next = new Cursor(
                    time instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) time, id);
        }
        return new Batch(scanned, deleted, protectedCount, gone, 0, next, rows.size() > limit);
    }

    private int remove(long id, boolean preview) {
        var hints = jdbc.queryForList("SELECT * FROM checkin_browser_session_candidate WHERE id=?", id);
        if (hints.isEmpty()) return -1;
        var hint = hints.getFirst();
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(hashtextextended('astral:job:graph:checkin',0))");
        for (Long calendar : jdbc.queryForList(
                "SELECT DISTINCT calendar_id FROM job_trigger WHERE definition_id=? AND calendar_id IS NOT NULL ORDER BY calendar_id",
                Long.class,
                hint.get("definition_id")))
            jdbc.queryForList(
                    "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))", "astral:job:calendar:" + calendar);
        if (jdbc.queryForList(
                        "SELECT id FROM job_definition WHERE id=? AND owner_namespace='checkin' FOR UPDATE",
                        hint.get("definition_id"))
                .isEmpty()) return 0;
        jdbc.queryForList(
                "SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id FOR UPDATE", hint.get("definition_id"));
        var account = jdbc.queryForList("SELECT site_id FROM checkin_account WHERE id=?", hint.get("account_id"));
        if (account.isEmpty()) return 0;
        jdbc.queryForList(
                "SELECT id FROM checkin_site WHERE id=? FOR UPDATE",
                account.getFirst().get("site_id"));
        if (jdbc.queryForList(
                        "SELECT id FROM checkin_account WHERE id=? AND job_definition_id=? FOR UPDATE",
                        hint.get("account_id"),
                        hint.get("definition_id"))
                .isEmpty()) return 0;
        var executions = jdbc.queryForList(
                "SELECT state,has_pending_effects,lease_until FROM job_execution WHERE id=? FOR UPDATE",
                hint.get("execution_id"));
        if (executions.isEmpty()) return 0;
        var execution = executions.getFirst();
        if (!Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED").contains(execution.get("state"))
                || Boolean.TRUE.equals(execution.get("has_pending_effects"))) return 0;
        LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        if (execution.get("lease_until") != null
                && time(execution.get("lease_until")).isAfter(now)) return 0;
        Integer live = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_attempt WHERE execution_id=? AND state IN ('RUNNING','CLAIMED')",
                Integer.class,
                hint.get("execution_id"));
        if (live != null && live > 0) return 0;
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_operation WHERE execution_id=? AND state NOT IN ('CONFIRMED_SUCCESS','CONFIRMED_FAILURE')",
                        Integer.class,
                        hint.get("execution_id"))
                > 0) return 0;
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_proxy_lease WHERE execution_id=? AND state<>'RELEASED'",
                        Integer.class,
                        hint.get("execution_id"))
                > 0) return 0;
        var current = jdbc.queryForList(
                "SELECT id FROM checkin_browser_session_candidate WHERE id=? AND expires_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' FOR UPDATE",
                id);
        if (current.isEmpty()) return -1;
        return preview ? 1 : jdbc.update("DELETE FROM checkin_browser_session_candidate WHERE id=?", id);
    }

    private static LocalDateTime time(Object value) {
        return value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : (LocalDateTime) value;
    }
}
