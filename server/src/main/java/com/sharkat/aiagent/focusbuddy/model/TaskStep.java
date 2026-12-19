package com.sharkat.aiagent.focusbuddy.model;

import java.time.OffsetDateTime;

public record TaskStep(long id, long taskId, long userId, int stepOrder, String description,
                       StepStatus status, OffsetDateTime completedAt,
                       OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime deadlineAt,
                       Integer estimatedMinutes) {
    public TaskStep(long id, long taskId, long userId, int stepOrder, String description, StepStatus status,
                    OffsetDateTime completedAt, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
        this(id, taskId, userId, stepOrder, description, status, completedAt, createdAt, updatedAt, null, null);
    }

    public TaskStep(long id, long taskId, long userId, int stepOrder, String description, StepStatus status,
                    OffsetDateTime completedAt, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                    OffsetDateTime deadlineAt) {
        this(id, taskId, userId, stepOrder, description, status, completedAt, createdAt, updatedAt, deadlineAt, null);
    }
}
