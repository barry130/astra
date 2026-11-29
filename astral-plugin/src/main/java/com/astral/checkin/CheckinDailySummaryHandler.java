package com.astral.checkin;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobResult;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.plugin.api.PluginRegistry;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Settles one frozen completed site business day and atomically enqueues one reliable notification event. */
@Component
public final class CheckinDailySummaryHandler implements JobHandler {
    public static final String TYPE = "CHECKIN_DAILY_SUMMARY";
    public static final String EVENT = "checkinDailySummary";
    private final CheckinCoverageLedgerService ledger;
    private final JobOutboxMapper outbox;
    private final JdbcTemplate jdbc;
    private final PluginRegistry plugins;
    private final JobTransactionTemplate transactions;
    private final JsonMapper json;

    public CheckinDailySummaryHandler(
            CheckinCoverageLedgerService ledger,
            JobOutboxMapper outbox,
            JdbcTemplate jdbc,
            PluginRegistry plugins,
            PlatformTransactionManager manager,
            JsonMapper json) {
        this.ledger = ledger;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.plugins = plugins;
        this.transactions = new JobTransactionTemplate(manager);
        this.transactions.setTimeout(5);
        this.json = json;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.IDEMPOTENT, Capability.RECONCILABLE);
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of(
                "type",
                "object",
                "required",
                List.of("siteId"),
                "additionalProperties",
                false,
                "properties",
                Map.of("siteId", Map.of("type", "string", "format", "decimal-id")));
    }

    @Override
    public void validate(Map<String, Object> parameters) {
        if (parameters == null || !parameters.keySet().equals(Set.of("siteId")))
            throw new IllegalArgumentException("Summary requires only siteId");
        CheckinDailySummaryOwnerPolicy.positive(parameters.get("siteId"));
    }

    @Override
    public JobResult execute(JobContext context) {
        validate(context.parameters());
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Summary requires an independent transaction boundary");
        context.checkActive();
        try {
            return transactions.execute(status -> {
                long site = CheckinDailySummaryOwnerPolicy.positive(
                        context.snapshot().get("siteId"));
                LocalDate date =
                        LocalDate.parse(context.snapshot().get("businessDate").toString());
                lockParents(context, site);
                String eventId = eventId(site, date);
                List<Map<String, Object>> existing =
                        jdbc.queryForList("SELECT id,event_id,payload_json FROM job_outbox WHERE event_id=?", eventId);
                if (!existing.isEmpty()) return success("SUMMARY_ALREADY_ENQUEUED", eventId, date, true);
                ledger.settleDay(site, date);
                var proof = ledger.verifyDay(site, date);
                fence(context);
                if (!proof.provable())
                    return new JobResult(
                            JobResult.Outcome.BLOCKED,
                            "SUMMARY_COVERAGE_UNPROVEN",
                            "CONFIGURATION",
                            null,
                            Map.of("businessDate", date.toString()),
                            Map.of("coverageComplete", false));
                LocalDateTime now =
                        jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                Map<String, Object> payload = payload(context, site, date, proof, now);
                JobOutbox row = new JobOutbox();
                row.setEventId(eventId);
                row.setAggregateType("CHECKIN_DAILY_SUMMARY");
                row.setAggregateId(site);
                row.setEventType(EVENT);
                row.setOccurredAt(now);
                row.setPayloadJson(json.writeValueAsString(payload));
                row.setState("PENDING");
                row.setNextAttemptAt(now);
                row.setAttemptCount(0);
                row.setLeaseEpoch(0L);
                row.setVersion(1);
                if (outbox.insert(row) != 1 || row.getId() == null)
                    throw new IllegalStateException("SUMMARY_OUTBOX_INSERT_FAILED");
                return success("SUMMARY_ENQUEUED", eventId, date, false);
            });
        } finally {
            context.reportStopped();
        }
    }

    @Override
    public JobResult reconcile(JobContext context) {
        // No remote action occurs here: query the same durable event identity without publishing another summary.
        context.checkActive();
        long site = CheckinDailySummaryOwnerPolicy.positive(context.snapshot().get("siteId"));
        LocalDate date = LocalDate.parse(context.snapshot().get("businessDate").toString());
        String eventId = eventId(site, date);
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_outbox WHERE event_id=? AND event_type=? AND aggregate_id=?",
                        Integer.class,
                        eventId,
                        EVENT,
                        site)
                == 1) return success("SUMMARY_ALREADY_ENQUEUED", eventId, date, true);
        return new JobResult(
                JobResult.Outcome.BLOCKED, "SUMMARY_NOT_COMMITTED", "CONFIGURATION", null, Map.of(), Map.of());
    }

    private void lockParents(JobContext context, long site) {
        if (!plugins.isEnabled(CheckinPlugin.ID)) throw new JobGateException("CHECKIN_PLUGIN_DISABLED", false);
        jdbc.queryForList(
                "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))",
                "astral:job:graph:" + CheckinDailySummaryOwnerPolicy.NAMESPACE);
        var definitions = jdbc.queryForList(
                "SELECT id,owner_namespace,job_code,handler_type FROM job_definition WHERE id=? FOR UPDATE",
                context.definitionId());
        if (definitions.size() != 1
                || !CheckinDailySummaryOwnerPolicy.NAMESPACE.equals(
                        definitions.getFirst().get("owner_namespace"))
                || !TYPE.equals(definitions.getFirst().get("handler_type"))
                || !CheckinDailySummaryOwnerPolicy.code(site)
                        .equals(definitions.getFirst().get("job_code")))
            throw new BusinessException("JOB_OWNER_MISMATCH");
        jdbc.queryForList(
                "SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id FOR UPDATE", context.definitionId());
        var sites = jdbc.queryForList(
                "SELECT id,enabled,archived_at,business_timezone,day_reset_at FROM checkin_site WHERE id=? FOR UPDATE",
                site);
        if (sites.size() != 1
                || !Boolean.TRUE.equals(sites.getFirst().get("enabled"))
                || sites.getFirst().get("archived_at") != null)
            throw new JobGateException("CHECKIN_SITE_INACTIVE", false);
        if (!sites.getFirst().get("business_timezone").equals(context.snapshot().get("businessTimezone"))
                || !java.time.LocalTime.parse(
                                sites.getFirst().get("day_reset_at").toString())
                        .equals(java.time.LocalTime.parse(
                                context.snapshot().get("dayResetAt").toString())))
            throw new JobGateException("SUMMARY_BUSINESS_WINDOW_CHANGED", false);
        // The local domain transaction takes Execution/Attempt only after all of its earlier parents.
        fence(context);
    }

    private void fence(JobContext context) {
        jdbc.queryForList("SELECT id FROM job_execution WHERE id=? FOR UPDATE", context.executionId());
        jdbc.queryForList(
                "SELECT id FROM job_attempt WHERE id=? AND execution_id=? FOR UPDATE",
                context.attemptId(),
                context.executionId());
        Integer valid = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON a.execution_id=e.id WHERE e.id=? AND e.definition_id=? AND e.owner_epoch=? AND e.state='RUNNING' AND e.cancel_requested_at IS NULL AND e.lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC' AND e.deadline_at>CURRENT_TIMESTAMP AT TIME ZONE 'UTC' AND a.id=? AND a.owner_epoch=? AND a.kind='EXECUTE' AND a.state='RUNNING'",
                Integer.class,
                context.executionId(),
                context.definitionId(),
                context.ownerEpoch(),
                context.attemptId(),
                context.ownerEpoch());
        if (valid == null || valid != 1) throw new JobGateException("SUMMARY_OWNER_STALE", false);
    }

    private Map<String, Object> payload(
            JobContext context,
            long site,
            LocalDate date,
            CheckinCoverageLedgerService.DayProof proof,
            LocalDateTime now) {
        Long settlement = jdbc.queryForObject(
                "SELECT id FROM checkin_coverage_settlement WHERE site_id=? AND business_date=? AND coverage_complete=TRUE ORDER BY id DESC LIMIT 1",
                Long.class,
                site,
                date);
        List<Map<String, Object>> latest = jdbc.queryForList(
                "SELECT DISTINCT ON (s->>'accountId') s->>'accountId' AS account_id,state FROM (SELECT snapshot_json::jsonb s,state,scheduled_for,id FROM job_execution WHERE business_date=? AND snapshot_json::jsonb->>'siteId'=? AND definition_id<>?) e WHERE jsonb_exists(s,'accountId') ORDER BY s->>'accountId',scheduled_for DESC,id DESC",
                date,
                Long.toString(site),
                context.definitionId());
        Set<Long> planned = new java.util.HashSet<>(jdbc.queryForList(
                "SELECT account_id FROM checkin_coverage_plan WHERE settlement_id=? AND planned=TRUE",
                Long.class,
                settlement));
        Set<Long> covered = new java.util.HashSet<>(jdbc.queryForList(
                "SELECT account_id FROM checkin_daily_result WHERE site_id=? AND business_date=? AND status IN ('VERIFIED_SUCCESS','VERIFIED_ALREADY_DONE')",
                Long.class,
                site,
                date));
        long failed = 0, waiting = 0, unknown = 0;
        for (var execution : latest) {
            long account = Long.parseLong(execution.get("account_id").toString());
            if (!planned.contains(account) || covered.contains(account)) continue;
            String state = execution.get("state").toString();
            if (Set.of("FAILED", "TIMED_OUT", "CANCELLED").contains(state)) failed++;
            else if (state.equals("WAITING_AUTH")) waiting++;
            else if (state.equals("UNKNOWN")) unknown++;
        }
        long missed = Math.max(0, proof.plannedCount() - proof.coveredCount() - failed - waiting - unknown);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("siteLabel", context.snapshot().get("siteLabel"));
        payload.put("executionId", Long.toString(context.executionId()));
        payload.put("definitionId", Long.toString(context.definitionId()));
        payload.put("businessDate", date.toString());
        payload.put("occurredAt", now.toInstant(ZoneOffset.UTC).toString());
        payload.put("successCount", Long.toString(proof.coveredCount()));
        payload.put("failedCount", Long.toString(failed));
        payload.put("waitingAuthCount", Long.toString(waiting));
        payload.put("missedCount", Long.toString(missed));
        payload.put("result", "VERIFIED_DAILY_SUMMARY");
        payload.put("reason", "coverageComplete=true; planned=" + proof.plannedCount() + "; unknown=" + unknown);
        payload.put("detailUrl", "/dashboard/plugin/checkin/sites/" + site);
        return Map.copyOf(payload);
    }

    public static String eventId(long site, LocalDate date) {
        return UUID.nameUUIDFromBytes((TYPE + ":" + site + ":" + date).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    private static JobResult success(String reason, String event, LocalDate date, boolean duplicate) {
        return new JobResult(
                duplicate ? JobResult.Outcome.ALREADY_DONE : JobResult.Outcome.SUCCESS,
                reason,
                null,
                null,
                Map.of("businessDate", date.toString()),
                Map.of("eventId", event, "businessDate", date.toString(), "notificationState", "QUEUED"));
    }
}
