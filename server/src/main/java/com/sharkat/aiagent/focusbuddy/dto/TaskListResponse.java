package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import java.time.OffsetDateTime;
import java.util.List;

/** Public list fields only; ownership, request keys and fingerprints stay internal. */
public record TaskListResponse(List<TaskSummary> items, Long nextBeforeId, String nextCursor, Long orderVersion) {
    public TaskListResponse {
        items = List.copyOf(items);
    }

    public static TaskListResponse from(TaskPage page) {
        return new TaskListResponse(page.tasks().stream().map(task -> new TaskSummary(task.id(), task.title(),
                task.category(), task.status(), task.version(), task.createdAt(), task.updatedAt(),
                task.completedAt(), task.deadlineAt())).toList(), page.nextBeforeId(), page.nextCursor(), page.orderVersion());
    }

    public record TaskSummary(long id, String title, String category, TaskStatus status, long version,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime createdAt,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime updatedAt,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime completedAt,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime deadlineAt) { }
}
