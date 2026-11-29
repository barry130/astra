package com.astral.job.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Fenced capability supplied to handlers. All mutations go through the kernel control port. */
public record JobContext(
        long executionId,
        long attemptId,
        long ownerEpoch,
        Instant deadline,
        Map<String, Object> parameters,
        Map<String, Object> snapshot,
        boolean reconciliation,
        Control control) {
    public JobContext {
        if (executionId <= 0 || attemptId <= 0 || ownerEpoch <= 0) {
            throw new IllegalArgumentException("Invalid execution ownership");
        }
        Objects.requireNonNull(deadline, "deadline");
        parameters = Map.copyOf(parameters);
        snapshot = Map.copyOf(snapshot);
        Objects.requireNonNull(control, "control");
    }

    /** Checks current lease, epoch, cancellation and namespace gates before every remote action. */
    public void checkActive() {
        control.checkActive(this);
    }

    /** Acquires shared request-rate budget immediately before a read-only remote request. */
    public void beforeRead() {
        control.beforeRead(this);
    }

    /** Call only after all requests and isolated browser contexts from this execute attempt are closed. */
    public void reportStopped() {
        if (reconciliation) throw new IllegalStateException("A reconciler cannot attest an earlier worker's stop");
        control.reportStopped(this);
    }

    /** Register a transport/context whose close method confirms physical request termination. */
    public Scope manage(AutoCloseable resource) {
        return control.manage(this, Objects.requireNonNull(resource, "resource"));
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public long definitionId() {
        return Long.parseLong(Objects.requireNonNull(snapshot.get("definitionId"), "definitionId")
                .toString());
    }

    public EffectHandle prepareEffect(String stepId, EffectKind kind, Map<String, Object> journalReference) {
        return prepareEffect(stepId, kind, journalReference, ignored -> {});
    }

    /** The callback is for local database writes only and executes atomically with the host journal. */
    public EffectHandle prepareEffect(
            String stepId,
            EffectKind kind,
            Map<String, Object> journalReference,
            Consumer<EffectHandle> recordPrepared) {
        if (reconciliation || Objects.requireNonNull(kind) == EffectKind.READ_ONLY) {
            throw new IllegalStateException("A reconciliation cannot prepare a new effect");
        }
        return control.prepareEffect(this, stepId, kind, Map.copyOf(journalReference), recordPrepared);
    }

    /** Only a successful return authorizes the start of network I/O; never send inside the callback. */
    public void markEffectSent(EffectHandle handle, Runnable recordSent) {
        if (reconciliation) {
            throw new IllegalStateException("A reconciliation cannot send a new effect");
        }
        control.markEffectSent(this, handle, recordSent);
    }

    public void confirmEffect(EffectHandle handle, EffectOutcome outcome, Map<String, Object> evidence) {
        confirmEffect(handle, outcome, evidence, () -> {});
    }

    public void confirmEffect(
            EffectHandle handle, EffectOutcome outcome, Map<String, Object> evidence, Runnable recordOutcome) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(outcome, "outcome");
        control.confirmEffect(this, handle, outcome, Map.copyOf(evidence), recordOutcome);
    }

    public List<PendingEffect> pendingEffects() {
        return control.pendingEffects(this);
    }

    public void log(String eventCode, String level, Map<String, Object> sanitizedDetails) {
        control.log(this, eventCode, level, Map.copyOf(sanitizedDetails));
    }

    public enum EffectKind {
        READ_ONLY,
        IDEMPOTENT_WRITE,
        NON_IDEMPOTENT_WRITE
    }

    public enum EffectOutcome {
        CONFIRMED_SUCCESS,
        CONFIRMED_FAILURE,
        UNKNOWN
    }

    /** Only the kernel can issue a committed effect identity accepted by a managed transport. */
    public record EffectHandle(String effectId, long executionId, long attemptId, long ownerEpoch) {
        public EffectHandle {
            Objects.requireNonNull(effectId, "effectId");
        }
    }

    public record PendingEffect(
            EffectHandle handle, String stepId, EffectKind kind, Map<String, Object> journalReference) {}

    public interface Control {
        void checkActive(JobContext context);

        void beforeRead(JobContext context);

        void reportStopped(JobContext context);

        Scope manage(JobContext context, AutoCloseable resource);

        EffectHandle prepareEffect(
                JobContext context,
                String stepId,
                EffectKind kind,
                Map<String, Object> journalReference,
                Consumer<EffectHandle> recordPrepared);

        void markEffectSent(JobContext context, EffectHandle handle, Runnable recordSent);

        void confirmEffect(
                JobContext context,
                EffectHandle handle,
                EffectOutcome outcome,
                Map<String, Object> evidence,
                Runnable recordOutcome);

        List<PendingEffect> pendingEffects(JobContext context);

        void log(JobContext context, String eventCode, String level, Map<String, Object> sanitizedDetails);
    }
}
