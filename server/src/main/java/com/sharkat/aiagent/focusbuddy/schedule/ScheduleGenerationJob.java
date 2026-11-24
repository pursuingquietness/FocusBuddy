package com.sharkat.aiagent.focusbuddy.schedule;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;

import java.time.LocalDate;
import java.util.UUID;

public record ScheduleGenerationJob(UUID requestId, UUID jobId, Status status, Result result, ErrorCode errorCode) {
    public record Result(@JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate date, String zone, long version,
                         ScheduleData.Draft draft, String fallbackReason) {}

    public record Submission(ScheduleGenerationJob job, ScheduleData.View view) {}

    public static final class Unavailable extends RuntimeException {
        public enum Reason { EXPIRED, RESULT_UNAVAILABLE }

        private final Reason reason;

        public Unavailable(Reason reason) { this.reason = reason; }

        public Reason reason() { return reason; }
    }
}
