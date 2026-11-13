package com.sharkat.aiagent.focusbuddy.dto;

/** Saving a CREATED session does not start a timer. */
public record CreateSessionCommand(long taskId, Long stepId, int durationSeconds) {
    public CreateSessionCommand {
        if (taskId <= 0 || (stepId != null && stepId <= 0) || durationSeconds < 60 || durationSeconds > 7200) {
            throw new IllegalArgumentException("Invalid session reference or duration");
        }
    }
}
