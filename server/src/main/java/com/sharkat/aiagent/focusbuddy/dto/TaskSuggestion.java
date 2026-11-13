package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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

    public static TaskSuggestion parse(String raw, ObjectMapper mapper) {
        try {
            if (raw == null || raw.length() > 16384 || raw.getBytes(StandardCharsets.UTF_8).length > 16384) {
                throw new IllegalArgumentException("Invalid model response size");
            }
            var body = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(raw);
            if (body == null || !body.isObject()) throw new IllegalArgumentException("Expected candidate object");
            var fields = new HashSet<String>();
            body.fieldNames().forEachRemaining(fields::add);
            if (!FIELDS.equals(fields)) throw new IllegalArgumentException("Invalid candidate fields");
            for (String field : List.of("title", "suggestedFirstStep", "reason")) {
                if (!body.get(field).isTextual()) throw new IllegalArgumentException("Invalid text type");
            }
            var duration = body.get("suggestedTimeboxSeconds");
            if (!duration.isIntegralNumber() || !duration.canConvertToInt() || !body.get("steps").isArray()
                    || !body.get("evidenceRecordIds").isArray() || !body.get("evidenceRecordIds").isEmpty()) {
                throw new IllegalArgumentException("Invalid candidate shape");
            }
            var steps = new ArrayList<String>();
            for (var step : body.get("steps")) {
                if (!step.isTextual()) throw new IllegalArgumentException("Invalid step type");
                steps.add(step.textValue());
            }
            return new TaskSuggestion(body.get("title").textValue(), steps, body.get("suggestedFirstStep").textValue(),
                    duration.intValue(), body.get("reason").textValue(), List.of());
        } catch (IOException | IllegalArgumentException failure) {
            // Do not propagate parser messages: they can contain raw model text or caller content.
            throw new TaskSuggestionException(TaskSuggestionException.Reason.INVALID_MODEL_OUTPUT);
        }
    }
}
