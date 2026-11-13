package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

public final class TaskDeadline {
    private TaskDeadline() { }

    public static OffsetDateTime fromEdit(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("deadlineAt")) {
            throw new IllegalArgumentException("Expected deadlineAt");
        }
        return parse(body.get("deadlineAt"));
    }

    public static OffsetDateTime parse(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException("Invalid deadline");
        return parse(value.textValue());
    }

    static OffsetDateTime parse(String value) {
        if (value.length() > 40) throw new IllegalArgumentException("Invalid deadline");
        try {
            return normalize(OffsetDateTime.parse(value));
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("Expected a date and time with a UTC offset");
        }
    }

    static OffsetDateTime normalize(OffsetDateTime value) {
        if (value == null) return null;
        // Match browser precision so storage, comparisons and retries agree on the same instant.
        var utc = value.withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        if (utc.getYear() < 1 || utc.getYear() > 9999) throw new IllegalArgumentException("Deadline out of range");
        return utc;
    }
}
