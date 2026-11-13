package com.sharkat.aiagent.focusbuddy.dto;

import com.sharkat.aiagent.focusbuddy.model.Task;
import com.sharkat.aiagent.focusbuddy.model.TaskStep;
import java.util.List;

public record TaskDetails(Task task, List<TaskStep> steps) {
    public TaskDetails { steps = List.copyOf(steps); }
}
