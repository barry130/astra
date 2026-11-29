package com.astral.job.execution;

public enum ExecutionState {
    SCHEDULED,
    READY,
    RUNNING,
    RETRY_WAIT,
    WAITING_AUTH,
    BLOCKED,
    UNKNOWN,
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    CANCELLED,
    SKIPPED;

    public boolean terminal() {
        return switch (this) {
            case SUCCEEDED, FAILED, TIMED_OUT, CANCELLED, SKIPPED -> true;
            default -> false;
        };
    }

    public boolean occupiesConcurrencySlot() {
        return switch (this) {
            case SCHEDULED, READY, RUNNING, RETRY_WAIT, WAITING_AUTH, BLOCKED, UNKNOWN -> true;
            default -> false;
        };
    }

    public boolean mayStart() {
        return this == READY;
    }
}
