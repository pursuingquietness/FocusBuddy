package com.sharkat.aiagent.focusbuddy.dto;

import com.sharkat.aiagent.focusbuddy.model.Task;
import java.util.List;

/** One bounded page of tasks; {@code nextBeforeId} is the cursor for the next page, or null at the end. */
public record TaskPage(List<Task> tasks, Long nextBeforeId, String nextCursor, Long orderVersion) {
    public TaskPage(List<Task> tasks, Long nextBeforeId) {
        this(tasks, nextBeforeId, null, null);
    }
    public TaskPage {
        tasks = List.copyOf(tasks);
    }
}
