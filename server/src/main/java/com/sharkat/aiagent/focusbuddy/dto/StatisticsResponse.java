package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

/** Three independent units: completed tasks, ended sessions, and explicit self-report events. */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record StatisticsResponse(String from, String to, Tasks tasks, Sessions sessions, SelfReports selfReports) {
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Tasks(long completedCount) { }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Sessions(long expiredCount, long userEndedCount) { }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record SelfReports(long startedCount, long notStartedCount) { }
}
