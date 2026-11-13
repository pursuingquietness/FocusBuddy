package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

/** A current task description only; caller-controlled identity and history are not accepted. */
public record TaskSuggestionRequest(String description) {
    public TaskSuggestionRequest {
        description = BusinessText.required(description, 2000, "description");
    }

    public static TaskSuggestionRequest from(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.path("description").isTextual()) {
            throw new IllegalArgumentException("A task description is required");
        }
        return new TaskSuggestionRequest(body.get("description").textValue());
    }
}
