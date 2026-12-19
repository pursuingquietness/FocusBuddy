package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Strict HTTP shape: no Jackson string coercion or client-owned audit fields. */
public record TaskCreateRequest(String title, String category, List<String> steps,
                                OffsetDateTime deadlineAt, List<OffsetDateTime> stepDeadlines,
                                @JsonInclude(JsonInclude.Include.NON_NULL) List<Integer> stepEstimatedMinutes) {
    private static final Set<String> FIELDS = Set.of("title", "category", "steps", "deadlineAt",
            "stepDeadlines", "stepEstimatedMinutes");

    public TaskCreateRequest(String title, String category, List<String> steps) {
        this(title, category, steps, null, null, null);
    }

    public TaskCreateRequest(String title, String category, List<String> steps,
                             OffsetDateTime deadlineAt, List<OffsetDateTime> stepDeadlines) {
        this(title, category, steps, deadlineAt, stepDeadlines, null);
    }

    public static TaskCreateRequest from(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid();
        var names = body.fieldNames();
        while (names.hasNext()) if (!FIELDS.contains(names.next())) throw invalid();
        var title = body.get("title");
        var category = body.get("category");
        var steps = body.get("steps");
        if (title == null || !title.isTextual() || steps == null || !steps.isArray()
                || (category != null && !category.isNull() && !category.isTextual())) throw invalid();
        var descriptions = new ArrayList<String>();
        for (JsonNode step : steps) {
            if (!step.isTextual()) throw invalid();
            descriptions.add(step.textValue());
        }
        var values = body.get("stepDeadlines");
        List<OffsetDateTime> deadlines = null;
        if (values != null) {
            if (!values.isArray() || values.size() != descriptions.size()) throw invalid();
            deadlines = new ArrayList<>();
            for (JsonNode value : values) deadlines.add(TaskDeadline.parse(value));
        }
        var estimateNodes = body.get("stepEstimatedMinutes");
        List<Integer> estimates = null;
        if (estimateNodes != null && !estimateNodes.isNull()) {
            if (!estimateNodes.isArray() || estimateNodes.size() != descriptions.size()) throw invalid();
            var parsed = new ArrayList<Integer>();
            for (JsonNode value : estimateNodes) {
                if (value == null || value.isNull()) {
                    parsed.add(null);
                } else {
                    if (!value.isIntegralNumber() || !value.canConvertToInt()) throw invalid();
                    int minutes = value.intValue();
                    if (minutes < 1 || minutes > 720) throw invalid();
                    parsed.add(minutes);
                }
            }
            estimates = Collections.unmodifiableList(parsed);
        }
        return new TaskCreateRequest(title.textValue(), category == null || category.isNull() ? null : category.textValue(),
                List.copyOf(descriptions), TaskDeadline.parse(body.get("deadlineAt")), deadlines, estimates);
    }

    public CreateTaskCommand command(UUID key) {
        return new CreateTaskCommand(key, title, category, steps, deadlineAt, stepDeadlines, stepEstimatedMinutes);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid task request");
    }
}
