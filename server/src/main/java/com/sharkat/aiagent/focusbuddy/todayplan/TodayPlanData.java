package com.sharkat.aiagent.focusbuddy.todayplan;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public final class TodayPlanData {
    private TodayPlanData() { }

    public record Ref(long taskId, Long stepId) { }

    public enum Source { RULES, AI, MANUAL }

    public record Advice(String code, String level, String message, List<String> suggestions) {
        public Advice {
            suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
        }
    }

    public record PlanEntry(Ref ref, int minutes) { }

    public record PlanDocument(
            String basis,
            Source source,
            int budgetMinutes,
            String preferenceText,
            @JsonInclude(JsonInclude.Include.NON_NULL) String adjustmentText,
            List<Ref> preservedCompleted,
            List<PlanEntry> entries,
            List<Advice> advices,
            @JsonInclude(JsonInclude.Include.NON_NULL) String summary,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<Long> priorityTaskIds
    ) {
        public PlanDocument {
            preferenceText = preferenceText == null ? "" : preferenceText;
            preservedCompleted = preservedCompleted == null ? List.of() : List.copyOf(preservedCompleted);
            entries = entries == null ? List.of() : List.copyOf(entries);
            advices = advices == null ? List.of() : List.copyOf(advices);
            priorityTaskIds = priorityTaskIds == null ? List.of() : List.copyOf(priorityTaskIds);
        }
    }

    public record DayRecord(
            long version,
            String zone,
            int budgetMinutes,
            String preferenceText,
            PlanDocument confirmed,
            PlanDocument draft
    ) { }

    public record StepOption(
            Ref ref,
            String label,
            int stepOrder,
            int minutes,
            Integer estimate,
            boolean estimatedDefaulted,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant deadlineAt,
            boolean eligible,
            boolean completed
    ) { }

    public record TaskOption(
            long taskId,
            String title,
            int minutes,
            Integer estimate,
            boolean estimatedDefaulted,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant deadlineAt,
            boolean eligible,
            boolean completed,
            int completedStepCount,
            int totalStepCount,
            int remainingMinutes,
            List<StepOption> steps
    ) { }

    public record CompletedItemView(
            Ref ref,
            long taskId,
            String taskTitle,
            String label,
            int minutes
    ) { }

    public record PlannedStepView(
            int orderIndex,
            Ref ref,
            String label,
            int stepOrder,
            int minutes,
            Integer estimate,
            boolean estimatedDefaulted,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant deadlineAt,
            boolean inProgress
    ) { }

    public record TaskGroupView(
            long taskId,
            String title,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant deadlineAt,
            int plannedMinutes,
            int taskRemainingMinutes,
            int plannedStepCount,
            int taskRemainingStepCount,
            int taskCompletedStepCount,
            int taskTotalStepCount,
            boolean partial,
            boolean preferredMatched,
            List<PlannedStepView> steps
    ) { }

    public record UnplannedTaskView(
            long taskId,
            String title,
            @JsonFormat(shape = JsonFormat.Shape.STRING) Instant deadlineAt,
            int remainingMinutes,
            int remainingStepCount,
            String reason,
            List<StepOption> remainingSteps
    ) { }

    public record PlanSnapshot(
            String basis,
            Source source,
            int budgetMinutes,
            String preferenceText,
            String adjustmentText,
            int completedMinutes,
            int plannedRemainingMinutes,
            int totalPlannedMinutes,
            int remainingBudgetGapMinutes,
            List<CompletedItemView> completedItems,
            List<TaskGroupView> groups,
            List<PlannedStepView> flatSteps,
            List<UnplannedTaskView> unplanned,
            List<Advice> advices,
            String summary
    ) { }

    public record View(
            @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate date,
            long version,
            String zone,
            int budgetMinutes,
            String preferenceText,
            List<TaskOption> tasks,
            PlanSnapshot confirmed,
            PlanSnapshot draft,
            String basis,
            boolean aiAvailable
    ) { }

    public record GenerateCommand(
            Long version,
            String basis,
            String zone,
            Integer budgetMinutes,
            String preferenceText,
            List<Long> priorityTaskIds,
            Boolean ai
    ) { }

    public record AdjustCommand(
            Long version,
            String basis,
            String zone,
            String instruction,
            Boolean ai
    ) { }

    public record ReorderCommand(
            Long version,
            String basis,
            String zone,
            Integer budgetMinutes,
            List<Ref> items
    ) { }

    public record ActionCommand(
            Long version,
            String basis,
            String zone
    ) { }

    public record EstimateCommand(
            Ref ref,
            Integer minutes,
            Integer previousMinutes
    ) { }
}
