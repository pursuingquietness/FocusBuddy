package com.sharkat.aiagent.focusbuddy.eval;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.agent.AgentContextFixtures;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutput;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionService;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Offline evaluation set: fixed model responses and mocked tools only, so no API key,
 * network call or real Qwen quota is consumed. Every case states its expected outcome,
 * and the {@link AfterAll} report prints how many cases were executed and passed.
 */
class FocusBuddyEvalTest {
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final AppUser EVAL_USER = new AppUser(7, "offline-eval", UserStatus.ACTIVE);
    private static final Map<String, Counter> STATS = new LinkedHashMap<>();

    static final class Counter {
        private final AtomicInteger executed = new AtomicInteger();
        private final AtomicInteger passed = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
    }

    @BeforeAll
    static void resetCounters() {
        STATS.put("task-decomposition", new Counter());
        STATS.put("tool-intent", new Counter());
        STATS.put("citation", new Counter());
    }

    @AfterAll
    static void printReport() {
        System.out.println("[eval] offline evaluation summary (fixed model responses, no real Qwen):");
        STATS.forEach((dataset, counter) -> System.out.printf("[eval] %-18s executed=%d passed=%d failed=%d%n",
                dataset, counter.executed.get(), counter.passed.get(), counter.failed.get()));
    }

    @TestFactory
    Stream<DynamicTest> taskDecompositionEvaluation() {
        return cases("task-decomposition.jsonl").stream()
                .map(testCase -> dynamic("task-decomposition", testCase, () -> evaluateDecomposition(testCase)));
    }

    @TestFactory
    Stream<DynamicTest> toolIntentEvaluation() {
        return cases("tool-intent.jsonl").stream()
                .map(testCase -> dynamic("tool-intent", testCase, () -> evaluateToolIntent(testCase)));
    }

    @TestFactory
    Stream<DynamicTest> citationEvaluation() {
        return cases("citation.jsonl").stream()
                .map(testCase -> dynamic("citation", testCase, () -> evaluateCitation(testCase)));
    }

    private static DynamicTest dynamic(String dataset, JsonNode testCase, org.junit.jupiter.api.function.Executable body) {
        String id = testCase.path("id").asText();
        String expectation = testCase.path("expect").asText();
        String input = testCase.path("input").asText(testCase.path("utterance").asText(""));
        return DynamicTest.dynamicTest(id + " [" + expectation + "] " + input, () -> {
            var counter = STATS.get(dataset);
            counter.executed.incrementAndGet();
            try {
                body.execute();
                counter.passed.incrementAndGet();
            } catch (Throwable failure) {
                counter.failed.incrementAndGet();
                throw failure;
            }
        });
    }

    private static void evaluateDecomposition(JsonNode testCase) {
        String response = modelResponse(testCase);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            var service = new TaskSuggestionService(() -> EVAL_USER, ignored -> response, JSON, workers, Duration.ofSeconds(2));
            if ("ACCEPT".equals(testCase.path("expect").asText())) {
                TaskSuggestion suggestion = service.suggest(testCase.path("input").asText());
                JsonNode expected = testCase.get("expected");
                assertThat(suggestion.title()).isEqualTo(expected.get("title").asText());
                assertThat(suggestion.steps()).isEqualTo(textList(expected.get("steps")));
                assertThat(suggestion.suggestedFirstStep()).isEqualTo(expected.get("suggestedFirstStep").asText());
                assertThat(suggestion.suggestedTimeboxSeconds()).isEqualTo(expected.get("suggestedTimeboxSeconds").asInt());
                assertThat(suggestion.evidenceRecordIds()).isEmpty();
                return;
            }
            assertThatThrownBy(() -> service.suggest(testCase.path("input").asText()))
                    .as("candidate must be rejected before it can be confirmed")
                    .isInstanceOfSatisfying(TaskSuggestionException.class,
                            failure -> assertThat(failure.reason().name()).isEqualTo(testCase.path("reason").asText()));
        } finally {
            workers.shutdownNow();
        }
    }

    private static void evaluateToolIntent(JsonNode testCase) {
        JsonNode script = testCase.get("script");
        AtomicInteger cursor = new AtomicInteger();
        Map<String, String> toolResults = new HashMap<>();
        if (testCase.has("toolResults")) {
            testCase.get("toolResults").properties().forEach(field ->
                    toolResults.put(field.getKey(), field.getValue().isTextual() ? field.getValue().asText() : field.getValue().toString()));
        }
        ChatModel model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(DashScopeChatOptions.builder().withModel("offline-eval-model")
                .withInternalToolExecutionEnabled(false).build());
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            int index = cursor.getAndIncrement();
            assertThat(index).as("model rounds must stay inside the scripted conversation").isLessThan(script.size());
            return scriptedResponse(script.get(index));
        });
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            var agent = new FocusBuddyAgent(model, callbacks(toolResults), () -> EVAL_USER, JSON, workers,
                    Duration.ofSeconds(5), 3, 4, AgentContextFixtures.empty(JSON), AgentContextFixtures.validator());
            String expectation = testCase.path("expect").asText();
            switch (expectation) {
                case "REPLY", "PENDING", "TOOL_REPORTED_FAILURE" -> {
                    var reply = agent.chat(testCase.path("utterance").asText());
                    assertThat(reply.reply()).isNotBlank();
                    if (testCase.has("replyContains")) {
                        assertThat(reply.reply()).contains(testCase.get("replyContains").asText());
                    }
                    if (testCase.has("executed")) {
                        assertThat(reply.toolResults().stream().map(FocusBuddyAgent.ToolResult::toolName).toList())
                                .isEqualTo(textList(testCase.get("executed")));
                    }
                }
                default -> assertThatThrownBy(() -> agent.chat(testCase.path("utterance").asText()))
                        .isInstanceOfSatisfying(FocusBuddyAgentException.class,
                                failure -> assertThat(failure.reason().name()).isEqualTo(testCase.path("reason").asText()));
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static void evaluateCitation(JsonNode testCase) {
        UserStatus status = UserStatus.valueOf(testCase.path("userStatus").asText("ACTIVE"));
        AppUser user = new AppUser(7, "offline-eval", status);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findById(7)).thenReturn(Optional.of(user));
        Map<Long, TaskHistoryEntry> stored = new HashMap<>();
        if (testCase.has("stored")) {
            testCase.get("stored").forEach(record -> {
                var entry = historyEntry(record);
                stored.put(entry.eventId(), entry);
            });
        }
        TaskEventRepository events = mock(TaskEventRepository.class);
        when(events.findFeedbackEvidence(eq(7L), anyLong()))
                .thenAnswer(invocation -> Optional.ofNullable(stored.get(invocation.getArgument(1, Long.class))));
        var validator = new EvidenceValidationService(() -> user, users, events);

        JsonNode outputNode = testCase.get("output");
        if ("INVALID_OUTPUT".equals(testCase.path("expect").asText())) {
            assertThatThrownBy(() -> FocusBuddyAgentOutput.from(outputNode)).isInstanceOf(IllegalArgumentException.class);
            return;
        }
        var output = FocusBuddyAgentOutput.from(outputNode);
        List<RecentTaskRecordsTool.Evidence> supplied = new ArrayList<>();
        testCase.withArray("supplied").forEach(node -> supplied.add(JSON.convertValue(node, RecentTaskRecordsTool.Evidence.class)));

        if ("ACCEPT".equals(testCase.path("expect").asText())) {
            var verified = validator.validate(output, supplied);
            assertThat(verified).hasSize(testCase.path("verified").asInt());
            if (!verified.isEmpty()) {
                assertThat(verified.getFirst().eventId()).isEqualTo(output.evidenceRecordIds().getFirst());
            }
            return;
        }
        assertThatThrownBy(() -> validator.validate(output, supplied))
                .isInstanceOfSatisfying(BusinessDataException.class,
                        failure -> assertThat(failure.reason().name()).isEqualTo(testCase.path("reason").asText()));
    }

    private static List<JsonNode> cases(String file) {
        try (InputStream in = FocusBuddyEvalTest.class.getResourceAsStream("/focusbuddy/eval/" + file)) {
            assertThat(in).as("missing evaluation dataset " + file).isNotNull();
            return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines()
                    .filter(line -> !line.isBlank())
                    .map(line -> {
                        try {
                            return JSON.readTree(line);
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    })
                    .toList();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static String modelResponse(JsonNode testCase) {
        if (testCase.has("modelText")) {
            return testCase.get("modelText").asText();
        }
        ObjectNode model = testCase.get("model").deepCopy();
        if (testCase.has("repeat")) {
            JsonNode repeat = testCase.get("repeat");
            setPath(model, repeat.path("field").asText(), repeat.path("char").asText().repeat(repeat.path("count").asInt()));
        }
        return model.toString();
    }

    private static void setPath(ObjectNode node, String path, String value) {
        String[] parts = path.split("\\.", 2);
        if (parts.length == 1) {
            node.put(path, value);
            return;
        }
        JsonNode child = node.get(parts[0]);
        if (child instanceof ArrayNode array) {
            array.set(Integer.parseInt(parts[1]), TextNode.valueOf(value));
            return;
        }
        setPath((ObjectNode) child, parts[1], value);
    }

    private static ChatResponse scriptedResponse(JsonNode step) {
        if ("text".equals(step.path("kind").asText("tool"))) {
            String text = step.has("raw") ? step.get("raw").asText() : AgentContextFixtures.output(step.path("reply").asText());
            return new ChatResponse(List.of(new Generation(new AssistantMessage(text),
                    ChatGenerationMetadata.builder().finishReason("stop").build())));
        }
        int count = step.path("calls").asInt(1);
        String tool = step.path("tool").asText();
        String arguments = step.has("arguments") ? step.get("arguments").toString() : "{}";
        String type = step.path("type").asText("function");
        boolean sharedId = step.path("sameId").asBoolean(false);
        List<AssistantMessage.ToolCall> calls = IntStream.range(0, count)
                .mapToObj(index -> new AssistantMessage.ToolCall(sharedId ? "call-shared" : "call-" + index, type, tool, arguments))
                .toList();
        return new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of(), calls),
                ChatGenerationMetadata.builder().finishReason("tool_calls").build())));
    }

    private static ToolCallback[] callbacks(Map<String, String> configured) {
        return new ToolCallback[]{
                callback("get_task_status", configured),
                callback("create_micro_task", configured),
                callback("get_user_preferences", configured),
                callback("get_recent_task_records", configured)};
    }

    private static ToolCallback callback(String name, Map<String, String> configured) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("offline evaluation fixture")
                        .inputSchema("{\"type\":\"object\"}").build();
            }

            @Override
            public String call(String input) {
                String result = configured.get(name);
                if ("__throw".equals(result)) {
                    throw new IllegalStateException("offline evaluation fixture tool failure");
                }
                if ("__nonobject".equals(result)) {
                    return "not-json";
                }
                if (result != null) {
                    return result;
                }
                return switch (name) {
                    case "get_task_status" -> "{\"code\":\"OK\",\"task\":{\"id\":41,\"status\":\"TODO\"}}";
                    case "create_micro_task" -> "{\"code\":\"PENDING_CONFIRMATION\"}";
                    case "get_user_preferences" -> "{\"code\":\"OK\",\"preferences\":[]}";
                    default -> "{\"code\":\"OK\",\"records\":[]}";
                };
            }
        };
    }

    private static TaskHistoryEntry historyEntry(JsonNode record) {
        return new TaskHistoryEntry(
                Long.parseLong(record.get("event_id").asText()),
                OffsetDateTime.parse(record.get("event_time").asText()),
                record.get("event_type").asText(),
                record.get("task_id").asLong(),
                record.get("category").asText(),
                record.get("task_title").asText(),
                com.sharkat.aiagent.focusbuddy.model.TaskStatus.valueOf(record.get("current_task_status").asText()),
                record.get("reported_started").asBoolean(),
                record.hasNonNull("session_id") ? record.get("session_id").asLong() : null,
                record.hasNonNull("planned_duration_seconds") ? record.get("planned_duration_seconds").asInt() : null);
    }

    private static List<String> textList(JsonNode array) {
        var values = new ArrayList<String>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }
}
