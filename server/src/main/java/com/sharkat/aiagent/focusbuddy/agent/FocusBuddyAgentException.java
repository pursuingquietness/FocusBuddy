package com.sharkat.aiagent.focusbuddy.agent;

/** Stable public categories; provider messages and tool arguments must not enter HTTP errors. */
public final class FocusBuddyAgentException extends RuntimeException {
    public enum Reason {
        MODEL_UNAVAILABLE, MODEL_DISCONNECTED, MODEL_TIMEOUT, MODEL_BUSY, INVALID_MODEL_OUTPUT,
        GLOBAL_RATE_LIMITED, GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED,
        AGENT_LIMIT_REACHED, TOOL_NOT_ALLOWED, TOOL_FAILURE, INVALID_EVIDENCE, EVIDENCE_UNAVAILABLE
    }

    private final Reason reason;

    public FocusBuddyAgentException(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
