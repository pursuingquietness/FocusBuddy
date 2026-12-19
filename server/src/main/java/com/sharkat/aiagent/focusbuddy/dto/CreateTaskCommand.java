package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Input for an explicit task confirmation; identity and audit fields are server-owned. */
public record CreateTaskCommand(UUID requestId, String title, String category, List<String> steps,
                                OffsetDateTime deadlineAt, List<OffsetDateTime> stepDeadlines,
                                List<Integer> stepEstimatedMinutes) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public CreateTaskCommand(UUID requestId, String title, String category, List<String> steps) {
        this(requestId, title, category, steps, null, null, null);
    }

    public CreateTaskCommand(UUID requestId, String title, String category, List<String> steps,
                             OffsetDateTime deadlineAt, List<OffsetDateTime> stepDeadlines) {
        this(requestId, title, category, steps, deadlineAt, stepDeadlines, null);
    }

    public CreateTaskCommand {
        if (requestId == null || steps == null || steps.size() < 2 || steps.size() > 5) {
            throw new IllegalArgumentException("A request key and two to five steps are required");
        }
        title = BusinessText.required(title, 200, "title");
        category = BusinessText.normalize(category).isEmpty() ? "general" : BusinessText.required(category, 64, "category");
        steps = steps.stream().map(step -> BusinessText.required(step, 500, "step")).toList();
        deadlineAt = TaskDeadline.normalize(deadlineAt);
        if (stepDeadlines != null && stepDeadlines.size() != steps.size()) {
            throw new IllegalArgumentException("Expected one deadline value per step");
        }
        stepDeadlines = stepDeadlines == null ? Collections.nCopies(steps.size(), null)
                : stepDeadlines.stream().map(TaskDeadline::normalize).toList();
        if (stepEstimatedMinutes != null) {
            if (stepEstimatedMinutes.size() != steps.size()) {
                throw new IllegalArgumentException("Expected one estimate value per step");
            }
            var validated = new ArrayList<Integer>(steps.size());
            for (Integer minutes : stepEstimatedMinutes) {
                if (minutes != null && (minutes < 1 || minutes > 720)) {
                    throw new IllegalArgumentException("Step estimated minutes must be between 1 and 720");
                }
                validated.add(minutes);
            }
            stepEstimatedMinutes = Collections.unmodifiableList(validated);
        } else {
            stepEstimatedMinutes = Collections.nCopies(steps.size(), null);
        }
    }

    /** Total task estimate when every step has an estimate and the sum fits the DB 1..720 constraint. */
    public Integer estimatedMinutes() {
        if (stepEstimatedMinutes.stream().anyMatch(Objects::isNull)) return null;
        int sum = 0;
        for (Integer minutes : stepEstimatedMinutes) sum += minutes;
        return sum >= 1 && sum <= 720 ? sum : null;
    }

    public String fingerprint() {
        try {
            // Fixed fields and normalized text; never include the key, generated IDs or time.
            // Preserve old fingerprints so previously stored requests can still be replayed.
            boolean noDeadlines = deadlineAt == null && stepDeadlines.stream().allMatch(Objects::isNull);
            boolean noEstimates = stepEstimatedMinutes.stream().allMatch(Objects::isNull);
            Object input;
            if (noEstimates) {
                input = noDeadlines
                        ? new FingerprintInput(title, category, steps)
                        : new DeadlineFingerprintInput(title, category, steps, Objects.toString(deadlineAt, null),
                                stepDeadlines.stream().map(value -> Objects.toString(value, null)).toList());
            } else {
                input = new EstimateFingerprintInput(title, category, steps, Objects.toString(deadlineAt, null),
                        stepDeadlines.stream().map(value -> Objects.toString(value, null)).toList(),
                        stepEstimatedMinutes);
            }
            byte[] canonical = JSON.writeValueAsBytes(input);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Cannot fingerprint task input", failure);
        }
    }

    private record FingerprintInput(String title, String category, List<String> steps) { }
    private record DeadlineFingerprintInput(String title, String category, List<String> steps,
                                            String deadlineAt, List<String> stepDeadlines) { }
    private record EstimateFingerprintInput(String title, String category, List<String> steps,
                                            String deadlineAt, List<String> stepDeadlines,
                                            List<Integer> stepEstimatedMinutes) { }
}
