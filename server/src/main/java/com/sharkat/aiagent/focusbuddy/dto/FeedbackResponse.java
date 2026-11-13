package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sharkat.aiagent.focusbuddy.model.TaskEvent;

import java.time.OffsetDateTime;

/** Public view of one user-reported feedback event; ownership and payload internals stay hidden. */
public record FeedbackResponse(long id, long taskId, Long sessionId, boolean reportedStarted,
                               @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime createdAt) {
    public static FeedbackResponse from(TaskEvent event) {
        return new FeedbackResponse(event.id(), event.taskId(), event.sessionId(),
                "USER_REPORTED_STARTED".equals(event.eventType()), event.createdAt());
    }
}
