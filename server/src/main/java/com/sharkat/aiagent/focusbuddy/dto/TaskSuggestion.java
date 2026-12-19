package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Validated, unsaved candidate; first action, estimates, and evidence must agree with its actual content. */
public record TaskSuggestion(String title, List<String> steps, String suggestedFirstStep,
                             int suggestedTimeboxSeconds, String reason, List<Long> evidenceRecordIds,
                             @JsonInclude(JsonInclude.Include.NON_NULL) List<Integer> stepEstimatedMinutes) {
    private static final Set<String> FIELDS = Set.of("title", "steps", "suggestedFirstStep",
            "suggestedTimeboxSeconds", "reason", "evidenceRecordIds", "stepEstimatedMinutes");

    public TaskSuggestion(String title, List<String> steps, String suggestedFirstStep,
                          int suggestedTimeboxSeconds, String reason, List<Long> evidenceRecordIds) {
        this(title, steps, suggestedFirstStep, suggestedTimeboxSeconds, reason, evidenceRecordIds, null);
    }

    public TaskSuggestion {
        title = BusinessText.required(title, 200, "title");
        if (steps == null || steps.size() < 2 || steps.size() > 5) throw new IllegalArgumentException("Invalid steps");
        steps = steps.stream().map(step -> BusinessText.required(step, 500, "step")).toList();
        suggestedFirstStep = BusinessText.required(suggestedFirstStep, 500, "first step");
        if (!steps.getFirst().equals(suggestedFirstStep) || suggestedTimeboxSeconds < 60 || suggestedTimeboxSeconds > 7200
                || evidenceRecordIds == null || !evidenceRecordIds.isEmpty()) {
            throw new IllegalArgumentException("Invalid candidate constraints");
        }
        reason = BusinessText.required(reason, 500, "reason");
        evidenceRecordIds = List.copyOf(evidenceRecordIds);
        if (stepEstimatedMinutes != null) {
            if (stepEstimatedMinutes.size() != steps.size()) {
                throw new IllegalArgumentException("Invalid step estimates");
            }
            var validated = new ArrayList<Integer>(steps.size());
            for (Integer minutes : stepEstimatedMinutes) {
                if (minutes != null && (minutes < AiCandidateRules.MIN_STEP_MINUTES
                        || minutes > AiCandidateRules.MAX_STEP_MINUTES)) {
                    throw new IllegalArgumentException("Invalid step estimate value");
                }
                validated.add(minutes);
            }
            stepEstimatedMinutes = Collections.unmodifiableList(validated);
        }
    }

    public enum ParseFailure {
        NONE(false, ""),
        INVALID_SIZE(false, ""),
        JSON_PARSE(true, "请只输出一个合法 JSON 对象，不要附加 Markdown 代码围栏或多余说明。"),
        NOT_OBJECT(true, "请只输出一个 JSON 对象，不要输出数组或纯文本。"),
        INVALID_FIELDS(true, "只允许且必须包含 title、steps、suggestedFirstStep、suggestedTimeboxSeconds、reason、evidenceRecordIds、stepEstimatedMinutes 七个字段。"),
        INVALID_TEXT_TYPE(true, "title、suggestedFirstStep 和 reason 必须是字符串。"),
        INVALID_SHAPE(true, "steps 和 stepEstimatedMinutes 必须是数组，suggestedTimeboxSeconds 必须是整数，evidenceRecordIds 必须是空数组 []。"),
        INVALID_STEP_TYPE(true, "steps 中的每一项都必须是字符串。"),
        INVALID_STEPS_COUNT(true, "steps 必须包含 2–5 个步骤，普通任务优先 3 步。"),
        FIRST_STEP_MISMATCH(true, "suggestedFirstStep 必须逐字等于 steps[0]。"),
        INVALID_TIMEBOX(true, "suggestedTimeboxSeconds 必须是 60–7200 的整数秒。"),
        INVALID_TEXT_VALUE(true, "title、steps 和 reason 不能为空且须符合字数限制。"),
        TITLE_TOO_LONG(true, AiCandidateRules.Violation.TITLE_TOO_LONG.repairInstruction()),
        STEP_TOO_LONG(true, AiCandidateRules.Violation.STEP_TOO_LONG.repairInstruction()),
        STEP_NOT_SIMPLE_SENTENCE(true, AiCandidateRules.Violation.STEP_NOT_SIMPLE_SENTENCE.repairInstruction()),
        STEP_CONTAINS_DURATION(true, AiCandidateRules.Violation.STEP_CONTAINS_DURATION.repairInstruction()),
        DUPLICATE_STEP(true, AiCandidateRules.Violation.DUPLICATE_STEP.repairInstruction()),
        INVALID_STEP_ESTIMATES(true, AiCandidateRules.Violation.INVALID_STEP_ESTIMATES.repairInstruction()),
        TIMEBOX_ESTIMATE_MISMATCH(true, "suggestedTimeboxSeconds 必须等于 Math.min(stepEstimatedMinutes[0], 120) * 60。");

        private final boolean repairable;
        private final String repairInstruction;

        ParseFailure(boolean repairable, String repairInstruction) {
            this.repairable = repairable;
            this.repairInstruction = repairInstruction;
        }

        public boolean isRepairable() {
            return repairable;
        }

        public String repairInstruction() {
            return repairInstruction;
        }
    }

    public record ParseResult(TaskSuggestion suggestion, ParseFailure failure) {
        public ParseResult {
            Objects.requireNonNull(failure);
        }
    }

    public static boolean isWithinRawSizeLimit(String raw) {
        return raw != null && raw.length() <= 16384 && raw.getBytes(StandardCharsets.UTF_8).length <= 16384;
    }

    public static TaskSuggestion parse(String raw, ObjectMapper mapper) {
        ParseResult result = parseDetailed(raw, mapper);
        if (result.suggestion() == null) {
            throw new TaskSuggestionException(TaskSuggestionException.Reason.INVALID_MODEL_OUTPUT);
        }
        return result.suggestion();
    }

    public static ParseResult parseDetailed(String raw, ObjectMapper mapper) {
        if (!isWithinRawSizeLimit(raw)) return new ParseResult(null, ParseFailure.INVALID_SIZE);
        JsonNode body;
        try {
            body = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(raw);
        } catch (IOException failure) {
            return new ParseResult(null, ParseFailure.JSON_PARSE);
        }
        if (body == null || !body.isObject()) return new ParseResult(null, ParseFailure.NOT_OBJECT);
        var fields = new HashSet<String>();
        body.fieldNames().forEachRemaining(fields::add);
        if (!FIELDS.equals(fields)) return new ParseResult(null, ParseFailure.INVALID_FIELDS);
        for (String field : List.of("title", "suggestedFirstStep", "reason")) {
            if (!body.get(field).isTextual()) return new ParseResult(null, ParseFailure.INVALID_TEXT_TYPE);
        }
        var duration = body.get("suggestedTimeboxSeconds");
        var estimatesNode = body.get("stepEstimatedMinutes");
        if (!duration.isIntegralNumber() || !duration.canConvertToInt() || !body.get("steps").isArray()
                || !estimatesNode.isArray()
                || !body.get("evidenceRecordIds").isArray() || !body.get("evidenceRecordIds").isEmpty()) {
            return new ParseResult(null, ParseFailure.INVALID_SHAPE);
        }
        var steps = new ArrayList<String>();
        for (var step : body.get("steps")) {
            if (!step.isTextual()) return new ParseResult(null, ParseFailure.INVALID_STEP_TYPE);
            steps.add(step.textValue());
        }
        if (steps.size() < 2 || steps.size() > 5) return new ParseResult(null, ParseFailure.INVALID_STEPS_COUNT);

        if (estimatesNode.size() != steps.size()) return new ParseResult(null, ParseFailure.INVALID_STEP_ESTIMATES);
        var estimates = new ArrayList<Integer>(steps.size());
        for (var item : estimatesNode) {
            if (item == null || !item.isIntegralNumber() || !item.canConvertToInt()) {
                return new ParseResult(null, ParseFailure.INVALID_STEP_ESTIMATES);
            }
            int minutes = item.intValue();
            if (minutes < AiCandidateRules.MIN_STEP_MINUTES || minutes > AiCandidateRules.MAX_STEP_MINUTES) {
                return new ParseResult(null, ParseFailure.INVALID_STEP_ESTIMATES);
            }
            estimates.add(minutes);
        }

        String normalizedTitle;
        List<String> normalizedSteps;
        String normalizedFirstStep;
        String normalizedReason;
        try {
            normalizedTitle = BusinessText.required(body.get("title").textValue(), 200, "title");
            normalizedSteps = steps.stream().map(step -> BusinessText.required(step, 500, "step")).toList();
            normalizedFirstStep = BusinessText.required(body.get("suggestedFirstStep").textValue(), 500, "first step");
            normalizedReason = BusinessText.required(body.get("reason").textValue(), 500, "reason");
        } catch (IllegalArgumentException failure) {
            return new ParseResult(null, ParseFailure.INVALID_TEXT_VALUE);
        }
        if (!normalizedSteps.getFirst().equals(normalizedFirstStep)) {
            return new ParseResult(null, ParseFailure.FIRST_STEP_MISMATCH);
        }
        var quality = AiCandidateRules.validateCandidate(normalizedTitle, normalizedSteps, estimates, true);
        if (quality != AiCandidateRules.Violation.NONE) {
            return new ParseResult(null, switch (quality) {
                case TITLE_TOO_LONG -> ParseFailure.TITLE_TOO_LONG;
                case STEP_TOO_LONG -> ParseFailure.STEP_TOO_LONG;
                case STEP_NOT_SIMPLE_SENTENCE -> ParseFailure.STEP_NOT_SIMPLE_SENTENCE;
                case STEP_CONTAINS_DURATION -> ParseFailure.STEP_CONTAINS_DURATION;
                case DUPLICATE_STEP -> ParseFailure.DUPLICATE_STEP;
                case INVALID_STEP_ESTIMATES -> ParseFailure.INVALID_STEP_ESTIMATES;
                case NONE -> ParseFailure.NONE;
            });
        }
        int timebox = duration.intValue();
        if (timebox < 60 || timebox > 7200) return new ParseResult(null, ParseFailure.INVALID_TIMEBOX);
        int expectedTimebox = Math.min(estimates.getFirst(), 120) * 60;
        if (timebox != expectedTimebox) {
            return new ParseResult(null, ParseFailure.TIMEBOX_ESTIMATE_MISMATCH);
        }
        var suggestion = new TaskSuggestion(normalizedTitle, normalizedSteps, normalizedFirstStep, timebox,
                normalizedReason, List.of(), estimates);
        return new ParseResult(suggestion, ParseFailure.NONE);
    }
}
