package com.sharkat.aiagent.focusbuddy.dto;

import com.sharkat.aiagent.focusbuddy.model.Task;
import java.util.List;
import java.util.Map;

/** One bounded page of tasks; {@code nextBeforeId} is the cursor for the next page, or null at the end. */
public record TaskPage(List<Task> tasks, Long nextBeforeId, String nextCursor, Long orderVersion,
                       Map<Long, StepProgress> stepProgress) {
    public TaskPage(List<Task> tasks, Long nextBeforeId) {
        this(tasks, nextBeforeId, null, null, Map.of());
    }

    public TaskPage(List<Task> tasks, Long nextBeforeId, String nextCursor, Long orderVersion) {
        this(tasks, nextBeforeId, nextCursor, orderVersion, Map.of());
    }

    public TaskPage {
        tasks = List.copyOf(tasks);
        stepProgress = stepProgress == null ? Map.of() : Map.copyOf(stepProgress);
    }
}
