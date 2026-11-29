package com.astral.checkin.browser;

import com.astral.checkin.CheckinBrowserWorkflow;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResult;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperation;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperationMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobContext.EffectHandle;
import com.astral.job.api.JobContext.EffectOutcome;
import com.astral.job.api.JobResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Local writes run only in kernel callbacks, atomically with the host effect journal. */
@Component
public final class CheckinBrowserLedger {
    private final JdbcTemplate jdbc;
    private final CheckinOperationMapper operations;
    private final CheckinDailyResultMapper daily;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public CheckinBrowserLedger(JdbcTemplate jdbc, CheckinOperationMapper operations, CheckinDailyResultMapper daily) {
        this.jdbc = jdbc;
        this.operations = operations;
        this.daily = daily;
    }

    public EffectHandle prepare(
            JobContext context, CheckinBrowserWorkflow.Step step, long credentialVersion, Long proxyLease) {
        String hash = hash(context.snapshot().get("contentHash") + ":" + step.id() + ":"
                + context.snapshot().get("businessDate"));
        return context.prepareEffect(
                step.id(),
                step.effect(),
                Map.of(
                        "source",
                        "BROWSER",
                        "accountId",
                        text(context, "accountId"),
                        "siteId",
                        text(context, "siteId"),
                        "businessDate",
                        text(context, "businessDate"),
                        "requestHash",
                        hash),
                handle -> {
                    CheckinOperation row = new CheckinOperation();
                    row.setOperationId(handle.effectId());
                    row.setExecutionId(context.executionId());
                    row.setExecutionRef(Long.toString(context.executionId()));
                    Integer attempt = jdbc.queryForObject(
                            "SELECT attempt_no FROM job_attempt WHERE id=?", Integer.class, context.attemptId());
                    row.setAttemptNo(attempt == null ? 1 : attempt);
                    row.setSiteId(Long.parseLong(text(context, "siteId")));
                    row.setAccountId(Long.parseLong(text(context, "accountId")));
                    row.setCredentialVersion(credentialVersion);
                    row.setProxyLeaseId(proxyLease);
                    row.setBusinessDate(LocalDate.parse(text(context, "businessDate")));
                    row.setStepId(step.id());
                    row.setEffectType(step.effect().name());
                    row.setState("PREPARED");
                    row.setRequestHash(hash);
                    row.setEvidenceJson(JSON.writeValueAsString(Map.of("source", "browser-dom")));
                    row.setCreateTime(now());
                    if (operations.insert(row) != 1 || row.getId() == null)
                        throw new IllegalStateException("BROWSER_OPERATION_INSERT_FAILED");
                });
    }

    public void sent(JobContext context, EffectHandle handle) {
        context.markEffectSent(handle, () -> {
            if (jdbc.update(
                            "UPDATE checkin_operation SET state='SENT',sent_at=? WHERE operation_id=? AND execution_id=? AND state='PREPARED'",
                            now(),
                            handle.effectId(),
                            context.executionId())
                    != 1) throw new IllegalStateException("BROWSER_OPERATION_CONFLICT");
        });
    }

    public void confirm(JobContext context, EffectHandle handle, EffectOutcome outcome, Map<String, Object> evidence) {
        String state = switch (outcome) {
            case CONFIRMED_SUCCESS -> "CONFIRMED_SUCCESS";
            case CONFIRMED_FAILURE -> "CONFIRMED_FAILURE";
            case UNKNOWN -> "UNKNOWN";
        };
        context.confirmEffect(handle, outcome, evidence, () -> {
            if (jdbc.update(
                            "UPDATE checkin_operation SET state=?,confirmed_at=?,evidence_json=? WHERE operation_id=? AND execution_id=? AND state IN ('PREPARED','SENT','UNKNOWN')",
                            state,
                            outcome == EffectOutcome.UNKNOWN ? null : now(),
                            JSON.writeValueAsString(evidence),
                            handle.effectId(),
                            context.executionId())
                    != 1) throw new IllegalStateException("BROWSER_OPERATION_CONFLICT");
        });
    }

    public Map<String, Object> confirmedDailyReceipt(JobContext context) {
        var rows = jdbc.queryForList(
                """
                SELECT evidence_json FROM checkin_daily_result
                WHERE site_id=? AND account_id=? AND business_date=? AND remote_subject=?
                AND status IN ('VERIFIED_SUCCESS','VERIFIED_ALREADY_DONE')
                """,
                Long.parseLong(text(context, "siteId")),
                Long.parseLong(text(context, "accountId")),
                LocalDate.parse(text(context, "businessDate")),
                text(context, "expectedSubject"));
        if (rows.isEmpty()) return Map.of();
        var proof = JSON.readTree(rows.getFirst().get("evidence_json").toString());
        if (!"browser-response".equals(proof.path("source").asString())) return Map.of();
        return Map.of(
                "source",
                "browser-response",
                "subject",
                text(context, "expectedSubject"),
                "businessDate",
                text(context, "businessDate"),
                "responseDate",
                proof.path("responseDate").asString(),
                "operationId",
                proof.path("operationId").asString());
    }

    public void persistResult(JobContext context, JobResult result) {
        if (result.outcome() != JobResult.Outcome.SUCCESS && result.outcome() != JobResult.Outcome.ALREADY_DONE) return;
        long site = Long.parseLong(text(context, "siteId")), account = Long.parseLong(text(context, "accountId"));
        LocalDate date = LocalDate.parse(text(context, "businessDate"));
        if (!text(context, "expectedSubject").equals(result.evidence().get("subject"))
                || !date.toString().equals(result.evidence().get("businessDate")))
            throw new IllegalArgumentException("BROWSER_PROOF_MISMATCH");
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM checkin_daily_result WHERE site_id=? AND account_id=? AND business_date=?",
                        Integer.class,
                        site,
                        account,
                        date)
                > 0) return;
        CheckinDailyResult row = new CheckinDailyResult();
        row.setSiteId(site);
        row.setAccountId(account);
        row.setBusinessDate(date);
        row.setStatus(
                result.outcome() == JobResult.Outcome.ALREADY_DONE ? "VERIFIED_ALREADY_DONE" : "VERIFIED_SUCCESS");
        row.setExecutionId(context.executionId());
        row.setExecutionRef(Long.toString(context.executionId()));
        row.setOperationId((String) result.evidence().get("operationId"));
        row.setRemoteSubject((String) result.evidence().get("subject"));
        row.setVerifiedAt(now());
        row.setExpiresAt(now().plusDays(400));
        row.setRetentionSource("DEFAULT");
        row.setRetentionVersion(1);
        row.setEvidenceJson(JSON.writeValueAsString(result.evidence()));
        row.setRewardSummaryJson(null);
        if (daily.insert(row) != 1 || row.getId() == null)
            throw new IllegalStateException("BROWSER_DAILY_INSERT_FAILED");
    }

    public static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", impossible);
        }
    }

    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
    }

    private static String text(JobContext context, String key) {
        return context.snapshot().get(key).toString();
    }
}
