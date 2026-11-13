package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Input for an explicit task confirmation; identity and audit fields are server-owned. */
public record CreateTaskCommand(UUID requestId, String title, String category, List<String> steps,
                                OffsetDateTime deadlineAt, List<OffsetDateTime> stepDeadlines) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public CreateTaskCommand(UUID requestId, String title, String category, List<String> steps) {
        this(requestId, title, category, steps, null, null);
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
    }

    public String fingerprint() {
        try {
            // Fixed fields and normalized text; never include the key, generated IDs or time.
            // Preserve old fingerprints so previously stored requests can still be replayed.
            Object input = deadlineAt == null && stepDeadlines.stream().allMatch(Objects::isNull)
                    ? new FingerprintInput(title, category, steps)
                    : new DeadlineFingerprintInput(title, category, steps, Objects.toString(deadlineAt, null),
                            stepDeadlines.stream().map(value -> Objects.toString(value, null)).toList());
            byte[] canonical = JSON.writeValueAsBytes(input);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Cannot fingerprint task input", failure);
        }
    }

    private record FingerprintInput(String title, String category, List<String> steps) { }
    private record DeadlineFingerprintInput(String title, String category, List<String> steps,
                                            String deadlineAt, List<String> stepDeadlines) { }
}
