package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.CreateSessionCommand;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.dto.SessionEventPayload;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

class BusinessInputTest {
    private final UUID key = UUID.randomUUID();

    @Test
    void expiredEventsRequireTheOriginalDeadlineButManualEndMayOmitIt() {
        var processedAt = OffsetDateTime.parse("2026-11-01T00:00:00Z");
        assertThatIllegalArgumentException().isThrownBy(() ->
                new SessionEventPayload.Ended(0, "EXPIRED", null, processedAt));
        assertThat(new SessionEventPayload.Ended(0, "EXPIRED", processedAt.minusSeconds(1), processedAt)
                .scheduledDueAt()).isNotNull();
        assertThat(new SessionEventPayload.Ended(120, "USER_ENDED", null, processedAt).scheduledDueAt()).isNull();
    }

    @Test
    void cancellationEventsRequireProcessingTimeAndKeepTheDeadlineRules() {
        var now = OffsetDateTime.parse("2026-11-01T00:00:00Z");
        assertThatIllegalArgumentException().isThrownBy(() ->
                new SessionEventPayload.Cancelled(120, "PAUSED", null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new SessionEventPayload.Cancelled(120, "RUNNING", null, now));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new SessionEventPayload.Cancelled(120, "PAUSED", now.plusSeconds(120), now));
        assertThat(new SessionEventPayload.Cancelled(120, "PAUSED", null, now).processedAt()).isEqualTo(now);
        assertThat(new SessionEventPayload.Cancelled(120, "RUNNING", now.plusSeconds(120), now)
                .scheduledDueAt()).isEqualTo(now.plusSeconds(120));
    }

    @Test
    void normalizedInputsAndDefaultCategoryProduceTheSameFingerprint() {
        var first = new CreateTaskCommand(key, "  Prepare meeting\n", null, List.of(" Read notes ", "Write slides"));
        var retry = new CreateTaskCommand(UUID.randomUUID(), "Prepare meeting", " general ", List.of("Read notes", "Write slides"));
        assertThat(first.title()).isEqualTo("Prepare meeting");
        assertThat(first.category()).isEqualTo("general");
        assertThat(first.steps()).containsExactly("Read notes", "Write slides");
        assertThat(first.fingerprint()).matches("[0-9a-f]{64}").isEqualTo(retry.fingerprint());
        assertThat(new CreateTaskCommand(key, "Prepare meeting", "general", List.of("Write slides", "Read notes")).fingerprint())
                .isNotEqualTo(first.fingerprint());
        assertThat(new CreateTaskCommand(key, "Other", "general", first.steps()).fingerprint()).isNotEqualTo(first.fingerprint());
        assertThat(new CreateTaskCommand(key, first.title(), "other", first.steps()).fingerprint()).isNotEqualTo(first.fingerprint());
    }

    @Test
    void editedTaskAndStepDeadlinesNormalizeToUtcMillisecondsAndKeepStepOrder() {
        var taskDeadline = OffsetDateTime.parse("2026-11-25T11:04:05.987654+08:00");
        var stepDeadline = OffsetDateTime.parse("2026-11-25T09:04:05.123456+08:00");
        var taskUtc = OffsetDateTime.parse("2026-11-25T03:04:05.987Z");
        var stepUtc = OffsetDateTime.parse("2026-11-25T01:04:05.123Z");
        var edited = new CreateTaskCommand(key, " Plan ", " study ", List.of(" Read ", "Open"), taskDeadline,
                Arrays.asList(stepDeadline, null));
        assertThat(edited.deadlineAt()).isEqualTo(taskUtc);
        assertThat(edited.steps()).containsExactly("Read", "Open");
        assertThat(edited.stepDeadlines()).containsExactly(stepUtc, null);
        var replay = new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"), taskUtc,
                Arrays.asList(stepUtc, null));
        var reordered = new CreateTaskCommand(key, replay.title(), replay.category(), List.of("Open", "Read"), taskUtc,
                Arrays.asList(null, stepUtc));
        assertThat(edited.fingerprint()).isEqualTo(replay.fingerprint()).isNotEqualTo(reordered.fingerprint());
    }

    @Test
    void exactlyTwoToFiveStepsAreAccepted() {
        for (int count : new int[]{0, 1, 6}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, "Task", null,
                    IntStream.range(0, count).mapToObj(i -> "Step " + i).toList()));
        }
        for (int count : new int[]{2, 5}) {
            assertThat(new CreateTaskCommand(key, "Task", null,
                    IntStream.range(0, count).mapToObj(i -> "Step " + i).toList()).steps()).hasSize(count);
        }
    }

    @Test
    void missingKeysNullAndWhitespaceOnlyTextAndNulAreRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(null, "Task", null, List.of("One", "Two")));
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, "Task", null, null));
        for (String invalid : Arrays.asList(null, "", " \t\n", "\u00a0\u3000", "bad\u0000text")) {
            assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, invalid, null, List.of("One", "Two")));
            assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, "Task", null, Arrays.asList("One", invalid)));
        }
    }

    @Test
    void databaseCharacterLimitsIncludeSupplementaryUnicode() {
        assertThat(new CreateTaskCommand(key, "😀".repeat(200), "x".repeat(64), List.of("x".repeat(500), "Two")).title())
                .hasSize(400);
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, "😀".repeat(201), null, List.of("One", "Two")));
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, "Task", "x".repeat(65), List.of("One", "Two")));
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateTaskCommand(key, "Task", null, List.of("x".repeat(501), "Two")));
    }

    @Test
    void stepInputsAreDefensivelyCopied() {
        var steps = new java.util.ArrayList<>(List.of("One", "Two"));
        var command = new CreateTaskCommand(key, "Task", null, steps);
        steps.set(0, "Changed");
        assertThat(command.steps()).containsExactly("One", "Two");
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(() -> command.steps().add("Three"));
    }

    @Test
    void createdSessionAcceptsOnlyExistingDurationBoundsAndPositiveReferences() {
        assertThat(new CreateSessionCommand(1, null, 60).durationSeconds()).isEqualTo(60);
        assertThat(new CreateSessionCommand(1, 2L, 7200).stepId()).isEqualTo(2);
        for (int duration : new int[]{-1, 0, 59, 7201}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new CreateSessionCommand(1, null, duration));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateSessionCommand(0, null, 60));
        assertThatIllegalArgumentException().isThrownBy(() -> new CreateSessionCommand(1, 0L, 60));
    }

    @Test
    void incompleteCreationAuditPayloadsAreRejected() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload.TaskCreated(1, "TODO", "USER_CONFIRMATION", 1, List.of(2L)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload.TaskCreated(1, "TODO", "USER_CONFIRMATION", 1, List.of(2L, 2L)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload.TaskCreated(1, "TODO", "MODEL_GUESS", 1, List.of(2L, 3L)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload.SessionCreated(1, "RUNNING", 1, 2, null, 60));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload.SessionCreated(1, "CREATED", 1, 2, null, 59));
    }

    @Test
    void stepEstimatedMinutesComputeBoundedTotalAndPreserveLegacyFingerprints() {
        var legacy = new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"));
        var explicitNulls = new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"),
                null, null, Arrays.asList(null, null));
        assertThat(explicitNulls.fingerprint()).isEqualTo(legacy.fingerprint());
        assertThat(explicitNulls.estimatedMinutes()).isNull();

        var withEstimates = new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"),
                null, null, List.of(2, 5));
        assertThat(withEstimates.estimatedMinutes()).isEqualTo(7);
        assertThat(withEstimates.fingerprint()).isNotEqualTo(legacy.fingerprint());

        var partial = new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"),
                null, null, Arrays.asList(2, null));
        assertThat(partial.estimatedMinutes()).isNull();

        var over720Sum = new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"),
                null, null, List.of(400, 400));
        assertThat(over720Sum.estimatedMinutes()).isNull();

        assertThatIllegalArgumentException().isThrownBy(() ->
                new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"), null, null, List.of(0, 5)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"), null, null, List.of(2, 721)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new CreateTaskCommand(key, "Plan", "study", List.of("Read", "Open"), null, null, List.of(2)));
    }
}
