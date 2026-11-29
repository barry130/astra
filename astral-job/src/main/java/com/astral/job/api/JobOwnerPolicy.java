package com.astral.job.api;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/** Namespace-owned checks shared by dispatch, public services and execution entry points. */
public interface JobOwnerPolicy {
    String namespace();

    boolean isAvailable();

    void authorize(String action, long definitionId);

    void validateParameters(Map<String, Object> parameters);

    /** Resolve immutable ownership from the registered owner and frozen execution identity. */
    default JobCircuitScope circuitScope(JobContext context) {
        return JobCircuitScope.definition(namespace(), context.definitionId());
    }

    /** Resource scopes need an explicit plugin authorization implementation and never fall back to host authority. */
    default void authorizeCircuit(String action, JobCircuitScope scope) {
        if (!namespace().equals(scope.ownerNamespace()) || scope.kind() != JobCircuitScope.Kind.DEFINITION)
            throw new com.astral.common.exception.BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
        authorize(action, scope.definitionId());
    }

    /** Runs after Definition and before Resource/Circuit locks. */
    default void lockCircuitParents(JobCircuitScope scope) {}

    /** Shared resources must resolve one common server policy rather than an arbitrary task's overrides. */
    default Map<String, Object> circuitPolicy(
            JobCircuitScope scope, JobContext context, Map<String, Object> definitionPolicy) {
        if (!namespace().equals(scope.ownerNamespace()) || scope.kind() != JobCircuitScope.Kind.DEFINITION)
            throw new com.astral.common.exception.BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
        return Map.copyOf(definitionPolicy);
    }

    /** Snapshot immutable business identity in the materialization transaction, after its Definition lock. */
    default Snapshot freeze(SnapshotRequest request) {
        return new Snapshot(Map.of(), null, null, null);
    }

    /** Acquire necessary domain parents after the Definition lock, before Execution or resources. No I/O. */
    default void lockExecutionParents(JobContext context) {}

    /** Check worker authorization at the external-action boundary. This method must not do external I/O. */
    void checkBeforeExternalAction(JobContext context);

    /** Query-only authorization may differ from write gates; revoked credentials must still be rejected. */
    default void checkBeforeReconciliation(JobContext context) {
        checkBeforeExternalAction(context);
    }

    record SnapshotRequest(
            long definitionId,
            String jobCode,
            int definitionVersion,
            Instant scheduledFor,
            Map<String, Object> parameters) {}

    record Snapshot(Map<String, Object> data, String businessKey, LocalDate businessDate, Instant runBefore) {
        public Snapshot {
            data = Map.copyOf(data);
        }
    }
}
