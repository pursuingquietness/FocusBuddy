package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.Set;

/** Strict body for POST /focusbuddy/tasks/{id}/feedback. */
public record FeedbackRequest(Long sessionId, boolean reportedStarted) {
    private static final Set<String> FIELDS = Set.of("sessionId", "reportedStarted");

    public static FeedbackRequest from(JsonNode root) {
        if (root == null || !root.isObject()) throw invalid();
        var seen = new HashSet<String>();
        root.fieldNames().forEachRemaining(seen::add);
        if (!FIELDS.containsAll(seen) || seen.size() != root.size()) throw invalid();
        Long sessionId = null;
        if (root.has("sessionId")) {
            JsonNode node = root.get("sessionId");
            if (node.isNull()) {
                throw invalid();
            }
            if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() <= 0) throw invalid();
            sessionId = node.asLong();
        }
        JsonNode reported = root.get("reportedStarted");
        if (reported == null || !reported.isBoolean()) throw invalid();
        return new FeedbackRequest(sessionId, reported.asBoolean());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid feedback request");
    }
}
