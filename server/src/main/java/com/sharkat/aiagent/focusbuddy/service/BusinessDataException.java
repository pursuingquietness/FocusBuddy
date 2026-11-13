package com.sharkat.aiagent.focusbuddy.service;

/** Domain errors; a future HTTP controller can map reasons without exposing SQL details. */
public final class BusinessDataException extends RuntimeException {
    public enum Reason { FORBIDDEN, NOT_FOUND, CONFLICT }
    private final Reason reason;

    public BusinessDataException(Reason reason) {
        super("Business operation rejected: " + reason);
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
