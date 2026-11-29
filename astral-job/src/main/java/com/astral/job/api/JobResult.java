package com.astral.job.api;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** A handler's observation; the kernel decides and persists the resulting state transition. */
public record JobResult(
        Outcome outcome,
        String reasonCode,
        String errorCategory,
        Instant availableAt,
        Map<String, Object> checkpoint,
        Map<String, Object> evidence) {
    public JobResult {
        Objects.requireNonNull(outcome, "outcome");
        checkpoint = checkpoint == null ? Map.of() : Map.copyOf(checkpoint);
        evidence = evidence == null ? Map.of() : Map.copyOf(evidence);
        if (reasonCode == null || reasonCode.isBlank() || reasonCode.length() > 64) {
            throw new IllegalArgumentException("A bounded machine reason is required");
        }
        if (errorCategory != null && errorCategory.length() > 64) {
            throw new IllegalArgumentException("Error category exceeds 64 characters");
        }
        if (outcome == Outcome.YIELD && availableAt == null) {
            throw new IllegalArgumentException("Yield requires a future availability");
        }
        if ((outcome == Outcome.SUCCESS || outcome == Outcome.ALREADY_DONE) && evidence.isEmpty()) {
            throw new IllegalArgumentException("Success requires evidence");
        }
    }

    public enum Outcome {
        SUCCESS,
        ALREADY_DONE,
        AUTH_REQUIRED,
        BLOCKED,
        RETRYABLE_FAILURE,
        FINAL_FAILURE,
        UNKNOWN,
        YIELD
    }
}
