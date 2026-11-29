package com.astral.job.api;

import com.astral.dao.entity.JobExecution;

/** Plugin ledger retention under the already held Definition, domain and Execution parent locks. */
public interface JobRetentionParticipant {
    String namespace();

    /** True while a domain effect, lease or other live fact still requires the complete execution. */
    boolean protectsExecution(JobExecution execution);

    /** Detach nullable execution links, preserving durable execution references and independent expiries. */
    void detachExecution(JobExecution execution);

    /** Called after graph/calendar/Definition parents and before execution/ledger tails. No user permission or plugin-enabled gate. */
    default void lockDefinitionParents(long definitionId) {}

    record Cursor(java.time.LocalDateTime expiresAt, long id) {
        public Cursor {
            if (expiresAt == null || id < 1) throw new IllegalArgumentException("Invalid plugin retention cursor");
        }
    }

    record Batch(
            int scanned,
            int deleted,
            int protectedCount,
            int alreadyGone,
            int failed,
            Cursor nextCursor,
            boolean hasMore) {}

    /** Registered domain ledgers; each implementation owns its table names, terminal-state rules and parent locks. */
    default java.util.List<String> ledgers() {
        return java.util.List.of();
    }

    default long remainingDue(String ledger) {
        throw new IllegalArgumentException("Unknown plugin ledger");
    }

    default Batch cleanupLedger(String ledger, Cursor after, int limit, boolean preview, Runnable checkpoint) {
        throw new IllegalArgumentException("Unknown plugin retention ledger");
    }

    /** Receipts can outlive execution details. Unknown namespaces default to protection rather than inferred ownership. */
    default boolean protectsCommandReceipt(java.util.Map<String, Object> receipt) {
        return true;
    }

    default boolean protectsAudit(java.util.Map<String, Object> audit) {
        return true;
    }

    default boolean ownsOutboxType(String aggregateType) {
        return false;
    }

    default boolean protectsOutbox(java.util.Map<String, Object> outbox) {
        return true;
    }
}
