package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException.Reason.*;

class TaskSuggestionServiceTest {
    static final String VALID = """
            {"title":" Prepare meeting ","steps":[" Open notes ","Write one point"],
             "suggestedFirstStep":"Open notes","suggestedTimeboxSeconds":120,
             "reason":"Start with a small action","evidenceRecordIds":[]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final CurrentUserProvider active = () -> new AppUser(42, "A", UserStatus.ACTIVE);
    private final ExecutorService workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon(true).factory(), new ThreadPoolExecutor.AbortPolicy());

    @AfterEach
    void stopOwnedWorkers() { workers.shutdownNow(); }

    private TaskSuggestionService service(CurrentUserProvider identity, TaskSuggestionModel model, Duration timeout) {
        return new TaskSuggestionService(identity, model, json, workers, timeout);
    }

    @Test
    void returnsNormalizedCandidateFromOneCurrentDescriptionWithoutCreatingAnId() {
        var calls = new AtomicInteger();
        var suggestion = service(active, description -> {
            assertThat(description).isEqualTo("Prepare tomorrow's meeting");
            calls.incrementAndGet();
            return VALID;
        }, Duration.ofSeconds(1)).suggest("  Prepare tomorrow's meeting  ");
        assertThat(suggestion.title()).isEqualTo("Prepare meeting");
        assertThat(suggestion.steps()).containsExactly("Open notes", "Write one point");
        assertThat(suggestion.suggestedFirstStep()).isEqualTo("Open notes");
        assertThat(suggestion.suggestedTimeboxSeconds()).isEqualTo(120);
        assertThat(suggestion.evidenceRecordIds()).isEmpty();
        assertThat(calls).hasValue(1);
    }

    @Test
    void validatesRequestTextAndStrictJsonBeforeAnyModelCall() throws Exception {
        assertThat(new TaskSuggestionRequest("  task  ").description()).isEqualTo("task");
        assertThat(new TaskSuggestionRequest("😀".repeat(2000)).description()).hasSize(4000);
        for (String bad : new String[]{null, "", "\u2003", "a\0b", "a".repeat(2001)}) {
            assertThatThrownBy(() -> new TaskSuggestionRequest(bad)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String bad : List.of("null", "[]", "{}", "{\"description\":1}",
                "{\"description\":\"task\",\"userId\":1}")) {
            assertThatThrownBy(() -> TaskSuggestionRequest.from(json.readTree(bad))).isInstanceOf(IllegalArgumentException.class);
        }
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> service(active, input -> { calls.incrementAndGet(); return VALID; }, Duration.ofSeconds(1))
                .suggest(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).hasValue(0);
    }

    @Test
    void acceptsTwoAndFiveStepsAndTimeboxBoundaries() {
        assertThat(TaskSuggestion.parse(VALID.replace("120", "60"), json).suggestedTimeboxSeconds()).isEqualTo(60);
        var five = VALID.replace("\" Open notes \",\"Write one point\"", "\"Open notes\",\"b\",\"c\",\"d\",\"e\"")
                .replace("120", "7200");
        assertThat(TaskSuggestion.parse(five, json).steps()).hasSize(5);
        assertThat(TaskSuggestion.parse(five, json).suggestedTimeboxSeconds()).isEqualTo(7200);
    }

    @Test
    void rejectsOneAndSixStepsAndInvalidTimeboxes() {
        for (String bad : List.of(VALID.replace("\" Open notes \",\"Write one point\"", "\"Open notes\""),
                VALID.replace("\" Open notes \",\"Write one point\"", "\"Open notes\",\"b\",\"c\",\"d\",\"e\",\"f\""),
                VALID.replace("120", "59"), VALID.replace("120", "7201"), VALID.replace("120", "120.0"),
                VALID.replace("120", "\"120\""), VALID.replace("120", "2147483648"))) {
            assertThatThrownBy(() -> TaskSuggestion.parse(bad, json)).isInstanceOf(TaskSuggestionException.class)
                    .extracting("reason").isEqualTo(INVALID_MODEL_OUTPUT);
        }
    }

    @Test
    void rejectsMalformedCoercedDuplicateUnknownTruncatedAndOversizedModelOutput() {
        for (String bad : List.of("", "null", "[]", "{", "```json\n" + VALID + "```", VALID + "{}",
                VALID.replace("\"title\":", "\"title\":\"other\",\"title\":"),
                VALID.replace("\"title\":\" Prepare meeting \"", "\"title\":123"),
                VALID.replace("\"evidenceRecordIds\":[]", "\"evidenceRecordIds\":[],\"saved\":true"),
                VALID.replace("\"evidenceRecordIds\":[]", "\"evidenceRecordIds\":null"), " ".repeat(16385))) {
            assertThatThrownBy(() -> TaskSuggestion.parse(bad, json)).isInstanceOf(TaskSuggestionException.class);
        }
        assertThatThrownBy(() -> TaskSuggestion.parse(null, json)).isInstanceOf(TaskSuggestionException.class);
    }

    @Test
    void rejectsBlankOversizedOrNullTextAndFirstStepMismatchAndFabricatedEvidence() {
        for (String bad : List.of(VALID.replace(" Prepare meeting ", " "),
                VALID.replace(" Prepare meeting ", "a".repeat(201)), VALID.replace(" Open notes ", "a".repeat(501)),
                VALID.replace("Start with a small action", "a".repeat(501)), VALID.replace("Write one point", ""),
                VALID.replace("\"Write one point\"", "null"), VALID.replace("\"suggestedFirstStep\":\"Open notes\"", "\"suggestedFirstStep\":\"Write one point\""),
                VALID.replace("\"evidenceRecordIds\":[]", "\"evidenceRecordIds\":[42]"),
                VALID.replace("Prepare meeting", "a\\u0000b"))) {
            assertThatThrownBy(() -> TaskSuggestion.parse(bad, json)).isInstanceOf(TaskSuggestionException.class);
        }
    }

    @Test
    void refusesMissingDisabledAndRejectedIdentityBeforeSpendingModelQuota() {
        var calls = new AtomicInteger();
        TaskSuggestionModel model = input -> { calls.incrementAndGet(); return VALID; };
        for (CurrentUserProvider identity : List.<CurrentUserProvider>of(() -> null,
                () -> new AppUser(42, "A", UserStatus.DISABLED),
                () -> { throw new ResponseStatusException(HttpStatus.FORBIDDEN); })) {
            assertThatThrownBy(() -> service(identity, model, Duration.ofSeconds(1)).suggest("task"))
                    .isInstanceOf(ResponseStatusException.class);
        }
        assertThat(calls).hasValue(0);
    }

    @Test
    void modelFailureIsSanitizedAndNotRetried() {
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> service(active, input -> {
            calls.incrementAndGet(); throw new IllegalStateException("secret-key raw provider error");
        }, Duration.ofSeconds(1)).suggest("task")).isInstanceOfSatisfying(TaskSuggestionException.class,
                error -> { assertThat(error.reason()).isEqualTo(MODEL_UNAVAILABLE); assertThat(error.getMessage()).doesNotContain("secret-key"); });
        assertThat(calls).hasValue(1);
    }

    @Test
    void timeoutCancelsWorkerAndNeverFabricatesSuccess() throws Exception {
        var interrupted = new CountDownLatch(1);
        assertThatThrownBy(() -> service(active, input -> {
            try { new CountDownLatch(1).await(); } catch (InterruptedException expected) { interrupted.countDown(); Thread.currentThread().interrupt(); }
            return VALID;
        }, Duration.ofMillis(50)).suggest("task")).isInstanceOfSatisfying(TaskSuggestionException.class,
                error -> assertThat(error.reason()).isEqualTo(MODEL_TIMEOUT));
        assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void workersIgnoringCancellationStillCannotAccumulateMoreThanTwoCalls() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(2);
        var calls = new AtomicInteger();
        var service = service(active, input -> {
            calls.incrementAndGet(); entered.countDown();
            boolean waiting = true;
            while (waiting) {
                try { release.await(); waiting = false; } catch (InterruptedException ignored) { /* Simulate an uncooperative transport. */ }
            }
            finished.countDown();
            return VALID;
        }, Duration.ofMillis(250));
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(() -> assertThatThrownBy(() -> service.suggest("one"))
                    .isInstanceOfSatisfying(TaskSuggestionException.class, error -> assertThat(error.reason()).isEqualTo(MODEL_TIMEOUT)));
            var second = callers.submit(() -> assertThatThrownBy(() -> service.suggest("two"))
                    .isInstanceOfSatisfying(TaskSuggestionException.class, error -> assertThat(error.reason()).isEqualTo(MODEL_TIMEOUT)));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                first.get(2, TimeUnit.SECONDS);
                second.get(2, TimeUnit.SECONDS);
                assertThatThrownBy(() -> service.suggest("three")).isInstanceOfSatisfying(TaskSuggestionException.class,
                        error -> assertThat(error.reason()).isEqualTo(MODEL_BUSY));
                assertThat(calls).hasValue(2);
            } finally { release.countDown(); }
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void saturatedWorkersRejectFurtherCallsWithoutQueueingThem() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var service = service(active, input -> {
            calls.incrementAndGet(); entered.countDown();
            try { release.await(); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            return VALID;
        }, Duration.ofSeconds(3));
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(() -> service.suggest("one"));
            var second = callers.submit(() -> service.suggest("two"));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> service.suggest("three")).isInstanceOfSatisfying(TaskSuggestionException.class,
                        error -> assertThat(error.reason()).isEqualTo(MODEL_BUSY));
                assertThat(calls).hasValue(2);
            } finally { release.countDown(); }
            assertThat(first.get(2, TimeUnit.SECONDS).title()).isEqualTo("Prepare meeting");
            assertThat(second.get(2, TimeUnit.SECONDS).title()).isEqualTo("Prepare meeting");
        }
    }
}
