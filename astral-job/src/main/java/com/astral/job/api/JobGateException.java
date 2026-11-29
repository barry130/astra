package com.astral.job.api;

/** Recoverable local execution gate; administrative authorization errors use the host BusinessException instead. */
public final class JobGateException extends RuntimeException {
    private final String reasonCode;
    private final boolean authorizationRequired;

    public JobGateException(String reasonCode) {
        this(reasonCode, false);
    }

    public JobGateException(String reasonCode, boolean authorizationRequired) {
        super(reasonCode);
        if (reasonCode == null || !reasonCode.matches("[A-Z][A-Z0-9_]{0,63}")) {
            throw new IllegalArgumentException("A bounded gate reason is required");
        }
        this.reasonCode = reasonCode;
        this.authorizationRequired = authorizationRequired;
    }

    public String reasonCode() {
        return reasonCode;
    }

    public boolean authorizationRequired() {
        return authorizationRequired;
    }
}
