package com.sharkat.aiagent.focusbuddy.eval;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.AgentContextFixtures;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.OutputGuardPolicy;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.Reply;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.StageEvent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyPromptContext;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.AgentStage.OUTPUT_REPAIRING;
import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.EvidenceStatus.VERIFIED_REFERENCES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

class FocusBuddyOutputGuardEvalTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIXTURES = "/focusbuddy/eval/output-guard-compare.jsonl";
    private static final String VERIFIED_REPLY = "事件 #81（任务 #41）：用户当时自述未启动。";
    private static final AppUser USER = new AppUser(7, "offline-eval", UserStatus.ACTIVE);
    private static final Pattern REQUEST_EVENT = Pattern.compile(
            "^event=focusbuddy_agent_request .*? requestId=([a-f0-9-]{36}) .* replySource=([A-Za-z_]+)$");
    private static final Pattern GUARD_EVENT = Pattern.compile(
            "^event=focusbuddy_output_guard .*? requestId=([a-f0-9-]{36}) round=\\d+ repairAttempt=(\\d+)"
                    + " passed=(?:true|false) violation=([A-Z_]+) formatCleaned=(true|false) disposition=([A-Z_]+) .*");

    @TestFactory
    Stream<DynamicTest> outputGuardComparison() throws IOException {
        var policy = OutputGuardPolicy.fromSystemPropertiesOrDisabled();
        String mode = policy.cleanMarkdownFence()
                ? (policy.maxRepairs() > 0 ? "combined" : "fence-only")
                : (policy.maxRepairs() > 0 ? "repair-only" : "baseline");
        List<Fixture> fixtures = new ArrayList<>();
        try (var reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                getClass().getResourceAsStream(FIXTURES), "Missing output guard fixtures"), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                try {
                    fixtures.add(JSON.readValue(line, Fixture.class));
                } catch (JsonProcessingException failure) {
                    throw new AssertionError("Invalid output guard fixture at line " + (fixtures.size() + 1));
                }
            }
        }
        return fixtures.stream().map(fixture -> DynamicTest.dynamicTest(fixture.caseId(),
                () -> evaluate(fixture, mode)));
    }

    private static void evaluate(Fixture fixture, String mode) {
        var expected = fixture.expected().get(mode);
        assertNotNull(expected, "fixture must cover the selected mode");
        ChatModel model = mock(ChatModel.class);
        var cursor = new AtomicInteger();
        if (fixture.streaming()) {
            when(model.stream(any(Prompt.class))).thenAnswer(call -> scriptedStream(nextRound(fixture, cursor)));
        } else {
            when(model.call(any(Prompt.class))).thenAnswer(call -> scriptedResponse(nextRound(fixture, cursor)));
        }
        List<String> toolCalls = new ArrayList<>();
        var stream = new RecordedStream();
        var request = new FocusBuddyChatRequest(fixture.utterance(), null,
                fixture.withVerifiedEvidence() ? "study" : null);
        Logger logger = (Logger) LoggerFactory.getLogger(FocusBuddyAgent.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        Reply reply = null;
        String errorCode = "NONE";
        try (var workers = Executors.newSingleThreadExecutor()) {
            var evidence = evidenceSetup(fixture.withVerifiedEvidence());
            var agent = new FocusBuddyAgent(model, toolCallbacks(toolCalls), () -> USER, JSON, workers,
                    Duration.ofSeconds(5), 3, 4, evidence.context(), evidence.validator());
            reply = fixture.streaming() ? agent.chatStream(request, stream) : agent.chat(request);
        } catch (FocusBuddyAgentException failure) {
            errorCode = failure.reason().name();
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }

        var messages = logs.list.stream().filter(event -> event.getThreadName().equals(Thread.currentThread().getName()))
                .map(ILoggingEvent::getFormattedMessage).toList();
        var terminal = messages.stream().map(REQUEST_EVENT::matcher).filter(match -> match.matches())
                .findFirst().orElseThrow(() -> new AssertionError("Missing Agent request telemetry"));
        String requestId = terminal.group(1);
        String replySource = terminal.group(2);
        var checks = messages.stream().map(GUARD_EVENT::matcher)
                .filter(match -> match.matches() && match.group(1).equals(requestId))
                .map(match -> new GuardCheck(Integer.parseInt(match.group(2)), match.group(3),
                        Boolean.parseBoolean(match.group(4)), match.group(5)))
                .toList();
        assertTrue(!checks.isEmpty(), "missing output guard telemetry");
        var lastCheck = checks.getLast();
        boolean cleaned = checks.stream().anyMatch(GuardCheck::formatCleaned);
        boolean verifiedReply = reply != null && VERIFIED_REPLY.equals(reply.reply())
                && reply.evidenceStatus() == VERIFIED_REFERENCES;
        var trace = reply == null ? null : reply.trace();
        if (reply != null) {
            assertNotNull(trace, "successful reply must include trace");
        }
        var actual = trace == null
                ? new Outcome(lastCheck.disposition(), errorCode, cleaned, lastCheck.repairAttempt(),
                        cursor.get(), toolCalls.size())
                : new Outcome(trace.disposition(), errorCode, trace.formatCleaned(), trace.repairAttempts(),
                        trace.modelRounds(), trace.toolCalls());
        System.out.printf(Locale.ROOT, "event=focusbuddy_output_guard_eval requestId=%s caseId=%s streaming=%b "
                        + "disposition=%s jobStatus=%s appErrorCode=%s formatCleaned=%b repairAttempts=%d "
                        + "modelRounds=%d toolCalls=%d replySource=%s repairDeltaCount=%d verifiedReplyDelivered=%b%n",
                requestId, fixture.caseId(), fixture.streaming(), actual.disposition(), reply == null ? "FAILED" : "SUCCEEDED",
                actual.appErrorCode(), actual.formatCleaned(), actual.repairAttempts(), actual.modelRounds(), actual.toolCalls(),
                replySource, stream.repairDeltaCount, verifiedReply);

        assertEquals(expected, actual, fixture.caseId() + " " + mode);
        assertEquals("NONE".equals(expected.appErrorCode()), reply != null, "reply presence");
        assertEquals(lastCheck.disposition(), actual.disposition(), "guard disposition");
        assertEquals(cleaned, actual.formatCleaned(), "observed fence cleaning");
        assertEquals(lastCheck.repairAttempt(), actual.repairAttempts(), "observed repair attempts");
        assertEquals(cursor.get(), actual.modelRounds(), "observed model rounds");
        assertEquals(toolCalls.size(), actual.toolCalls(), "observed tool executions");
        if (actual.repairAttempts() > 0) {
            assertTrue(List.of("INVALID_JSON", "INVALID_SCHEMA").contains(checks.getFirst().violation()),
                    "repair must follow a format or schema violation");
        }
        boolean expectVerified = fixture.withVerifiedEvidence() && reply != null;
        assertEquals(expectVerified, verifiedReply, "verified status and server-rendered reply");
        assertEquals(reply == null ? "unavailable" : expectVerified ? "VERIFIED_FACTS" : "MODEL_TEXT", replySource);
        if (fixture.streaming()) {
            assertEquals(0L, mockingDetails(model).getInvocations().stream()
                    .filter(call -> call.getMethod().getName().equals("call")).count(),
                    "streaming rounds must never call the synchronous model");
            assertEquals((long) expected.repairAttempts(),
                    stream.stages.stream().filter(stage -> stage.stage() == OUTPUT_REPAIRING).count(),
                    "OUTPUT_REPAIRING stage count");
            assertEquals(0, stream.repairDeltaCount, "repair rounds must not emit a delta");
            assertEquals(reply == null ? 0 : 1, stream.doneCount, "stream terminal delivery count");
            assertTrue(stream.delivered == reply, "stream done must deliver the Agent's final reply");
        }
    }

    private static Round nextRound(Fixture fixture, AtomicInteger cursor) {
        int index = cursor.getAndIncrement();
        assertTrue(index < fixture.rounds().size(), "unexpected model round");
        return fixture.rounds().get(index);
    }

    private static ChatResponse scriptedResponse(Round round) {
        if (round.tool() == null) {
            return frame(new AssistantMessage(round.text()), "stop");
        }
        String arguments = "get_task_status".equals(round.tool()) ? "{\"taskId\":41}" : "{}";
        var call = new AssistantMessage.ToolCall(round.tool(), "function", round.tool(), arguments);
        return frame(new AssistantMessage("", Map.of(), List.of(call)), "tool_calls");
    }

    private static Flux<ChatResponse> scriptedStream(Round round) {
        var chunks = round.chunks();
        return Flux.fromStream(IntStream.range(0, chunks.size()).mapToObj(index ->
                frame(new AssistantMessage(chunks.get(index)), index == chunks.size() - 1 ? "stop" : "")));
    }

    private static ChatResponse frame(AssistantMessage message, String finishReason) {
        return new ChatResponse(List.of(new Generation(message,
                ChatGenerationMetadata.builder().finishReason(finishReason).build())));
    }

    private static ToolCallback[] toolCallbacks(List<String> calls) {
        return Stream.of("get_task_status", "get_user_preferences", "create_micro_task", "get_recent_task_records")
                .map(name -> new ToolCallback() {
                    @Override
                    public ToolDefinition getToolDefinition() {
                        return ToolDefinition.builder().name(name).description("offline output guard fixture")
                                .inputSchema("{\"type\":\"object\"}").build();
                    }

                    @Override
                    public String call(String input) {
                        calls.add(name);
                        return "{\"code\":\"OK\"}";
                    }
                }).toArray(ToolCallback[]::new);
    }

    private static EvidenceSetup evidenceSetup(boolean withVerifiedEvidence) {
        if (!withVerifiedEvidence) {
            return new EvidenceSetup(AgentContextFixtures.empty(JSON), AgentContextFixtures.validator());
        }
        var stored = new TaskHistoryEntry(81, OffsetDateTime.parse("2026-11-01T03:00:00Z"),
                "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes", TaskStatus.COMPLETED, false, null, null);
        var users = mock(AppUserRepository.class);
        when(users.findById(7)).thenReturn(Optional.of(USER));
        var events = mock(TaskEventRepository.class);
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(stored));
        var history = mock(TaskHistoryService.class);
        when(history.findRecent("study", 3)).thenReturn(List.of(stored));
        return new EvidenceSetup(new FocusBuddyPromptContext(mock(UserPreferenceService.class), history, JSON, 6, 3, 64),
                new EvidenceValidationService(() -> USER, users, events));
    }

    private static final class RecordedStream implements FocusBuddyAgent.StreamEvents {
        private final List<StageEvent> stages = new ArrayList<>();
        private boolean repairing;
        private int repairDeltaCount;
        private int doneCount;
        private Reply delivered;

        @Override
        public void stage(StageEvent event) {
            stages.add(event);
            if (event.stage() == OUTPUT_REPAIRING) {
                repairing = true;
            }
        }

        @Override
        public void delta(String text) {
            if (repairing) {
                repairDeltaCount++;
            }
        }

        @Override
        public void tool(String name, String phase) { }

        @Override
        public void heartbeat() { }

        @Override
        public void done(Reply reply) {
            doneCount++;
            delivered = reply;
        }
    }

    private record Fixture(String id, String utterance, boolean streaming, boolean withVerifiedEvidence,
                           List<Round> rounds, Map<String, Outcome> expected) {
        String caseId() {
            return id.toUpperCase(Locale.ROOT);
        }
    }

    private record Round(String text, String tool, List<String> chunks) { }

    private record Outcome(String disposition, String appErrorCode, boolean formatCleaned,
                           int repairAttempts, int modelRounds, int toolCalls) { }

    private record GuardCheck(int repairAttempt, String violation, boolean formatCleaned, String disposition) { }

    private record EvidenceSetup(FocusBuddyPromptContext context, EvidenceValidationService validator) { }
}
