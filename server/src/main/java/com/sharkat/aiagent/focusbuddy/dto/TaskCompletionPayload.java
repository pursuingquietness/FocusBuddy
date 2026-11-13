package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/** Audit payload for TASK_COMPLETED: who confirmed the transition and from which task status. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record TaskCompletionPayload(int schemaVersion, long taskId, String fromStatus, String toStatus, String source) {
    public TaskCompletionPayload {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unsupported task event version");
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task event reference");
        if (!"TODO".equals(fromStatus) && !"IN_PROGRESS".equals(fromStatus)) {
            throw new IllegalArgumentException("Invalid task event source status");
        }
        if (!"COMPLETED".equals(toStatus)) throw new IllegalArgumentException("Invalid task event target status");
        if (!"USER".equals(source)) throw new IllegalArgumentException("Invalid task event source");
    }
}
