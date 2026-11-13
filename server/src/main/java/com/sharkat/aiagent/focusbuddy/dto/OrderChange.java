package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

public record OrderChange(long version, Action action, long id, int direction, int links) {
    public enum Action { MOVE, SHUFFLE, FLEXIBLE }

    public static OrderChange from(JsonNode body) {
        if (body == null || !body.isObject() || !body.path("action").isTextual()) throw invalid();
        var action = Action.valueOf(body.path("action").textValue());
        long version = integer(body.path("version"));
        if (version < 0) throw invalid();
        Set<String> fields = switch (action) {
            case MOVE -> Set.of("version", "action", "id", "direction");
            case SHUFFLE -> Set.of("version", "action");
            case FLEXIBLE -> Set.of("version", "action", "links");
        };
        if (body.size() != fields.size() || fields.stream().anyMatch(key -> !body.has(key))) throw invalid();

        return switch (action) {
            case MOVE -> {
                long id = integer(body.get("id"));
                long direction = integer(body.get("direction"));
                if (id <= 0 || (direction != -1 && direction != 1)) throw invalid();
                yield new OrderChange(version, action, id, (int) direction, 0);
            }
            case SHUFFLE -> new OrderChange(version, action, 0, 0, 0);
            case FLEXIBLE -> {
                var values = body.get("links");
                if (!values.isArray() || values.size() > 4) throw invalid();
                int mask = 0;
                for (var value : values) {
                    long position = integer(value);
                    if (position < 1 || position > 4) throw invalid();
                    int link = 1 << (position - 1);
                    if ((mask & link) != 0) throw invalid();
                    mask |= link;
                }
                yield new OrderChange(version, action, 0, 0, mask);
            }
        };
    }

    private static long integer(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw invalid();
        return value.longValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid order request");
    }
}
