package com.sharkat.aiagent.focusbuddy.model;

/** Original event plus explicitly current task context, never a historical title snapshot. */
public record TaskEventDetails(TaskEvent event, String taskTitle, String category, TaskStatus currentTaskStatus) { }
