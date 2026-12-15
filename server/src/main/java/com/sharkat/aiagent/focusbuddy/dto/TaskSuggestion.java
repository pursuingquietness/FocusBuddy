package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Validated, unsaved candidate; first action and evidence must agree with its actual content. */
public record TaskSuggestion(String title, List<String> steps, String suggestedFirstStep,
                             int suggestedTimeboxSeconds, String reason, List<Long> evidenceRecordIds) {
    private static final Set<String> FIELDS = Set.of("title", "steps", "suggestedFirstStep",
            "suggestedTimeboxSeconds", "reason", "evidenceRecordIds");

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
    }

    public enum ParseFailure {
        NONE, INVALID_SIZE, JSON_PARSE, NOT_OBJECT, INVALID_FIELDS, INVALID_TEXT_TYPE,
        INVALID_SHAPE, INVALID_STEP_TYPE, INVALID_STEPS_COUNT, FIRST_STEP_MISMATCH,
        INVALID_TIMEBOX, INVALID_TEXT_VALUE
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
        if (!duration.isIntegralNumber() || !duration.canConvertToInt() || !body.get("steps").isArray()
                || !body.get("evidenceRecordIds").isArray() || !body.get("evidenceRecordIds").isEmpty()) {
            return new ParseResult(null, ParseFailure.INVALID_SHAPE);
        }
        var steps = new ArrayList<String>();
        for (var step : body.get("steps")) {
            if (!step.isTextual()) return new ParseResult(null, ParseFailure.INVALID_STEP_TYPE);
            steps.add(step.textValue());
        }
        if (steps.size() < 2 || steps.size() > 5) return new ParseResult(null, ParseFailure.INVALID_STEPS_COUNT);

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
        int timebox = duration.intValue();
        if (timebox < 60 || timebox > 7200) return new ParseResult(null, ParseFailure.INVALID_TIMEBOX);
        var suggestion = new TaskSuggestion(normalizedTitle, normalizedSteps, normalizedFirstStep, timebox,
                normalizedReason, List.of());
        return new ParseResult(suggestion, ParseFailure.NONE);
    }
}
