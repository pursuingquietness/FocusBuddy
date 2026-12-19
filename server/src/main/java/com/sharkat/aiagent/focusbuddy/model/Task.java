package com.sharkat.aiagent.focusbuddy.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Task(long id, long userId, UUID clientRequestId, String requestFingerprint,
                   String title, String category, TaskStatus status, OffsetDateTime completedAt,
                   long version, OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime deadlineAt,
                   Integer estimatedMinutes) {
    public Task(long id, long userId, UUID clientRequestId, String requestFingerprint, String title, String category,
                TaskStatus status, OffsetDateTime completedAt, long version, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
        this(id, userId, clientRequestId, requestFingerprint, title, category, status, completedAt, version,
                createdAt, updatedAt, null, null);
    }

    public Task(long id, long userId, UUID clientRequestId, String requestFingerprint, String title, String category,
                TaskStatus status, OffsetDateTime completedAt, long version, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                OffsetDateTime deadlineAt) {
        this(id, userId, clientRequestId, requestFingerprint, title, category, status, completedAt, version,
                createdAt, updatedAt, deadlineAt, null);
    }
}
