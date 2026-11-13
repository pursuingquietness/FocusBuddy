package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/** Audit payload for USER_REPORTED_*: the user's own statement, never derived from timer events. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record UserReportedPayload(int schemaVersion, long taskId, Long sessionId, boolean reportedStarted, String source) {
    public UserReportedPayload {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unsupported task event version");
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task event reference");
        if (sessionId != null && sessionId <= 0) throw new IllegalArgumentException("Invalid task event session");
        if (!"USER".equals(source)) throw new IllegalArgumentException("Invalid task event source");
    }
}
