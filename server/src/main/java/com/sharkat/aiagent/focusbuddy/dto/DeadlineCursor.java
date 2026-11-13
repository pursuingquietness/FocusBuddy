package com.sharkat.aiagent.focusbuddy.dto;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;

/** Carries the previous page boundary itself, even if the referenced task is later edited. */
public record DeadlineCursor(OffsetDateTime deadlineAt, long id) {
    public String encode(String order) {
        String value = order + "|" + (deadlineAt == null ? "" : deadlineAt) + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.US_ASCII));
    }

    public static DeadlineCursor decode(String cursor, String order) {
        if (cursor == null) return null;
        if (cursor.length() > 100) throw new IllegalArgumentException("Invalid deadline cursor");
        var parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII).split("\\|", -1);
        if (parts.length != 3 || !order.equals(parts[0])) throw new IllegalArgumentException("Invalid deadline cursor");
        long id = Long.parseLong(parts[2]);
        if (id <= 0) throw new IllegalArgumentException("Invalid deadline cursor");
        return new DeadlineCursor(parts[1].isEmpty() ? null : TaskDeadline.parse(parts[1]), id);
    }
}
