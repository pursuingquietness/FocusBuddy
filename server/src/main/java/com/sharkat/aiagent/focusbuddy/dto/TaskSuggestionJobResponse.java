package com.sharkat.aiagent.focusbuddy.dto;

import java.util.UUID;

public record TaskSuggestionJobResponse(UUID requestId, UUID jobId, Status status, TaskSuggestion result,
                                        ErrorCode errorCode) {
    public enum Status { PENDING, RUNNING, SUCCEEDED, FAILED, REJECTED }
    public enum ErrorCode {
        USER_RATE_LIMITED, ADMISSION_DENIED, ADMISSION_UNAVAILABLE, MODEL_BUSY, ADMISSION_EXPIRED,
        PROVIDER_OUTCOME_UNKNOWN, MODEL_NOT_SENT, INVALID_MODEL_OUTPUT, MODEL_UNAVAILABLE, MODEL_TIMEOUT, SCHEDULE_CONFLICT
    }
}
