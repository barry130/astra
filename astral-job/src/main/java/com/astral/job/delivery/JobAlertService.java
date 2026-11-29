package com.astral.job.delivery;

import com.astral.dao.entity.JobAlertBucket;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobAlertBucketMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.database.JobTransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Durable alert suppression. The original execution event always remains available to other consumers. */
@Service
public final class JobAlertService {
    private static final Logger log = LoggerFactory.getLogger(JobAlertService.class);
    private static final String NOW = "CURRENT_TIMESTAMP AT TIME ZONE 'UTC'";
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private static final List<String> SUMMARY_FIELDS = List.of(
            "executionId",
            "definitionId",
            "siteLabel",
            "accountLabel",
            "userId",
            "result",
            "reason",
            "businessDate",
            "detailUrl",
            "retention");
    private final JdbcTemplate jdbc;
    private final JobAlertBucketMapper buckets;
    private final JobOutboxMapper outboxes;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    public JobAlertService(
            JdbcTemplate jdbc,
            JobAlertBucketMapper buckets,
            JobOutboxMapper outboxes,
            JsonMapper json,
            PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.buckets = buckets;
        this.outboxes = outboxes;
        this.json = json;
        this.transactions = new JobTransactionTemplate(manager);
        this.transactions.setTimeout(5);
    }

    /** Called before inserting the original outbox, in the same terminal transaction holding the Definition lock. */
    public void recordFailure(JobExecution execution, JobOutbox event, Map<String, Object> payload) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Alert recording requires the execution transaction");
        if (execution.getBusinessDate() != null)
            payload.put("businessDate", execution.getBusinessDate().toString());
        payload.put("result", Objects.toString(payload.get("outcome"), ""));
        payload.put("reason", Objects.toString(payload.get("reasonCode"), ""));
        if (!List.of("EXECUTION_FAILED", "EXECUTION_TIMED_OUT").contains(event.getEventType())) return;
        Map<String, Object> frozen = object(execution.getSnapshotJson());
        Map<String, Object> policy = JobPolicyRules.object(frozen.get("policy"));
        Map<String, Object> notification = JobPolicyRules.object(policy.get("notification"));
        int window = notification.containsKey("windowSeconds")
                ? JobPolicyRules.integer(notification, "windowSeconds", 0, 86400)
                : 1800;
        if (window == 0) return;
        if (window < 60) throw new IllegalStateException("Invalid frozen notification window");
        String namespace = lockDefinition(execution.getDefinitionId());
        if (namespace == null || namespace.isBlank()) throw new IllegalStateException("Alert owner unavailable");
        String key = digest(json.writeValueAsString(List.of(
                execution.getDefinitionId(),
                Objects.toString(payload.get("reasonCode"), ""),
                Objects.toString(execution.getBusinessDate(), ""),
                Objects.toString(execution.getDefinitionVersion(), ""),
                Objects.toString(policy.get("settingsVersion"), ""),
                window)));
        LocalDateTime now = now();
        List<JobAlertBucket> active = jdbc.query(
                "SELECT * FROM job_alert_bucket WHERE aggregate_key=? AND state='OPEN' ORDER BY opened_at,id LIMIT 1"
                        + " FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobAlertBucket.class),
                key);
        if (!active.isEmpty()) {
            JobAlertBucket bucket = active.getFirst();
            if (now.isBefore(bucket.getEmitAt())) {
                int count = Math.addExact(bucket.getSuppressedCount(), 1);
                requireOne(jdbc.update(
                        "UPDATE job_alert_bucket SET suppressed_count=?,last_event_id=?,"
                                + "version=version+1,update_time=? WHERE id=? AND version=? AND state='OPEN'",
                        count,
                        event.getEventId(),
                        now,
                        bucket.getId(),
                        bucket.getVersion()));
                payload.put("notificationSuppressed", true);
                return;
            }
            closeLocked(bucket, now);
        }
        JobAlertBucket bucket = new JobAlertBucket();
        bucket.setAggregateKey(key);
        bucket.setNamespace(namespace);
        bucket.setEventType("jobExecutionFailed");
        bucket.setFirstEventId(event.getEventId());
        bucket.setLastEventId(event.getEventId());
        bucket.setOpenedAt(now);
        bucket.setEmitAt(now.plusSeconds(window));
        bucket.setSuppressedCount(0);
        bucket.setState("OPEN");
        bucket.setVersion(1);
        buckets.insert(bucket);
    }

    /** The maintenance lane can run concurrently on every node; Definition then bucket locks serialize closure. */
    public int closeDue(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Alert batch must be [1,1000]");
        List<Map<String, Object>> due = jdbc.queryForList(
                "SELECT b.id,b.version,o.payload_json FROM job_alert_bucket b "
                        + "LEFT JOIN job_outbox o ON o.event_id=b.first_event_id WHERE b.state='OPEN' AND b.emit_at<="
                        + NOW
                        + " ORDER BY GREATEST(b.emit_at,b.update_time),b.id LIMIT ?",
                limit);
        int closed = 0;
        for (Map<String, Object> seed : due) {
            try {
                Map<String, Object> original = object((String) seed.get("payload_json"));
                long definitionId = Long.parseLong(Objects.toString(original.get("definitionId"), ""));
                boolean changed = Boolean.TRUE.equals(transactions.execute(status -> {
                    if (lockDefinition(definitionId) == null) return false;
                    List<JobAlertBucket> rows = jdbc.query(
                            "SELECT * FROM job_alert_bucket WHERE id=? FOR UPDATE",
                            BeanPropertyRowMapper.newInstance(JobAlertBucket.class),
                            seed.get("id"));
                    if (rows.isEmpty()) return false;
                    JobAlertBucket bucket = rows.getFirst();
                    LocalDateTime now = now();
                    if (!"OPEN".equals(bucket.getState()) || now.isBefore(bucket.getEmitAt())) return false;
                    closeLocked(bucket, now);
                    return true;
                }));
                if (changed) closed++;
            } catch (RuntimeException failure) {
                // Keep the bucket OPEN and rotate failed rows behind other due work, including after a restart.
                // A compare-and-set avoids disturbing a concurrent closer or a newly recorded failure.
                // No earlier parent is acquired here; this independent update holds only the bucket row lock.
                try {
                    jdbc.update(
                            "UPDATE job_alert_bucket SET update_time=" + NOW
                                    + ",version=version+1 WHERE id=? AND version=? AND state='OPEN'",
                            seed.get("id"),
                            seed.get("version"));
                } catch (RuntimeException retryFailure) {
                    log.warn(
                            "Alert bucket {} retry ordering unchanged after {}",
                            seed.get("id"),
                            retryFailure.getClass().getSimpleName());
                }
                // Parser/SQL details may contain private original payload data.
                log.warn(
                        "Alert bucket {} remains open after {}",
                        seed.get("id"),
                        failure.getClass().getSimpleName());
            }
        }
        return closed;
    }

    private void closeLocked(JobAlertBucket bucket, LocalDateTime now) {
        // The first event is immutable. Retention must protect it while this bucket is OPEN.
        List<JobOutbox> first = jdbc.query(
                "SELECT * FROM job_outbox WHERE event_id=?",
                BeanPropertyRowMapper.newInstance(JobOutbox.class),
                bucket.getFirstEventId());
        if (first.isEmpty()) throw new IllegalStateException("Active alert lost its original event");
        requireOne(jdbc.update(
                "UPDATE job_alert_bucket SET state='CLOSED',version=version+1,update_time=? "
                        + "WHERE id=? AND state='OPEN' AND version=?",
                now,
                bucket.getId(),
                bucket.getVersion()));
        if (bucket.getSuppressedCount() == 0) return;
        Map<String, Object> original = object(first.getFirst().getPayloadJson());
        Map<String, Object> payload = new LinkedHashMap<>();
        for (String field : SUMMARY_FIELDS) if (original.get(field) != null) payload.put(field, original.get(field));
        payload.put("suppressedCount", bucket.getSuppressedCount());
        payload.put("occurredAt", now.toInstant(java.time.ZoneOffset.UTC).toString());
        JobOutbox summary = new JobOutbox();
        summary.setEventId("ALERT_SUMMARY:" + bucket.getId());
        summary.setAggregateType("JOB_ALERT_BUCKET");
        summary.setAggregateId(bucket.getId());
        summary.setEventType(bucket.getEventType());
        summary.setOccurredAt(now);
        summary.setPayloadJson(json.writeValueAsString(payload));
        summary.setState("PENDING");
        summary.setNextAttemptAt(now);
        summary.setAttemptCount(0);
        summary.setVersion(1);
        outboxes.insert(summary);
    }

    private String lockDefinition(long id) {
        List<String> owners =
                jdbc.queryForList("SELECT owner_namespace FROM job_definition WHERE id=? FOR UPDATE", String.class, id);
        return owners.isEmpty() ? null : owners.getFirst();
    }

    private Map<String, Object> object(String value) {
        return value == null || value.isBlank() ? Map.of() : json.readValue(value, OBJECT);
    }

    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT " + NOW, LocalDateTime.class);
    }

    private static void requireOne(int changed) {
        if (changed != 1) throw new IllegalStateException("Alert window changed under its parent lock");
    }

    private static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
