package com.astral.job.schedule;

public enum ConcurrencyPolicy {
    SERIAL,
    SKIP_IF_RUNNING,
    PARALLEL,
    REPLACE
}
