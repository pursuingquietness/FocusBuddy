package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

/** Additional submission options are confined to the isolated job API. */
public record TaskSuggestionJobRequest(String description, boolean forceNew) {
    public TaskSuggestionJobRequest {
        description = new TaskSuggestionRequest(description).description();
    }

    public static TaskSuggestionJobRequest from(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("description").isTextual()) {
            throw new IllegalArgumentException("A task description is required");
        }
        var force = body.get("forceNew");
        if (body.size() != (force == null ? 1 : 2) || (force != null && !force.isBoolean())) {
            throw new IllegalArgumentException("Invalid suggestion job options");
        }
        return new TaskSuggestionJobRequest(body.get("description").textValue(), force != null && force.booleanValue());
    }
}
