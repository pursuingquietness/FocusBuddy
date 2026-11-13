package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/**
 * Audit payload for STEP_COMPLETED. The event table has no step_id column, so the validated
 * payload carries the step reference and the applied transition.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record StepCompletionPayload(int schemaVersion, long taskId, long stepId,
                                    String fromStatus, String toStatus, String source) {
    public StepCompletionPayload {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unsupported step event version");
        if (taskId <= 0 || stepId <= 0) throw new IllegalArgumentException("Invalid step event reference");
        if (!"TODO".equals(fromStatus)) throw new IllegalArgumentException("Invalid step event source status");
        if (!"COMPLETED".equals(toStatus)) throw new IllegalArgumentException("Invalid step event target status");
        if (!"USER".equals(source)) throw new IllegalArgumentException("Invalid step event source");
    }
}
