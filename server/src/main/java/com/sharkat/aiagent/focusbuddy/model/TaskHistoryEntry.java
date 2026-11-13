package com.sharkat.aiagent.focusbuddy.model;

import java.time.OffsetDateTime;

/** A real self-report with current task context; planned timebox duration is not time spent. */
public record TaskHistoryEntry(long eventId, OffsetDateTime eventTime, String eventType,
                               long taskId, String category, String taskTitle, TaskStatus currentTaskStatus,
                               boolean reportedStarted, Long sessionId, Integer plannedDurationSeconds) { }
