package com.sharkat.aiagent.focusbuddy.dto;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Explicit, bounded instants; adjacent half-open windows do not double-count their boundary. */
public record StatisticsRange(OffsetDateTime from, OffsetDateTime to) {
    public StatisticsRange {
        if (from == null || to == null) throw new IllegalArgumentException("Statistics require both endpoints");
        from = from.withOffsetSameInstant(ZoneOffset.UTC);
        to = to.withOffsetSameInstant(ZoneOffset.UTC);
        // PostgreSQL timestamps have microsecond precision; reject input the driver would round.
        if (from.getNano() % 1000 != 0 || to.getNano() % 1000 != 0
                || from.getYear() < 1 || to.getYear() > 9999 || !to.isAfter(from)
                || Duration.between(from, to).compareTo(Duration.ofDays(366)) > 0) {
            throw new IllegalArgumentException("Invalid statistics range");
        }
    }
}
