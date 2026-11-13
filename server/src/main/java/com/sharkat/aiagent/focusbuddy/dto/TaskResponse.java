package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sharkat.aiagent.focusbuddy.model.StepStatus;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import java.time.OffsetDateTime;
import java.util.List;

/** Public HTTP fields only; ownership, request keys and fingerprints stay internal. */
public record TaskResponse(long id, String title, String category, TaskStatus status, long version,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime createdAt,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime updatedAt,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime completedAt,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime deadlineAt,
                           List<StepResponse> steps) {
    public static TaskResponse from(TaskDetails details) {
        var task = details.task();
        return new TaskResponse(task.id(), task.title(), task.category(), task.status(), task.version(),
                task.createdAt(), task.updatedAt(), task.completedAt(), task.deadlineAt(), details.steps().stream()
                .map(step -> new StepResponse(step.id(), step.stepOrder(), step.description(), step.status(),
                        step.completedAt(), step.deadlineAt())).toList());
    }

    public record StepResponse(long id, int stepOrder, String description, StepStatus status,
                               @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime completedAt,
                               @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime deadlineAt) { }
}
