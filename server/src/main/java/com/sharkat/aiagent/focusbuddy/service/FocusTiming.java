package com.sharkat.aiagent.focusbuddy.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * Single source of truth for FocusBuddy timer arithmetic. The injected clock decides "now"; the
 * stored absolute deadline decides how much time is left. Remaining seconds are rounded up, so a
 * visible 1 still means part of a second remains, while a due or overdue timer is always 0.
 */
public final class FocusTiming {
    private final Clock clock;

    public FocusTiming(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Instant now() {
        return clock.instant();
    }

    /** Current time as the UTC offset value stored in TIMESTAMPTZ columns. */
    public OffsetDateTime nowUtc() {
        return utc(now());
    }

    /** Deadline that starts {@code seconds} from the current instant. */
    public OffsetDateTime dueAtAfter(int seconds) {
        return utc(now().plusSeconds(seconds));
    }

    public static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    public static OffsetDateTime dueAt(OffsetDateTime startAt, int durationSeconds) {
        return startAt.plusSeconds(durationSeconds);
    }

    /** Seconds left at {@code now}, rounded up and clamped to the configured duration. */
    public static int remainingSeconds(Instant now, OffsetDateTime dueAt, int durationSeconds) {
        if (dueAt == null) return 0;
        Duration remaining = Duration.between(now, dueAt.toInstant());
        if (remaining.isNegative() || remaining.isZero()) return 0;
        long seconds = remaining.getSeconds() + (remaining.getNano() > 0 ? 1 : 0);
        return (int) Math.min(durationSeconds, seconds);
    }

    /** A due deadline is already expired; exactly at the deadline counts as expired. */
    public static boolean expired(Instant now, OffsetDateTime dueAt) {
        return dueAt != null && !dueAt.toInstant().isAfter(now);
    }
}
