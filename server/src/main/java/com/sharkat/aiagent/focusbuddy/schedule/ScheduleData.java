package com.sharkat.aiagent.focusbuddy.schedule;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.sharkat.aiagent.focusbuddy.model.NotStartedFeedbackEvidence;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public final class ScheduleData {
    private ScheduleData() { }

    public record Ref(long taskId, Long stepId) { }
    public record Slot(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant startsAt,
                       @JsonFormat(shape = JsonFormat.Shape.STRING) Instant endsAt) { }
    public record Block(Ref ref, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startsAt,
                        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant endsAt, boolean manual) {
        Slot slot() { return new Slot(startsAt, endsAt); }
    }
    public record Item(Ref ref, String label, int minutes, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant deadline, boolean eligible,
                       boolean completed, Integer estimate) {
        Item(Ref ref, String label, int minutes, Instant deadline, boolean eligible) {
            this(ref, label, minutes, deadline, eligible, false, null);
        }
    }
    public record TaskChoice(Item task, List<Item> steps) { }
    public record Unplanned(Ref ref, String reason) { }
    public enum Source { QWEN, RULES, MANUAL }
    public record Draft(String basis, Source source, List<Block> blocks,
                        @JsonInclude(JsonInclude.Include.NON_NULL) NotStartedFeedbackEvidence feedback,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Ref feedbackTarget,
                        @JsonInclude(JsonInclude.Include.NON_NULL) List<Long> selectedTaskIds) {
        public Draft(String basis, Source source, List<Block> blocks) {
            this(basis, source, blocks, null, null, null);
        }
        public Draft(String basis, Source source, List<Block> blocks,
                     NotStartedFeedbackEvidence feedback, Ref feedbackTarget) {
            this(basis, source, blocks, feedback, feedbackTarget, null);
        }
    }
    public record Day(long version, String zone, List<Slot> windows, Draft draft,
                      String confirmedBasis, String dismissedBasis) { }
    public record View(@JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate date, long version,
                       String zone, List<Slot> windows, List<TaskChoice> tasks,
                       List<Block> confirmed, List<Block> locked, List<Block> carryovers, Draft draft,
                       Draft update, List<Unplanned> unplanned, List<Unplanned> conflicts, String basis) { }
    public enum Action { WINDOWS, GENERATE, EDIT, CONFIRM, DISCARD, REJECT_UPDATE }
    public record Change(Action action, Long version, String basis, String zone, List<Slot> windows,
                         List<Block> blocks, Boolean ai, JsonNode feedbackEventId, JsonNode selectedTaskIds) {
        public Change(Action action, Long version, String basis, String zone, List<Slot> windows,
                      List<Block> blocks, Boolean ai, JsonNode feedbackEventId) {
            this(action, version, basis, zone, windows, blocks, ai, feedbackEventId, null);
        }
    }
    public record Estimate(Ref ref, Integer minutes, Integer previousMinutes) { }
}
