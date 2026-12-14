package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import java.util.UUID;

/** Conversation IDs select a window, never a user; clients cannot submit history or identity. */
public record FocusBuddyChatRequest(String message, UUID conversationId, String category, HelpContext context) {
    public FocusBuddyChatRequest(String message, UUID conversationId, String category) {
        this(message, conversationId, category, null);
    }

    public record HelpContext(long taskId, Long stepId, Long sessionId) {
        static HelpContext from(JsonNode node) {
            if (node == null) return null;
            if (!node.isObject() || !node.has("taskId") || node.properties().stream()
                    .anyMatch(field -> !Set.of("taskId", "stepId", "sessionId").contains(field.getKey())
                            || !field.getValue().isIntegralNumber() || !field.getValue().canConvertToLong()
                            || field.getValue().longValue() <= 0)) {
                throw new IllegalArgumentException("Invalid help context");
            }
            return new HelpContext(node.get("taskId").longValue(),
                    node.has("stepId") ? node.get("stepId").longValue() : null,
                    node.has("sessionId") ? node.get("sessionId").longValue() : null);
        }
    }
    public FocusBuddyChatRequest(String message) {
        this(message, null, null);
    }

    public FocusBuddyChatRequest {
        message = BusinessText.required(message, 2000, "message");
        if (context != null && category != null) throw new IllegalArgumentException("Help does not use history");
        if (category != null) category = new TaskHistoryQuery(category, 1).category();
    }

    public static FocusBuddyChatRequest from(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("message").isTextual()
                || body.properties().stream().anyMatch(field -> !Set.of("message", "conversationId", "category", "context").contains(field.getKey()))
                || (body.has("conversationId") && !body.path("conversationId").isTextual())
                || (body.has("category") && !body.path("category").isTextual())) {
            throw new IllegalArgumentException("A chat message is required");
        }
        UUID conversation = null;
        if (body.has("conversationId")) {
            String supplied = body.get("conversationId").textValue();
            conversation = UUID.fromString(supplied);
            if (!conversation.toString().equalsIgnoreCase(supplied)) throw new IllegalArgumentException("Invalid conversation ID");
        }
        return new FocusBuddyChatRequest(body.get("message").textValue(), conversation,
                body.has("category") ? body.get("category").textValue() : null, HelpContext.from(body.get("context")));
    }
}
