package com.astral.job.delivery;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.LogSanitizer;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.entity.JobEventDelivery;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobEventDeliveryMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.job.api.JobNotificationBridge;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.execution.JobAuthorizationWakeService;
import com.astral.job.execution.JobExecutionKernel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Durable outbox and per-recipient delivery state machine. Remote transports never run in a DB transaction. */
@Service
public final class JobDeliveryService {
    private static final int MAX_TARGETS = 1000;
    private static final int MAX_ATTEMPTS = 5;
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JobOutboxMapper outboxes;
    private final JobEventDeliveryMapper deliveries;
    private final JobCommandReceiptMapper receipts;
    private final JobNotificationBridge bridge;
    private final JsonMapper json;
    private final JobExecutionKernel kernel;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JobAuthorizationWakeService authWakes;

    public JobDeliveryService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            JobOutboxMapper outboxes,
            JobEventDeliveryMapper deliveries,
            JobCommandReceiptMapper receipts,
            JobNotificationBridge bridge,
            JsonMapper json,
            JobExecutionKernel kernel,
            JobAuditService audit,
            JobSettingsService settings,
            JobAuthorizationWakeService authWakes) {
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(transactionManager);
        this.transactions.setTimeout(5);
        this.outboxes = outboxes;
        this.deliveries = deliveries;
        this.receipts = receipts;
        this.bridge = bridge;
        this.json = json;
        this.kernel = kernel;
        this.audit = audit;
        this.settings = settings;
        this.authWakes = authWakes;
    }

    public int expandDue(String ownerId, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Outbox batch must be [1,100]");
        List<String> events = jdbc.queryForList("""
                SELECT event_id FROM job_outbox
                WHERE expanded_at IS NULL AND state='PENDING'
                  AND next_attempt_at <= CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                ORDER BY id LIMIT ?
                """, String.class, limit);
        int expanded = 0;
        for (String eventId : events) {
            // The emitting transaction has already committed, so the event row is durable and no
            // outbox lock is held here: the wake re-acquires parent locks in the kernel's global
            // order, and its failure neither blocks expansion nor acknowledges the event.
            authWakes.wakeQuietly(eventId);
            try {
                if (expand(eventId) >= 0) expanded++;
            } catch (RuntimeException failure) {
                expansionFailure(eventId, "PLANNING_FAILED", false, null);
            }
        }
        return expanded;
    }

    /** Plans outside a transaction, then commits the frozen plan exactly once under the outbox row lock. */
    public int expand(String eventId) {
        OutboxSeed seed = transactions.execute(tx -> {
            JobOutbox row = lockOutbox(eventId);
            if (row == null || row.getExpandedAt() != null || !"PENDING".equals(row.getState())) return null;
            return new OutboxSeed(row.getEventId(), row.getEventType(), row.getPayloadJson());
        });
        if (seed == null) return 0;
        Map<String, String> payload = payload(seed.payloadJson());
        String notificationCode = notificationCode(seed.eventType());
        boolean suppressed =
                "jobExecutionFailed".equals(notificationCode) && "true".equals(payload.get("notificationSuppressed"));
        String skipReason =
                suppressed ? "ALERT_AGGREGATED" : notificationCode == null ? "NO_NOTIFICATION_EVENT" : "NO_RULE";
        if (payload.containsKey("outcome")) payload.putIfAbsent("result", payload.get("outcome"));
        if (payload.containsKey("reasonCode")) payload.putIfAbsent("reason", payload.get("reasonCode"));
        List<JobNotificationBridge.Target> planned;
        try {
            planned = notificationCode == null || suppressed ? List.of() : bridge.plan(notificationCode, payload);
        } catch (JobNotificationBridge.RecipientLimitException overflow) {
            expansionFailure(eventId, "RECIPIENT_LIMIT", true, null);
            return -1;
        }
        List<JobNotificationBridge.Target> targets = new ArrayList<>(planned);
        boolean noNotificationRule = targets.isEmpty();
        targets.addAll(dependencyTargets(seed.eventId(), seed.payloadJson()));
        LocalDateTime now = now();
        if (targets.size() > MAX_TARGETS) {
            expansionFailure(eventId, "RECIPIENT_LIMIT", true, targets.size());
            return -1;
        }
        if (noNotificationRule)
            targets.add(new JobNotificationBridge.Target(
                    "NOTIFY:" + skipReason,
                    "NO_RULE",
                    json.writeValueAsString(Map.of("format", 1, "reasonCode", skipReason))));
        targets.sort(java.util.Comparator.comparing(JobNotificationBridge.Target::key));
        String planHash = sha256(json.writeValueAsString(targets.stream()
                .map(target ->
                        Map.of("key", target.key(), "channel", target.channel(), "snapshot", target.snapshotJson()))
                .toList()));
        return transactions.execute(tx -> {
            JobOutbox row = lockOutbox(eventId);
            if (row == null || row.getExpandedAt() != null || !"PENDING".equals(row.getState())) return 0;
            int inserted = 0;
            for (JobNotificationBridge.Target target : targets) {
                JobEventDelivery delivery = new JobEventDelivery();
                delivery.setEventId(eventId);
                delivery.setKind(target.channel().equals("DEPENDENCY") ? "DEPENDENCY" : "NOTIFY");
                delivery.setTargetKey(target.key());
                delivery.setTargetSnapshotJson(target.snapshotJson());
                delivery.setQuotaState("NONE");
                delivery.setReplayGeneration(0);
                boolean noRule = "NO_RULE".equals(target.channel());
                delivery.setState(noRule ? "SKIPPED" : "PENDING");
                if (noRule) delivery.setFinishedAt(now);
                delivery.setNextAttemptAt(now);
                delivery.setAttemptCount(0);
                delivery.setVersion(1);
                delivery.setExpiresAt(null);
                delivery.setResultJson(json.writeValueAsString(
                        Map.of("generationStartedAt", now.toString(), "stage", noRule ? skipReason : "PLANNED")));
                deliveries.insert(delivery);
                inserted++;
            }
            jdbc.update("""
                    UPDATE job_outbox
                    SET expanded_at=?,plan_hash=?,state=?,version=version+1,update_time=?
                    WHERE event_id=? AND expanded_at IS NULL
                    """, now, planHash, "PENDING", now, eventId);
            return inserted;
        });
    }

    private void expansionFailure(String eventId, String reasonCode, boolean permanent, Integer count) {
        transactions.executeWithoutResult(tx -> {
            JobOutbox row = lockOutbox(eventId);
            if (row == null || row.getExpandedAt() != null || !"PENDING".equals(row.getState())) return;
            LocalDateTime now = now();
            int attempts = Math.addExact(row.getAttemptCount(), 1);
            boolean exhausted = permanent
                    || attempts >= MAX_ATTEMPTS
                    || !now.isBefore(row.getCreateTime().plusHours(24));
            LocalDateTime next = exhausted ? now : now.plusSeconds(Math.min(1800, 30L << Math.min(attempts - 1, 5)));
            jdbc.update("""
                    UPDATE job_outbox
                    SET state=?,attempt_count=?,next_attempt_at=?,update_time=?,version=version+1
                    WHERE id=?
                    """, exhausted ? "PENDING_MANUAL" : "PENDING", attempts, next, now, row.getId());
            if (exhausted)
                audit.append(
                        0,
                        "system",
                        "OUTBOX",
                        eventId,
                        "EXPANSION_FAILED",
                        row.getVersion().longValue(),
                        row.getVersion().longValue() + 1,
                        null,
                        Map.of(
                                "reasonCode",
                                reasonCode,
                                "changedFields",
                                count == null ? Map.of() : Map.of("recipientCount", count)),
                        auditDays());
        });
    }

    public int aggregateDue(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Outbox aggregation batch must be [1,1000]");
        List<String> events = jdbc.queryForList("""
                SELECT event_id FROM job_outbox
                WHERE expanded_at IS NOT NULL AND state IN ('PENDING','PENDING_MANUAL')
                ORDER BY update_time,id LIMIT ?
                """, String.class, limit);
        int aggregated = 0;
        for (String eventId : events) {
            Boolean changed = transactions.execute(tx -> {
                List<JobOutbox> rows = jdbc.query("""
                        SELECT * FROM job_outbox
                        WHERE event_id=? AND expanded_at IS NOT NULL
                          AND state IN ('PENDING','PENDING_MANUAL')
                        FOR UPDATE SKIP LOCKED
                        """, BeanPropertyRowMapper.newInstance(JobOutbox.class), eventId);
                if (rows.isEmpty()) return false;
                Map<String, Object> counts = jdbc.queryForMap("""
                        SELECT COUNT(*) AS total,
                               COUNT(*) FILTER (WHERE state IN
                                   ('PENDING','IN_FLIGHT','FAILED_RETRYABLE','SENDING')
                                   OR quota_state IN ('RELEASE_PENDING','CONSUME_PENDING')) AS pending,
                               COUNT(*) FILTER (WHERE state='DELIVERY_UNKNOWN') AS unknown,
                               COUNT(*) FILTER (WHERE state='SUCCEEDED') AS succeeded,
                               COUNT(*) FILTER (WHERE state='FAILED_FINAL') AS failed
                        FROM job_event_delivery WHERE event_id=?
                        """, eventId);
                boolean pending = ((Number) counts.get("pending")).longValue() > 0;
                boolean unknown = ((Number) counts.get("unknown")).longValue() > 0;
                long total = ((Number) counts.get("total")).longValue();
                long succeeded = ((Number) counts.get("succeeded")).longValue();
                boolean failed = ((Number) counts.get("failed")).longValue() > 0;
                String state = unknown
                        ? "PENDING_MANUAL"
                        : pending
                                ? "PENDING"
                                : total > 0 && succeeded == total
                                        ? "SENT"
                                        : failed && succeeded == 0 ? "PENDING_MANUAL" : "PARTIAL";
                LocalDateTime now = now();
                JobOutbox original = rows.getFirst();
                LocalDateTime finished =
                        pending || unknown ? null : original.getFinishedAt() == null ? now : original.getFinishedAt();
                LocalDateTime expires = finished == null ? null : retentionExpiry(original, finished);
                if (Objects.equals(original.getState(), state)
                        && Objects.equals(original.getFinishedAt(), finished)
                        && Objects.equals(original.getExpiresAt(), expires)) return false;
                jdbc.update("""
                        UPDATE job_outbox
                        SET state=?,finished_at=?,expires_at=?,update_time=?,version=version+1
                        WHERE event_id=?
                        """, state, finished, expires, now, eventId);
                jdbc.update("""
                        UPDATE job_event_delivery
                        SET expires_at=?,update_time=?,version=version+1
                        WHERE event_id=? AND expires_at IS DISTINCT FROM ?
                        """, expires, now, eventId, expires);
                return true;
            });
            if (Boolean.TRUE.equals(changed)) aggregated++;
        }
        return aggregated;
    }

    public int deliverDue(String ownerId, int limit) {
        return deliverDue(ownerId, null, limit);
    }

    public int deliverDue(String ownerId, String kind, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Delivery batch must be [1,100]");
        int delivered = 0;
        for (int i = 0; i < limit; i++) {
            JobEventDelivery claim = claim(ownerId, kind);
            if (claim == null) break;
            deliver(claim);
            delivered++;
        }
        return delivered;
    }

    /** Claims one row using FOR UPDATE SKIP LOCKED and releases the lock before any bridge call. */
    public JobEventDelivery claim(String ownerId) {
        return claim(ownerId, null);
    }

    public JobEventDelivery claim(String ownerId, String kind) {
        if (ownerId == null || ownerId.isBlank() || ownerId.length() > 64)
            throw new IllegalArgumentException("Delivery owner must contain 1-64 characters");
        if (kind != null && !Set.of("NOTIFY", "DEPENDENCY").contains(kind))
            throw new IllegalArgumentException("Unknown delivery kind");
        return transactions.execute(tx -> {
            List<JobEventDelivery> rows =
                    jdbc.query("""
                    SELECT * FROM job_event_delivery
                    WHERE state IN ('PENDING','FAILED_RETRYABLE')
                      AND quota_state IN ('NONE','RELEASED')
                      AND next_attempt_at <= CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                      AND (lease_until IS NULL OR lease_until <= CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                      AND (?::varchar IS NULL OR kind=?)
                    ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, BeanPropertyRowMapper.newInstance(JobEventDelivery.class), kind, kind);
            if (rows.isEmpty()) return null;
            JobEventDelivery row = rows.getFirst();
            LocalDateTime now = now();
            long epoch = row.getOwnerEpoch() == null ? 1 : row.getOwnerEpoch() + 1;
            int attempts = row.getAttemptCount() == null ? 1 : row.getAttemptCount() + 1;
            jdbc.update("""
                    UPDATE job_event_delivery
                    SET state='IN_FLIGHT',
                        result_json=jsonb_set(COALESCE(result_json::jsonb,'{}'::jsonb),'{stage}','"CLAIMED"'::jsonb)::text,
                        owner_id=?,owner_epoch=?,lease_until=?,attempt_count=?,version=version+1,update_time=?
                    WHERE id=?
                    """, ownerId, epoch, now.plusSeconds(60), attempts, now, row.getId());
            row.setState("IN_FLIGHT");
            row.setOwnerId(ownerId);
            row.setOwnerEpoch(epoch);
            row.setLeaseUntil(now.plusSeconds(60));
            row.setAttemptCount(attempts);
            return row;
        });
    }

    /** EMAIL/SMS send outside a DB transaction; INAPP send and its durable receipt commit together. */
    public void deliver(JobEventDelivery claim) {
        Objects.requireNonNull(claim, "claim");
        if (!currentClaim(claim, "CLAIMED")) return;
        JobNotificationBridge.Target target = target(claim);
        if (budgetExpired(claim, now())) {
            finish(claim, JobNotificationBridge.Outcome.NOT_SENT_RETRYABLE, "DELIVERY_WINDOW_EXPIRED", null, false);
            return;
        }
        if ("DEPENDENCY".equals(claim.getKind())) {
            transactions.executeWithoutResult(tx -> {
                if (!currentClaim(claim, "CLAIMED")) return;
                boolean materialized = false;
                if (dependencyStillCurrent(target)) {
                    Map<String, Object> snapshot = object(target.snapshotJson());
                    materialized = kernel.materializeDependency(
                            claim.getEventId(),
                            Long.parseLong(snapshot.get("triggerId").toString()),
                            Integer.parseInt(snapshot.get("subscriptionVersion").toString()),
                            snapshot);
                }
                if (!finishRecord(
                        claim,
                        materialized
                                ? JobNotificationBridge.Outcome.CONFIRMED_SENT
                                : JobNotificationBridge.Outcome.CONFIRMED_REJECTED,
                        materialized ? "DEPENDENCY_EXECUTION_CREATED" : "SUBSCRIPTION_REPLACED",
                        null,
                        false)) throw new BusinessException("JOB_DELIVERY_LEASE_LOST");
            });
            return;
        }
        if (!bridge.eligible(target)) {
            finish(claim, JobNotificationBridge.Outcome.CONFIRMED_REJECTED, "AUTHORIZATION", null, false);
            return;
        }
        // Persist intent before Redis: recovery can rediscover and release a reservation by this stable key.
        if (!markStage(claim, "CLAIMED", "RESERVING")) return;
        String deliveryKey = deliveryKey(claim);
        JobNotificationBridge.Quota quota = bridge.reserveQuota(target, deliveryKey, claim.getQuotaRef());
        if (!quota.reserved()) {
            finish(claim, JobNotificationBridge.Outcome.NOT_SENT_RETRYABLE, "QUOTA_NOT_RESERVED", null, false);
            return;
        }
        if (quota.reference() == null || quota.reference().isBlank())
            throw new IllegalStateException("Reserved quota requires a stable reference");
        if (!persistQuota(claim, quota.reference())) return;
        claim.setQuotaRef(quota.reference());
        if (!markStage(claim, "RESERVING", "SENDING")) return;
        if ("INAPP".equalsIgnoreCase(target.channel())) {
            boolean committed = Boolean.TRUE.equals(transactions.execute(tx -> {
                if (!currentClaim(claim, "SENDING")) return false;
                JobNotificationBridge.SendResult result = bridge.sendOnce(target, deliveryKey);
                if (!finishRecord(claim, result.outcome(), result.transportStage(), result.remoteReceipt(), true))
                    throw new IllegalStateException("Delivery fence lost before local receipt");
                return true;
            }));
            if (committed) settleDeliveryQuota(claim.getId());
            return;
        }
        JobNotificationBridge.SendResult result = bridge.sendOnce(target, deliveryKey);
        finish(claim, result.outcome(), result.transportStage(), result.remoteReceipt(), true);
    }

    private String deliveryKey(JobEventDelivery row) {
        return row.getEventId() + ":" + row.getTargetKey() + ":" + row.getReplayGeneration();
    }

    private boolean currentClaim(JobEventDelivery claim, String stage) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM job_event_delivery
                WHERE id=? AND state='IN_FLIGHT'
                  AND owner_id=? AND owner_epoch=? AND replay_generation=?
                  AND lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                  AND COALESCE(result_json::jsonb ->> 'stage','CLAIMED')=?
                """,
                Integer.class,
                claim.getId(),
                claim.getOwnerId(),
                claim.getOwnerEpoch(),
                claim.getReplayGeneration(),
                stage);
        return count != null && count == 1;
    }

    private boolean markStage(JobEventDelivery claim, String previous, String next) {
        return Boolean.TRUE.equals(transactions.execute(tx -> jdbc.update(
                        """
                        UPDATE job_event_delivery
                        SET result_json=jsonb_set(COALESCE(result_json::jsonb,'{}'::jsonb),'{stage}',to_jsonb(?::text))::text,
                            version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=? AND state='IN_FLIGHT' AND owner_id=?
                          AND owner_epoch=? AND replay_generation=?
                          AND lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                          AND COALESCE(result_json::jsonb ->> 'stage','CLAIMED')=?
                        """,
                        next,
                        claim.getId(),
                        claim.getOwnerId(),
                        claim.getOwnerEpoch(),
                        claim.getReplayGeneration(),
                        previous)
                == 1));
    }

    private boolean persistQuota(JobEventDelivery claim, String reference) {
        return Boolean.TRUE.equals(transactions.execute(tx -> jdbc.update(
                        """
                        UPDATE job_event_delivery
                        SET quota_state='RESERVED',quota_ref=?,version=version+1,
                            update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=? AND state='IN_FLIGHT' AND owner_id=? AND owner_epoch=?
                          AND replay_generation=?
                          AND lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                          AND result_json::jsonb ->> 'stage'='RESERVING'
                        """,
                        reference,
                        claim.getId(),
                        claim.getOwnerId(),
                        claim.getOwnerEpoch(),
                        claim.getReplayGeneration())
                == 1));
    }

    private void finish(
            JobEventDelivery claim,
            JobNotificationBridge.Outcome outcome,
            String stage,
            String receipt,
            boolean reserved) {
        boolean committed =
                Boolean.TRUE.equals(transactions.execute(tx -> finishRecord(claim, outcome, stage, receipt, reserved)));
        if (committed) settleDeliveryQuota(claim.getId());
    }

    private boolean finishRecord(
            JobEventDelivery claim,
            JobNotificationBridge.Outcome outcome,
            String stage,
            String receipt,
            boolean reserved) {
        LocalDateTime now = now();
        Finish classified = classify(claim, outcome, now);
        String quotaState = reserved
                ? outcome == JobNotificationBridge.Outcome.UNKNOWN
                        ? "RESERVED"
                        : classified.consumed() ? "CONSUME_PENDING" : "RELEASE_PENDING"
                : "NONE";
        // The known business result never changes during quota recovery; a pending quota prevents another claim.
        return jdbc.update(
                        """
                        UPDATE job_event_delivery
                        SET state=?,quota_state=?,result_json=?,next_attempt_at=?,finished_at=?,
                            lease_until=NULL,version=version+1,update_time=?
                        WHERE id=? AND state='IN_FLIGHT' AND owner_id=? AND owner_epoch=?
                          AND replay_generation=?
                          AND lease_until>CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        """,
                        classified.state(),
                        quotaState,
                        result(claim, stage, receipt),
                        classified.nextAttemptAt(),
                        classified.finishedAt(),
                        now,
                        claim.getId(),
                        claim.getOwnerId(),
                        claim.getOwnerEpoch(),
                        claim.getReplayGeneration())
                == 1;
    }

    private String result(JobEventDelivery claim, String stage, String receipt) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("stage", safeText(stage, 128));
        value.put("remoteReceipt", safeText(receipt, 2048));
        value.put("generationStartedAt", generationStartedAt(claim).toString());
        return json.writeValueAsString(value);
    }

    private LocalDateTime generationStartedAt(JobEventDelivery row) {
        Object stored = object(row.getResultJson()).get("generationStartedAt");
        return stored == null ? row.getCreateTime() : LocalDateTime.parse(stored.toString());
    }

    private boolean budgetExpired(JobEventDelivery row, LocalDateTime now) {
        LocalDateTime start = generationStartedAt(row);
        return row.getAttemptCount() > MAX_ATTEMPTS || start != null && !now.isBefore(start.plusHours(24));
    }

    private Finish classify(JobEventDelivery claim, JobNotificationBridge.Outcome outcome, LocalDateTime now) {
        if (outcome == JobNotificationBridge.Outcome.CONFIRMED_SENT)
            return new Finish("SUCCEEDED", null, now, true, true);
        if (outcome == JobNotificationBridge.Outcome.CONFIRMED_REJECTED)
            return new Finish("SKIPPED", null, now, true, false);
        if (outcome == JobNotificationBridge.Outcome.UNKNOWN)
            return new Finish("DELIVERY_UNKNOWN", null, null, false, false);
        int attempts = claim.getAttemptCount() == null ? 1 : claim.getAttemptCount();
        if (attempts >= MAX_ATTEMPTS || budgetExpired(claim, now))
            return new Finish("FAILED_FINAL", null, now, true, false);
        LocalDateTime next = now.plusSeconds(Math.min(1800, 30L << Math.min(attempts - 1, 5)));
        LocalDateTime start = generationStartedAt(claim);
        if (start != null && next.isAfter(start.plusHours(24))) next = start.plusHours(24);
        return new Finish("FAILED_RETRYABLE", next, null, true, false);
    }

    public int settlePendingQuota(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Quota compensation batch must be [1,1000]");
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM job_event_delivery
                WHERE quota_state IN ('RELEASE_PENDING','CONSUME_PENDING')
                ORDER BY id LIMIT ?
                """, Long.class, limit);
        int settled = 0;
        for (long id : ids) if (settleDeliveryQuota(id)) settled++;
        return settled;
    }

    private boolean settleDeliveryQuota(long id) {
        List<JobEventDelivery> rows = jdbc.query("""
                SELECT * FROM job_event_delivery
                WHERE id=? AND quota_state IN ('RELEASE_PENDING','CONSUME_PENDING')
                """, BeanPropertyRowMapper.newInstance(JobEventDelivery.class), id);
        if (rows.isEmpty()) return false;
        JobEventDelivery row = rows.getFirst();
        boolean consumed = "CONSUME_PENDING".equals(row.getQuotaState());
        String reference = row.getQuotaRef();
        try {
            JobNotificationBridge.Target target = target(row);
            if (reference == null) {
                if (consumed) throw new IllegalStateException("A consumed delivery has no reservation reference");
                JobNotificationBridge.Quota recovered = bridge.reserveQuota(target, deliveryKey(row), null);
                reference = recovered.reference();
                if (recovered.reserved()) bridge.settleQuota(target, deliveryKey(row), reference, false);
            } else {
                bridge.settleQuota(target, deliveryKey(row), reference, consumed);
            }
            return jdbc.update(
                            """
                            UPDATE job_event_delivery
                            SET quota_state=?,quota_ref=?,version=version+1,
                                update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            WHERE id=? AND quota_state=? AND replay_generation=?
                            """,
                            consumed ? "CONSUMED" : "RELEASED",
                            reference,
                            id,
                            row.getQuotaState(),
                            row.getReplayGeneration())
                    == 1;
        } catch (RuntimeException unavailable) {
            // The business result and pending quota remain durable; retry only this idempotent compensation.
            return false;
        }
    }

    public void recoverExpired(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Recovery batch must be [1,1000]");
        transactions.executeWithoutResult(tx -> {
            List<JobEventDelivery> rows =
                    jdbc.query("""
                    SELECT * FROM job_event_delivery
                    WHERE state IN ('IN_FLIGHT','SENDING')
                      AND lease_until<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
                    """, BeanPropertyRowMapper.newInstance(JobEventDelivery.class), limit);
            for (JobEventDelivery row : rows) {
                String stage = object(row.getResultJson())
                        .getOrDefault("stage", "CLAIMED")
                        .toString();
                boolean uncertain = "SENDING".equals(row.getState()) || "SENDING".equals(stage);
                boolean reservationIntent = "RESERVING".equals(stage) || "RESERVED".equals(row.getQuotaState());
                Finish finish = classify(
                        row,
                        uncertain
                                ? JobNotificationBridge.Outcome.UNKNOWN
                                : JobNotificationBridge.Outcome.NOT_SENT_RETRYABLE,
                        now());
                jdbc.update(
                        """
                        UPDATE job_event_delivery
                        SET state=?,quota_state=?,result_json=?,next_attempt_at=?,finished_at=?,
                            lease_until=NULL,owner_epoch=owner_epoch+1,version=version+1,
                            update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=?
                        """,
                        finish.state(),
                        uncertain ? row.getQuotaState() : reservationIntent ? "RELEASE_PENDING" : "NONE",
                        result(row, uncertain ? "OWNER_LOST_AFTER_SEND" : "OWNER_LOST_BEFORE_SEND", null),
                        finish.nextAttemptAt(),
                        finish.finishedAt(),
                        row.getId());
            }
        });
    }

    /** Single source of replay eligibility, shared by the replay command and the read-only projection. */
    public static String replayBlockedReason(String state, String quotaState, boolean retained) {
        if (!Set.of("FAILED_FINAL", "DELIVERY_UNKNOWN").contains(state)) return "JOB_REPLAY_NOT_ALLOWED";
        if (!Set.of("NONE", "RELEASED", "CONSUMED").contains(quotaState)
                && !("DELIVERY_UNKNOWN".equals(state) && "RESERVED".equals(quotaState)))
            return "JOB_DELIVERY_QUOTA_PENDING";
        if (!retained) return "JOB_EVENT_NOT_RETAINED";
        return null;
    }

    public Map<String, Object> replay(
            long deliveryId, String requestId, int expectedVersion, String reason, long actorId) {
        if (requestId == null
                || requestId.isBlank()
                || requestId.length() > 128
                || expectedVersion < 1
                || reason == null
                || reason.isBlank()
                || reason.length() > 1000
                || actorId < 1)
            throw new IllegalArgumentException(
                    "Replay requires a bounded identity, expected version, reason and administrator");
        String requestHash = sha256("DELIVERY_REPLAY\n" + deliveryId + "\n" + expectedVersion);
        return transactions.execute(tx -> {
            List<String> events =
                    jdbc.queryForList("SELECT event_id FROM job_event_delivery WHERE id=?", String.class, deliveryId);
            JobOutbox retainedEvent = events.isEmpty() ? null : lockOutbox(events.getFirst());
            JobEventDelivery row = retainedEvent == null ? null : lockDelivery(deliveryId);
            List<JobCommandReceipt> existing = jdbc.query(
                    """
                    SELECT * FROM job_command_receipt
                    WHERE namespace='system' AND command_kind='DELIVERY_REPLAY'
                      AND target_ref=? AND request_id=?
                    FOR UPDATE
                    """,
                    BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                    Long.toString(deliveryId),
                    requestId);
            LocalDateTime now = now();
            if (!existing.isEmpty()) {
                JobCommandReceipt prior = existing.getFirst();
                if (!Objects.equals(prior.getActorId(), actorId)
                        || !Objects.equals(prior.getRequestHash(), requestHash))
                    throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
                Map<String, Object> stored = object(prior.getResultJson());
                boolean protectedReceipt =
                        "PENDING".equals(prior.getState()) || row != null && "DELIVERY_UNKNOWN".equals(row.getState());
                if ("TOMBSTONE".equals(prior.getState())
                        || stored.isEmpty()
                        || !protectedReceipt && prior.getExpiresAt() != null && !now.isBefore(prior.getExpiresAt()))
                    throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
                return stored;
            }
            if (retainedEvent == null
                    || row == null
                    || retainedEvent.getExpiresAt() != null && !now.isBefore(retainedEvent.getExpiresAt()))
                throw new BusinessException("JOB_EVENT_NOT_RETAINED");
            if (row.getVersion() != expectedVersion) throw new BusinessException("JOB_VERSION_CONFLICT");
            String blocked = replayBlockedReason(
                    row.getState(),
                    row.getQuotaState(),
                    retainedEvent.getExpiresAt() == null || now.isBefore(retainedEvent.getExpiresAt()));
            if (blocked != null) throw new BusinessException(blocked);
            int previousGeneration = row.getReplayGeneration() == null ? 0 : row.getReplayGeneration();
            int generation = Math.addExact(previousGeneration, 1);
            int changed = jdbc.update(
                    """
                    UPDATE job_event_delivery
                    SET state='PENDING',replay_generation=?,quota_state='NONE',quota_ref=NULL,
                        attempt_count=0,result_json=?,next_attempt_at=?,finished_at=NULL,expires_at=NULL,
                        owner_id=NULL,lease_until=NULL,owner_epoch=owner_epoch+1,version=version+1,update_time=?
                    WHERE id=? AND version=?
                    """,
                    generation,
                    json.writeValueAsString(Map.of("stage", "REPLAYED", "generationStartedAt", now.toString())),
                    now,
                    now,
                    deliveryId,
                    expectedVersion);
            if (changed != 1) throw new BusinessException("JOB_VERSION_CONFLICT");
            audit.append(
                    actorId,
                    "system",
                    "DELIVERY",
                    Long.toString(deliveryId),
                    "REPLAY",
                    row.getVersion().longValue(),
                    row.getVersion().longValue() + 1,
                    requestId,
                    Map.of(
                            "requestId",
                            requestId,
                            "reason",
                            safeText(reason, 1000),
                            "changedFields",
                            Map.of(
                                    "previousState",
                                    row.getState(),
                                    "previousResult",
                                    safeText(row.getResultJson(), 8000),
                                    "previousResultHash",
                                    sha256(Objects.toString(row.getResultJson(), "")),
                                    "previousQuotaState",
                                    row.getQuotaState(),
                                    "previousQuotaRef",
                                    Objects.toString(row.getQuotaRef(), ""),
                                    "replayGeneration",
                                    Map.of("from", previousGeneration, "to", generation))),
                    auditDays());
            Map<String, Object> response =
                    Map.of("deliveryId", Long.toString(deliveryId), "replayGeneration", generation);
            JobCommandReceipt receipt = new JobCommandReceipt();
            receipt.setNamespace("system");
            receipt.setCommandKind("DELIVERY_REPLAY");
            receipt.setTargetRef(Long.toString(deliveryId));
            receipt.setRequestId(requestId);
            receipt.setRequestHash(requestHash);
            receipt.setActorId(actorId);
            receipt.setState("DONE");
            receipt.setResultJson(json.writeValueAsString(response));
            receipt.setExpiresAt(retentionExpiry(retainedEvent, now));
            receipts.insert(receipt);
            jdbc.update("""
                    UPDATE job_outbox
                    SET state='PENDING',finished_at=NULL,expires_at=NULL,version=version+1,update_time=?
                    WHERE event_id=?
                    """, now, row.getEventId());
            jdbc.update("""
                    UPDATE job_event_delivery
                    SET expires_at=NULL,update_time=?,version=version+1
                    WHERE event_id=? AND expires_at IS NOT NULL
                    """, now, row.getEventId());
            return response;
        });
    }

    private LocalDateTime retentionExpiry(JobOutbox event, LocalDateTime since) {
        Map<String, Object> retention =
                JobPolicyRules.object(object(event.getPayloadJson()).get("retention"));
        int days = retention.containsKey("dedupDays") ? JobPolicyRules.integer(retention, "dedupDays", 0, 3650) : 30;
        return days == 0 ? null : since.plusDays(days);
    }

    private int auditDays() {
        return JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650);
    }

    private static String safeText(String text, int limit) {
        if (text == null) return "";
        String masked = LogSanitizer.mask(text)
                .replaceAll(
                        "(?i)((?:cookie|authorization|password|secret|access[_-]?token|refresh[_-]?token)[ ]*[:=]["
                                + " ]*)[^;\\r"
                                + "\\n"
                                + "]+",
                        "$1******");
        return masked.length() <= limit ? masked : masked.substring(0, limit);
    }

    private JobOutbox lockOutbox(String eventId) {
        List<JobOutbox> rows = jdbc.query(
                "SELECT * FROM job_outbox WHERE event_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobOutbox.class),
                eventId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private JobEventDelivery lockDelivery(long id) {
        List<JobEventDelivery> rows = jdbc.query(
                "SELECT * FROM job_event_delivery WHERE id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobEventDelivery.class),
                id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private JobNotificationBridge.Target target(JobEventDelivery delivery) {
        Map<String, Object> snapshot = json.readValue(delivery.getTargetSnapshotJson(), OBJECT);
        return new JobNotificationBridge.Target(
                delivery.getTargetKey(),
                String.valueOf(snapshot.getOrDefault("channel", delivery.getKind())),
                delivery.getTargetSnapshotJson());
    }

    private boolean dependencyStillCurrent(JobNotificationBridge.Target target) {
        Map<String, Object> snapshot = json.readValue(target.snapshotJson(), OBJECT);
        Object trigger = snapshot.get("triggerId");
        Object version = snapshot.get("subscriptionVersion");
        if (trigger == null || version == null) return false;
        Integer valid = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM job_trigger
                WHERE id=? AND type='DEPENDENCY' AND status='ACTIVE' AND subscription_version=?
                """, Integer.class, Long.parseLong(trigger.toString()), Integer.parseInt(version.toString()));
        return valid != null && valid == 1;
    }

    private static String notificationCode(String eventType) {
        return switch (eventType) {
            case "EXECUTION_FAILED", "EXECUTION_TIMED_OUT" -> "jobExecutionFailed";
            case "EXECUTION_UNKNOWN" -> "jobEffectUnknown";
            case "EXECUTION_SUCCEEDED", "EXECUTION_CANCELLED", "EXECUTION_SKIPPED", "EXECUTION_MISSED" -> null;
            default -> eventType;
        };
    }

    private List<JobNotificationBridge.Target> dependencyTargets(String eventId, String payloadJson) {
        Map<String, Object> payload = object(payloadJson);
        Object value = payload.get("dependencyRecipients");
        if (!(value instanceof Collection<?> values)) return List.of();
        List<JobNotificationBridge.Target> targets = new ArrayList<>();
        for (Object candidate : values) {
            Map<String, Object> row = object(json.writeValueAsString(candidate));
            String trigger = String.valueOf(row.get("triggerId"));
            String version = String.valueOf(row.get("subscriptionVersion"));
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("format", 1);
            snapshot.put("channel", "DEPENDENCY");
            snapshot.put("eventId", eventId);
            snapshot.putAll(row);
            targets.add(new JobNotificationBridge.Target(
                    "DEPENDENCY:" + trigger + ":" + version + ":" + eventId,
                    "DEPENDENCY",
                    json.writeValueAsString(snapshot)));
        }
        return List.copyOf(targets);
    }

    private Map<String, String> payload(String encoded) {
        Map<String, Object> raw = object(encoded);
        Map<String, String> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> {
            if (value != null && !"retention".equals(key) && !"dependencyRecipients".equals(key))
                result.put(key, String.valueOf(value));
        });
        return result;
    }

    private Map<String, Object> object(String encoded) {
        return encoded == null || encoded.isBlank() ? Map.of() : json.readValue(encoded, OBJECT);
    }

    private String sha256(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
    }

    private record OutboxSeed(String eventId, String eventType, String payloadJson) {}

    private record Finish(
            String state,
            LocalDateTime nextAttemptAt,
            LocalDateTime finishedAt,
            boolean settleKnown,
            boolean consumed) {}
}
