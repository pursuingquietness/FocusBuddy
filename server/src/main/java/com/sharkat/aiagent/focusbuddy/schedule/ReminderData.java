package com.sharkat.aiagent.focusbuddy.schedule;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Instant;
import java.util.List;

public final class ReminderData {
    private ReminderData() { }

    public record Notice(long id, long version, long taskId, Long stepId, String taskTitle, String stepTitle, String zone,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startsAt,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) Instant dueAt) { }

    public record State(int leadMinutes, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant serverNow,
                        Notice due, List<Integer> snoozeOptions) { }

    public enum Action { OPEN, SNOOZE, SKIP, DISMISS }
    public record Change(Action action, Long version, Integer minutes) { }
    public record Lead(Integer minutes) { }
}
