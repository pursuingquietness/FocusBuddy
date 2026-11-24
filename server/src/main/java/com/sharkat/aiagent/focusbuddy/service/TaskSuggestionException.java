package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;

/** Stable failure category, deliberately without upstream messages or model content. */
public final class TaskSuggestionException extends RuntimeException {
    public enum Reason {
        INVALID_MODEL_OUTPUT, MODEL_TIMEOUT, MODEL_UNAVAILABLE, MODEL_BUSY,
        GLOBAL_RATE_LIMITED, GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED
    }
    private final Reason reason;
    private final ProviderOutcome providerOutcome;

    public TaskSuggestionException(Reason reason) {
        this(reason, null);
    }

    TaskSuggestionException(Reason reason, ProviderOutcome providerOutcome) {
        super(reason.name());
        this.reason = reason;
        this.providerOutcome = providerOutcome;
    }

    public Reason reason() { return reason; }
    ProviderOutcome providerOutcome() { return providerOutcome; }
}
