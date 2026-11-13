package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.List;

/** Creation facts are constructed by the service, never accepted as client audit data. */
public final class CreationEventPayload {
    private CreationEventPayload() { }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record TaskCreated(int schemaVersion, String initialStatus, String confirmationSource,
                              long taskId, List<Long> stepIds) {
        public TaskCreated {
            if (schemaVersion != 1 || !"TODO".equals(initialStatus) || !"USER_CONFIRMATION".equals(confirmationSource)
                    || taskId <= 0 || stepIds == null || stepIds.size() < 2 || stepIds.size() > 5
                    || stepIds.stream().anyMatch(id -> id == null || id <= 0)
                    || stepIds.stream().distinct().count() != stepIds.size()) {
                throw new IllegalArgumentException("Invalid task creation event");
            }
            stepIds = List.copyOf(stepIds);
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record SessionCreated(int schemaVersion, String initialStatus, long taskId,
                                 long sessionId, Long stepId, int durationSeconds) {
        public SessionCreated {
            if (schemaVersion != 1 || !"CREATED".equals(initialStatus) || taskId <= 0 || sessionId <= 0
                    || (stepId != null && stepId <= 0) || durationSeconds < 60 || durationSeconds > 7200) {
                throw new IllegalArgumentException("Invalid session creation event");
            }
        }
    }
}
