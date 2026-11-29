package com.astral.job.api;

import java.util.Map;
import java.util.Set;

/** Registered application code is the only executable task type; configuration is data. */
public interface JobHandler {
    String type();

    default String displayName() {
        return type();
    }

    Map<String, Object> parameterSchema();

    Set<Capability> capabilities();

    /** Must validate without performing network or other external actions. */
    void validate(Map<String, Object> parameters);

    JobResult execute(JobContext context) throws Exception;

    /** Queries existing effects only. It must never submit a new business action. */
    JobResult reconcile(JobContext context) throws Exception;

    /** Optional domain writes in the fenced completion transaction. Must not perform external I/O. */
    default void persistResult(JobContext context, JobResult result) {}

    /** Manual evidence resolution; implement domain ledger updates here, within the same transaction. No external I/O. */
    default void persistResolution(JobContext context, JobResult result) {
        persistResult(context, result);
    }

    enum Capability {
        READ_ONLY,
        IDEMPOTENT,
        RECONCILABLE,
        HTTP,
        BROWSER
    }
}
