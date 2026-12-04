package com.astral.checkin;

import com.astral.auth.security.PermissionChecker;
import com.astral.common.exception.BusinessException;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.plugin.api.PluginRegistry;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Site-owned summary definitions live outside the account-owned checkin namespace and its reciprocal binding. */
@Component
public final class CheckinDailySummaryOwnerPolicy implements JobOwnerPolicy {
    public static final String NAMESPACE = "checkin-summary";
    private final JdbcTemplate jdbc;
    private final PluginRegistry plugins;
    private final PermissionChecker permissions;

    public CheckinDailySummaryOwnerPolicy(JdbcTemplate jdbc, PluginRegistry plugins, PermissionChecker permissions) {
        this.jdbc = jdbc;
        this.plugins = plugins;
        this.permissions = permissions;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    @Override
    public boolean isAvailable() {
        return plugins.isEnabled(CheckinPlugin.ID);
    }

    @Override
    public void authorize(String action, long definitionId) {
        permissions.require(
                switch (action) {
                    case "CREATE", "EDIT" -> "admin:checkin:site:edit";
                    case "VIEW" -> "admin:checkin:site:view";
                    case "EXECUTE", "CANCEL", "RECONCILE" -> "admin:checkin:run:execute";
                    default -> throw new BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
                });
    }

    @Override
    public void validateParameters(Map<String, Object> parameters) {
        if (parameters == null || !parameters.keySet().equals(java.util.Set.of("siteId")))
            throw new IllegalArgumentException("Summary requires only siteId");
        positive(parameters.get("siteId"));
    }

    @Override
    public Snapshot freeze(SnapshotRequest request) {
        transaction();
        validateParameters(request.parameters());
        long siteId = positive(request.parameters().get("siteId"));
        if (!code(siteId).equals(request.jobCode())) throw new BusinessException("JOB_OWNER_MISMATCH");
        Map<String, Object> site = site(siteId, true);
        active(site);
        Instant scheduled = request.scheduledFor() == null ? now() : request.scheduledFor();
        ZoneId zone = ZoneId.of(site.get("business_timezone").toString());
        LocalTime reset = LocalTime.parse(site.get("day_reset_at").toString());
        var local = scheduled.atZone(zone);
        LocalDate activeDate =
                local.toLocalTime().isBefore(reset) ? local.toLocalDate().minusDays(1) : local.toLocalDate();
        LocalDate date = activeDate.minusDays(1);
        Instant start = date.atTime(reset).atZone(zone).toInstant(),
                end = date.plusDays(1).atTime(reset).atZone(zone).toInstant();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("definitionId", Long.toString(request.definitionId()));
        snapshot.put("siteId", Long.toString(siteId));
        snapshot.put("businessDate", date.toString());
        snapshot.put("siteLabel", site.get("name").toString());
        snapshot.put("businessTimezone", zone.getId());
        snapshot.put("dayResetAt", reset.toString());
        snapshot.put("businessStartAt", start.toString());
        snapshot.put("businessEndAt", end.toString());
        snapshot.put("siteVersion", site.get("version").toString());
        snapshot.put("resourceKeys", List.of());
        // The summary may be retried later; its frozen completed business day never shifts to the retry date.
        return new Snapshot(snapshot, "CHECKIN_DAILY_SUMMARY:" + siteId + ":" + date, date, null);
    }

    @Override
    public void lockExecutionParents(JobContext context) {
        transaction();
        site(positive(context.snapshot().get("siteId")), true);
    }

    @Override
    public void checkBeforeExternalAction(JobContext context) {
        transaction();
        if (!isAvailable()) throw new JobGateException("CHECKIN_PLUGIN_DISABLED", false);
        Map<String, Object> site = site(positive(context.snapshot().get("siteId")), false);
        active(site);
        if (!Objects.equals(site.get("business_timezone"), context.snapshot().get("businessTimezone"))
                || !LocalTime.parse(site.get("day_reset_at").toString())
                        .equals(LocalTime.parse(
                                context.snapshot().get("dayResetAt").toString())))
            throw new JobGateException("SUMMARY_BUSINESS_WINDOW_CHANGED", false);
    }

    public static String code(long siteId) {
        return "site:" + siteId + ":daily-summary";
    }

    private Map<String, Object> site(long id, boolean lock) {
        var rows = jdbc.queryForList(lock ? """
                          SELECT id,name,business_timezone,day_reset_at,enabled,archived_at,version
                          FROM checkin_site WHERE id=? FOR UPDATE
                          """ : """
                          SELECT id,name,business_timezone,day_reset_at,enabled,archived_at,version
                          FROM checkin_site WHERE id=?
                          """, id);
        if (rows.size() != 1) throw new BusinessException("JOB_OWNER_MISMATCH");
        return rows.getFirst();
    }

    private static void active(Map<String, Object> site) {
        if (!Boolean.TRUE.equals(site.get("enabled")) || site.get("archived_at") != null)
            throw new JobGateException("CHECKIN_SITE_INACTIVE", false);
    }

    private Instant now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
    }

    private static void transaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Summary ownership requires a transaction");
    }

    static long positive(Object value) {
        try {
            long parsed = Long.parseLong(Objects.requireNonNull(value).toString());
            if (parsed < 1) throw new IllegalArgumentException("Positive identifier required");
            return parsed;
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("Positive identifier required");
        }
    }
}
