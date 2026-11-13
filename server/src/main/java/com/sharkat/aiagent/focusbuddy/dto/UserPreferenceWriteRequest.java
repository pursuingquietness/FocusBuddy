package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

/** Single explicit setting; ownership and timestamps are never accepted from clients. */
public record UserPreferenceWriteRequest(String key, String value, String source) {
    private static final Set<String> FIELDS = Set.of("key", "value", "source");
    private static final Set<String> REPLY_STYLES = Set.of("简短", "详细");
    private static final Set<String> DEADLINE_ORDER_KEYS = Set.of("task_deadline_order", "step_deadline_order");
    private static final Set<String> ORDER_MODE_KEYS = Set.of("task_order_mode", "step_order_mode");

    public UserPreferenceWriteRequest {
        if (!within(key, 64) || !within(value, 1000) || !within(source, 16)
                || !validSetting(key, value) || !"USER".equals(source)) {
            throw invalid();
        }
    }

    private static boolean validSetting(String key, String value) {
        if (DEADLINE_ORDER_KEYS.contains(key)) return "asc".equals(value) || "desc".equals(value);
        if (ORDER_MODE_KEYS.contains(key)) return Set.of("deadline", "custom", "random").contains(value);
        return "reply_style".equals(key) && REPLY_STYLES.contains(value);
    }

    public static boolean isTaskOrderingKey(String key) {
        return key != null && (DEADLINE_ORDER_KEYS.contains(key) || ORDER_MODE_KEYS.contains(key));
    }

    public static UserPreferenceWriteRequest from(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != FIELDS.size()) throw invalid();
        var names = body.fieldNames();
        while (names.hasNext()) if (!FIELDS.contains(names.next())) throw invalid();
        for (String field : FIELDS) {
            if (!body.has(field) || !body.get(field).isTextual()) throw invalid();
        }
        return new UserPreferenceWriteRequest(body.get("key").textValue(), body.get("value").textValue(), body.get("source").textValue());
    }

    private static boolean within(String text, int maximum) {
        return text != null && !text.isBlank() && text.codePointCount(0, text.length()) <= maximum;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid explicit preference setting");
    }
}
