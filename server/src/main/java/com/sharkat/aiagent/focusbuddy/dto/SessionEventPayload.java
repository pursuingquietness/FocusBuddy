package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * Typed audit payloads for session state changes. Fields are validated here so a JSONB object
 * that only satisfies the column shape cannot pass as complete evidence.
 */
public final class SessionEventPayload {
    private static final Set<String> END_REASONS = Set.of("EXPIRED", "USER_ENDED");
    private static final Set<String> CANCELLED_FROM = Set.of("CREATED", "RUNNING", "PAUSED");

    private SessionEventPayload() { }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Started(int schemaVersion, OffsetDateTime startAt, OffsetDateTime dueAt) {
        public Started(OffsetDateTime startAt, OffsetDateTime dueAt) {
            this(1, startAt, dueAt);
        }

        public Started {
            if (schemaVersion != 1 || startAt == null || dueAt == null || !dueAt.isAfter(startAt)) {
                throw new IllegalArgumentException("Invalid SESSION_STARTED payload");
            }
        }
    }

    /** The old due time is kept so an interruption does not invent the moment a timer stopped. */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Paused(int schemaVersion, int remainingSeconds, OffsetDateTime pausedAt,
                         OffsetDateTime scheduledDueAt) {
        public Paused(int remainingSeconds, OffsetDateTime pausedAt, OffsetDateTime scheduledDueAt) {
            this(1, remainingSeconds, pausedAt, scheduledDueAt);
        }

        public Paused {
            if (schemaVersion != 1 || remainingSeconds <= 0 || pausedAt == null || scheduledDueAt == null) {
                throw new IllegalArgumentException("Invalid SESSION_PAUSED payload");
            }
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Resumed(int schemaVersion, OffsetDateTime dueAt, int remainingSeconds) {
        public Resumed(OffsetDateTime dueAt, int remainingSeconds) {
            this(1, dueAt, remainingSeconds);
        }

        public Resumed {
            if (schemaVersion != 1 || dueAt == null || remainingSeconds <= 0) {
                throw new IllegalArgumentException("Invalid SESSION_RESUMED payload");
            }
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Ended(int schemaVersion, int remainingSeconds, String endReason,
                        OffsetDateTime scheduledDueAt, OffsetDateTime processedAt) {
        public Ended(int remainingSeconds, String endReason, OffsetDateTime scheduledDueAt, OffsetDateTime processedAt) {
            this(1, remainingSeconds, endReason, scheduledDueAt, processedAt);
        }

        public Ended {
            if (schemaVersion != 1 || remainingSeconds < 0 || !END_REASONS.contains(endReason) || processedAt == null
                    || ("EXPIRED".equals(endReason) && (remainingSeconds != 0 || scheduledDueAt == null))) {
                throw new IllegalArgumentException("Invalid SESSION_ENDED payload");
            }
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Cancelled(int schemaVersion, int remainingSeconds, String previousStatus,
                            OffsetDateTime scheduledDueAt, OffsetDateTime processedAt) {
        public Cancelled(int remainingSeconds, String previousStatus, OffsetDateTime scheduledDueAt,
                         OffsetDateTime processedAt) {
            this(1, remainingSeconds, previousStatus, scheduledDueAt, processedAt);
        }

        public Cancelled {
            if (schemaVersion != 1 || remainingSeconds < 0 || processedAt == null || !CANCELLED_FROM.contains(previousStatus)
                    || ("RUNNING".equals(previousStatus) && scheduledDueAt == null)
                    || (!"RUNNING".equals(previousStatus) && scheduledDueAt != null)) {
                throw new IllegalArgumentException("Invalid SESSION_CANCELLED payload");
            }
        }
    }
}
