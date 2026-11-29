package com.astral.job.api;

import java.util.List;
import java.util.Map;

/** Host notification rules and transports; persistent ownership stays in the job delivery ledger. */
public interface JobNotificationBridge {
    record Target(String key, String channel, String snapshotJson) {}

    /** A stable quota reference must be persisted before any remote transmission. */
    record Quota(String reference, boolean reserved) {}

    enum Outcome {
        NOT_SENT_RETRYABLE,
        CONFIRMED_SENT,
        CONFIRMED_REJECTED,
        UNKNOWN
    }

    record SendResult(Outcome outcome, String transportStage, String remoteReceipt) {}

    /** An entire event exceeds the recipient cap; callers must preserve it for manual resolution. */
    final class RecipientLimitException extends IllegalStateException {
        public RecipientLimitException() {
            super("RECIPIENT_LIMIT");
        }
    }

    /** Freezes a consistent rules/template snapshot; the caller persists the complete plan exactly once. */
    List<Target> plan(String eventCode, Map<String, String> payload);

    /** Rechecks current rule, recipient and provider authorization without changing the frozen content. */
    boolean eligible(Target target);

    /** Repeated calls for deliveryKey:replayGeneration consume at most one quota unit. */
    Quota reserveQuota(Target target, String deliveryKey, String priorReference);

    /** Called only after a durable known outcome; UNKNOWN retains its reservation. */
    void settleQuota(Target target, String deliveryKey, String reference, boolean consumed);

    /**
     * One transmission, with no ambiguous-result failover. INAPP requires the caller's delivery transaction;
     * EMAIL/SMS require no active transaction. The delivery owner provides fencing and retries.
     */
    SendResult sendOnce(Target target, String deliveryKey);
}
