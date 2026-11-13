package com.sharkat.aiagent.focusbuddy.service;

/** Stable failure category, deliberately without upstream messages or model content. */
public final class TaskSuggestionException extends RuntimeException {
    public enum Reason { INVALID_MODEL_OUTPUT, MODEL_TIMEOUT, MODEL_UNAVAILABLE, MODEL_BUSY }
    private final Reason reason;

    public TaskSuggestionException(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
