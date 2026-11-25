package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.Reply;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;

import java.util.UUID;

public record FocusBuddyChatJobResponse(UUID requestId, UUID jobId, UUID conversationId, Status status,
                                        Availability resultAvailability, Delivery result,
                                        ErrorCode errorCode, SummaryFailure summaryFailure) {
    public boolean pending() { return status == Status.PENDING || status == Status.RUNNING; }

    public enum Availability { AVAILABLE, NONE, EXPIRED, INVALIDATED }

    public record SummaryFailure(String stage, ErrorCode code) {
        public SummaryFailure(ErrorCode code) { this("AGENT_SUMMARY", code); }
    }

    public record Delivery(UUID requestId, UUID jobId, Status status, SummaryFailure summaryFailure,
                           @JsonUnwrapped Reply reply) {}
}
