package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Strict JSON for the confirmed create-and-start action; the task comes from the path. */
public record SessionStartRequest(Long stepId, int durationSeconds) {
    private static final Set<String> FIELDS = Set.of("stepId", "durationSeconds");

    public static SessionStartRequest from(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid();
        var names = new ArrayList<String>();
        body.fieldNames().forEachRemaining(names::add);
        if (!FIELDS.containsAll(names) || new HashSet<>(names).size() != names.size()) throw invalid();
        var stepId = body.get("stepId");
        if (stepId != null && !stepId.isNull() && (!stepId.isIntegralNumber() || !stepId.canConvertToLong())) {
            throw invalid();
        }
        var duration = body.get("durationSeconds");
        if (duration == null || !duration.isIntegralNumber() || !duration.canConvertToInt()) throw invalid();
        return new SessionStartRequest(stepId == null || stepId.isNull() ? null : stepId.longValue(),
                duration.intValue());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid session start request");
    }
}
