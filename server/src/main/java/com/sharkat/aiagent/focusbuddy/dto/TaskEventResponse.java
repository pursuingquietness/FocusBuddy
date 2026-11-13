package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.sharkat.aiagent.focusbuddy.model.TaskEventDetails;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;

/** IDs stay decimal strings through browser clients; payload is a server-created public projection. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record TaskEventResponse(String eventId, String eventTime, String eventType, String taskId,
                                String taskTitle, String category, TaskStatus currentTaskStatus,
                                String sessionId, JsonNode payload) {
    public static TaskEventResponse from(TaskEventDetails details, JsonNode publicPayload) {
        var event = details.event();
        return new TaskEventResponse(Long.toString(event.id()), event.createdAt().toString(), event.eventType(),
                Long.toString(event.taskId()), details.taskTitle(), details.category(), details.currentTaskStatus(),
                event.sessionId() == null ? null : Long.toString(event.sessionId()), publicPayload);
    }
}
