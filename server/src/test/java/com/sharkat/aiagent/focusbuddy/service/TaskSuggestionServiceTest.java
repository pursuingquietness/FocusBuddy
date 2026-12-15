package com.sharkat.aiagent.focusbuddy.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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

    private TaskSuggestionService service(TaskSuggestionModel model, AgentOutputGuard.OutputGuardPolicy policy) {
        return new TaskSuggestionService(active, model, json, workers, Duration.ofSeconds(1), policy);
    }

    private List<String> captureServiceLogs(Runnable action) {
        var logger = (Logger) LoggerFactory.getLogger(TaskSuggestionService.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static String suggestionLogLine(List<String> logs) {
        return logs.stream()
                .filter(line -> line.contains("event=focusbuddy_task_suggestion"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing focusbuddy_task_suggestion log line in " + logs));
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

    @Test
    void cleansSingleOuterMarkdownFenceWhenPolicyEnabled() {
        var cleanEnabled = new AgentOutputGuard.OutputGuardPolicy(true, 0);
        for (String fenced : List.of("```json\n" + VALID + "```", "  ```\n" + VALID + "```\n ")) {
            var logs = captureServiceLogs(() -> {
                var suggestion = service(ignored -> fenced, cleanEnabled).suggest("Prepare meeting");
                assertThat(suggestion.title()).isEqualTo("Prepare meeting");
                assertThat(suggestion.steps()).containsExactly("Open notes", "Write one point");
            });
            assertThat(suggestionLogLine(logs))
                    .contains("status=SUCCESS formatCleaned=true parseFailure=NONE");
        }
    }

    @Test
    void rejectsMarkdownFenceWhenPolicyDisabledOrUsingFiveArgConstructor() {
        String fenced = "```json\n" + VALID + "```";
        for (TaskSuggestionService svc : List.of(
                service(active, ignored -> fenced, Duration.ofSeconds(1)),
                service(ignored -> fenced, AgentOutputGuard.OutputGuardPolicy.disabled()))) {
            var logs = captureServiceLogs(() -> assertThatThrownBy(() -> svc.suggest("Prepare meeting"))
                    .isInstanceOfSatisfying(TaskSuggestionException.class,
                            error -> assertThat(error.reason()).isEqualTo(INVALID_MODEL_OUTPUT)));
            assertThat(suggestionLogLine(logs))
                    .contains("status=INVALID_MODEL_OUTPUT formatCleaned=false parseFailure=JSON_PARSE");
        }
    }

    @Test
    void fenceCleaningStillEnforcesStrictBoundariesSizeLimitAndSanitizedLogs() {
        var cleanEnabled = new AgentOutputGuard.OutputGuardPolicy(true, 0);
        String canary = "SECRET_RAW_MODEL_OUTPUT";
        String validWithCanary = VALID.replace("Prepare meeting", canary);

        for (String badFenced : List.of(
                "好的：\n```json\n" + validWithCanary + "```",
                "```json\n```json\n" + validWithCanary + "```\n```")) {
            var logs = captureServiceLogs(() -> assertThatThrownBy(() ->
                    service(ignored -> badFenced, cleanEnabled).suggest("task"))
                    .isInstanceOfSatisfying(TaskSuggestionException.class,
                            error -> assertThat(error.reason()).isEqualTo(INVALID_MODEL_OUTPUT)));
            assertThat(suggestionLogLine(logs))
                    .contains("status=INVALID_MODEL_OUTPUT formatCleaned=false parseFailure=JSON_PARSE");
            assertThat(logs).allSatisfy(line -> assertThat(line).doesNotContain(canary));
        }

        String oversized = "```json\n" + validWithCanary + "\n```" + " ".repeat(16385);
        var oversizedLogs = captureServiceLogs(() -> assertThatThrownBy(() ->
                service(ignored -> oversized, cleanEnabled).suggest("task"))
                .isInstanceOfSatisfying(TaskSuggestionException.class,
                        error -> assertThat(error.reason()).isEqualTo(INVALID_MODEL_OUTPUT)));
        assertThat(suggestionLogLine(oversizedLogs))
                .contains("status=INVALID_MODEL_OUTPUT formatCleaned=false parseFailure=INVALID_SIZE");
        assertThat(oversizedLogs).allSatisfy(line -> assertThat(line).doesNotContain(canary));

        var innerViolations = List.of(
                new Object[]{"```json\n" + validWithCanary.replace(",\"evidenceRecordIds\":[]", "") + "```",
                        "INVALID_FIELDS"},
                new Object[]{"```json\n" + validWithCanary.replace("\"suggestedFirstStep\":\"Open notes\"",
                        "\"suggestedFirstStep\":\"Write one point\"") + "```", "FIRST_STEP_MISMATCH"},
                new Object[]{"```json\n" + validWithCanary.replace("120", "30") + "```", "INVALID_TIMEBOX"}
        );
        for (var entry : innerViolations) {
            String raw = (String) entry[0];
            String expectedFailure = (String) entry[1];
            var logs = captureServiceLogs(() -> assertThatThrownBy(() ->
                    service(ignored -> raw, cleanEnabled).suggest("task"))
                    .isInstanceOfSatisfying(TaskSuggestionException.class,
                            error -> assertThat(error.reason()).isEqualTo(INVALID_MODEL_OUTPUT)));
            assertThat(suggestionLogLine(logs))
                    .contains("status=INVALID_MODEL_OUTPUT formatCleaned=true parseFailure=" + expectedFailure);
            assertThat(logs).allSatisfy(line -> assertThat(line).doesNotContain(canary));
        }
    }

    @Test
    void parseDetailedClassifiesAllValidationFailureReasons() {
        assertThat(TaskSuggestion.parseDetailed("[]", json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.NOT_OBJECT);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace("\" Prepare meeting \"", "123"), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_TEXT_TYPE);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace("120", "120.0"), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_SHAPE);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace("\"evidenceRecordIds\":[]", "\"evidenceRecordIds\":[1]"), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_SHAPE);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace("\" Open notes \"", "123"), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_STEP_TYPE);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace("\" Open notes \",\"Write one point\"", "\"Open notes\""), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_STEPS_COUNT);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace(" Prepare meeting ", " "), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_TEXT_VALUE);
        assertThat(TaskSuggestion.parseDetailed(VALID.replace("Prepare meeting", "a\\u0000b"), json).failure())
                .isEqualTo(TaskSuggestion.ParseFailure.INVALID_TEXT_VALUE);
    }
}
