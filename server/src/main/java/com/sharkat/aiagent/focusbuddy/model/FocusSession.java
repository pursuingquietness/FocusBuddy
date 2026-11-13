package com.sharkat.aiagent.focusbuddy.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public record FocusSession(long id, long taskId, long userId, Long stepId, SessionStatus status,
                           int durationSeconds, OffsetDateTime startAt, OffsetDateTime dueAt,
                           Integer remainingSeconds, OffsetDateTime endedAt, String endReason,
                           UUID startRequestId, String startRequestFingerprint, long version,
                           OffsetDateTime createdAt, OffsetDateTime updatedAt) { }
