package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.tool.UserPreferenceTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FocusBuddyAgentConfigurationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final CurrentUserProvider identity = () -> new AppUser(7, "private user", UserStatus.ACTIVE);
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private HttpServer server;
    private volatile int status = 200;
    private volatile String requestedTool = "get_task_status";
    private volatile boolean stallStream;
    private final CountDownLatch providerDisconnected = new CountDownLatch(1);

    @BeforeEach
    void startOwnedFakeProvider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            requests.add(json.readTree(exchange.getRequestBody()));
            if (stallStream) {
                stalledResponse(exchange);
                return;
            }
            boolean first = requests.size() == 1;
            var message = first ? Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
                    "id", "status-call", "type", "function", "function", Map.of("name", requestedTool,
                            "arguments", switch (requestedTool) {
                                case "get_user_preferences" -> "{}";
                                case "get_recent_task_records" -> "{\"category\":\"study\"}";
                                default -> "{\"taskId\":41}";
                            }))))
                    : Map.of("role", "assistant", "content", AgentContextFixtures.output("Read the recorded task state."));
            var body = json.writeValueAsBytes(Map.of("request_id", "fake", "output", Map.of("choices", List.of(Map.of(
                    "finish_reason", first ? "tool_calls" : "stop", "message", message))),
                    "usage", Map.of("input_tokens", 10, "output_tokens", 10)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopOnlyOwnedFixtures() {
        server.stop(0);
        workers.shutdownNow();
    }

    private DashScopeConnectionProperties connection() {
        var result = new DashScopeConnectionProperties();
        result.setApiKey("fake-not-a-real-key");
        result.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        return result;
    }

    @Test
    void stoppingAnAgentRoundClosesTheProviderConnectionBeforeTheProviderFinishes() throws Exception {
        stallStream = true;
        var events = mock(FocusBuddyAgent.StreamEvents.class);
        doThrow(new UncheckedIOException(new IOException("disconnected"))).when(events).delta("preview");
        var agent = new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), chat(true)), tools(),
                identity, json, workers, Duration.ofSeconds(4), 3, 4,
                AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        assertThatThrownBy(() -> agent.chatStream(new FocusBuddyChatRequest("cancel"), events))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(providerDisconnected.await(3, TimeUnit.SECONDS)).isTrue();
    }

    private void stalledResponse(HttpExchange exchange) throws IOException {
        var chunk = Map.of("request_id", "fake", "output", Map.of("choices", List.of(Map.of(
                "finish_reason", "null", "message", Map.of("role", "assistant", "content", "{\"reply\":\"preview")))),
                "usage", Map.of("input_tokens", 5, "output_tokens", 1));
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            output.write(("data: " + json.writeValueAsString(chunk) + "\n\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
            byte[] heartbeat = (": " + " ".repeat(4096) + "\n\n").getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < 45; i++) {
                Thread.sleep(100);
                output.write(heartbeat);
                output.flush();
            }
        } catch (IOException disconnected) {
            providerDisconnected.countDown();
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private DashScopeChatProperties chat(boolean multimodal) {
        var result = new DashScopeChatProperties();
        result.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        result.setOptions(DashScopeChatOptions.builder().withModel("configured-model").withMultiModel(multimodal)
                .withEnableThinking(false).withTemperature(0.4).withSeed(12345).withRepetitionPenalty(1.2)
                .withMaxToken(9000).withEnableSearch(true).withInternalToolExecutionEnabled(true).build());
        return result;
    }

    private ToolCallback callback(String name, String result) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("offline test")
                        .inputSchema("{\"type\":\"object\",\"properties\":{\"taskId\":{\"type\":\"integer\"}}}").build();
            }
            public String call(String input) { return result; }
        };
    }

    private ToolCallback[] tools() {
        var history = mock(TaskHistoryService.class);
        when(history.findRecent("study", 5)).thenReturn(List.of(new TaskHistoryEntry(9007199254740993L,
                OffsetDateTime.parse("2026-11-01T03:00:00Z"), "USER_REPORTED_NOT_STARTED", 41, "study",
                "Read notes", TaskStatus.COMPLETED, false, null, null)));
        return new ToolCallback[]{callback("get_task_status", "{\"code\":\"OK\",\"task\":{\"id\":41}}"),
                callback("create_micro_task", "{\"code\":\"PENDING_CONFIRMATION\"}"),
                new UserPreferenceTool(mock(UserPreferenceService.class), json), new RecentTaskRecordsTool(history, json)};
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preservesConfiguredInterfaceAndUsesNativeToolsWithoutMutatingSharedOptions(boolean multimodal) {
        var chat = chat(multimodal);
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat);
        var options = (DashScopeChatOptions) model.getDefaultOptions();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
        var agent = new FocusBuddyAgent(model, tools(), identity, json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        assertThat(agent.chat("Read task 41").toolResults().getFirst().result().path("task").path("id").asInt()).isEqualTo(41);
        assertThat(requests).hasSize(2);
        String endpoint = multimodal ? "/api/v1/services/aigc/multimodal-generation/generation"
                : "/api/v1/services/aigc/text-generation/generation";
        assertThat(paths).containsExactly(endpoint, endpoint);
        var request = requests.getFirst();
        assertThat(request.path("model").asText()).isEqualTo("configured-model");
        assertThat(request.path("parameters").path("max_tokens").asInt()).isEqualTo(1536);
        assertThat(request.path("parameters").path("seed").asInt()).isEqualTo(12345);
        assertThat(request.path("parameters").path("repetition_penalty").asDouble()).isEqualTo(1.2);
        assertThat(request.path("parameters").path("enable_search").asBoolean()).isFalse();
        assertThat(request.path("parameters").path("tools")).hasSize(4);
        assertThat(request.toString()).contains("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records")
                .doesNotContain("terminal_operation", "file_operation", "private user", "fake-not-a-real-key");
        assertThat(requests.getLast().path("input").path("messages").toString()).contains("tool", "status-call", "OK");
        assertThat(chat.getOptions().getInternalToolExecutionEnabled()).isTrue();
        assertThat(chat.getOptions().getEnableSearch()).isTrue();
        assertThat(chat.getOptions().getMaxTokens()).isEqualTo(9000);
        assertThat(chat.getOptions().getMultiModel()).isEqualTo(multimodal);
    }

    @Test
    void nativeProviderCanRequestTheNoArgumentPreferenceToolAndReceiveItsStructuredResult() {
        requestedTool = "get_user_preferences";
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(false));
        var agent = new FocusBuddyAgent(model, tools(), identity, json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        var result = agent.chat("读取我的明确偏好").toolResults().getFirst();
        assertThat(result.toolName()).isEqualTo("get_user_preferences");
        assertThat(result.result().path("code").asText()).isEqualTo("OK");
        assertThat(result.result().path("preferences").isArray()).isTrue();
        assertThat(result.result().path("preferences").size()).isZero();
        assertThat(requests).hasSize(2);
        var definition = requests.getFirst().path("parameters").path("tools").get(2).path("function");
        assertThat(definition.path("name").asText()).isEqualTo("get_user_preferences");
        assertThat(definition.path("parameters").path("properties").isObject()).isTrue();
        assertThat(definition.path("parameters").path("properties").size()).isZero();
        assertThat(definition.path("parameters").path("additionalProperties").asBoolean(true)).isFalse();
        assertThat(requests.getLast().path("input").path("messages").toString())
                .contains("get_user_preferences", "preferences", "OK").doesNotContain("private user", "user_id", "userId");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nativeProviderReceivesBoundedHistoryToolAndOriginalEventReferences(boolean multimodal) {
        requestedTool = "get_recent_task_records";
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(multimodal));
        var agent = new FocusBuddyAgent(model, tools(), identity, json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        var result = agent.chat("参考我学习任务的真实反馈").toolResults().getFirst();
        assertThat(result.toolName()).isEqualTo("get_recent_task_records");
        var evidence = result.result().path("records").get(0);
        assertThat(evidence.path("event_id").isTextual()).isTrue();
        assertThat(evidence.path("event_id").asText()).isEqualTo("9007199254740993");
        assertThat(evidence.path("reported_started").asBoolean(true)).isFalse();
        assertThat(evidence.path("planned_duration_seconds").isNull()).isTrue();
        assertThat(requests).hasSize(2);
        var definition = requests.getFirst().path("parameters").path("tools").get(3).path("function");
        assertThat(definition.path("name").asText()).isEqualTo("get_recent_task_records");
        var parameters = definition.path("parameters");
        assertThat(parameters.path("properties").size()).isEqualTo(2);
        assertThat(parameters.path("properties").path("limit").path("maximum").asInt()).isEqualTo(10);
        assertThat(parameters.path("additionalProperties").asBoolean(true)).isFalse();
        assertThat(requests.getLast().path("input").path("messages").toString())
                .contains("9007199254740993", "event_id", "USER_REPORTED_NOT_STARTED")
                .doesNotContain("private user", "user_id", "payload_json");
    }

    @Test
    void freshBusinessContextIsSentToTheNativeProviderBeforeAnyToolChoice() {
        var preferences = mock(UserPreferenceService.class);
        var history = mock(TaskHistoryService.class);
        when(preferences.listPreferences()).thenReturn(List.of(new UserPreference(1, 7, "reply_style", "详细", "USER", OffsetDateTime.now())));
        when(history.findRecent("study", 3)).thenReturn(List.of(new TaskHistoryEntry(81, OffsetDateTime.now(),
                "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes", TaskStatus.TODO, false, null, null)));
        var context = new FocusBuddyPromptContext(preferences, history, json, 6, 3, 64);
        var agent = new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), chat(false)), tools(), identity,
                json, workers, Duration.ofSeconds(3), 3, 4, context, AgentContextFixtures.validator());
        agent.chat(new FocusBuddyChatRequest("帮我开始学习", null, "study"));
        var messages = requests.getFirst().path("input").path("messages");
        assertThat(messages.get(1).path("role").asText()).isEqualTo("user");
        assertThat(messages.get(1).path("content").asText()).contains("FOCUSBUDDY_CONTEXT_DATA", "详细", "USER_REPORTED_NOT_STARTED", "81");
        assertThat(messages.toString()).doesNotContain("private user", "user_id", "updatedAt");
    }

    @Test
    void failedProviderIsNotAutomaticallyRetried() {
        status = 500;
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(false));
        var agent = new FocusBuddyAgent(model, tools(), identity, json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        assertThatThrownBy(() -> agent.chat("Task")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.MODEL_UNAVAILABLE));
        assertThat(requests).hasSize(1);
    }

    @Test
    void ordinaryProfilesDoNotCreateAnAgentOrItsWorkers() {
        new ApplicationContextRunner().withUserConfiguration(FocusBuddyAgentConfiguration.class)
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(FocusBuddyAgent.class)
                        .doesNotHaveBean("focusBuddyAgentWorkers"));
    }

    @Test
    void qualifiedBusinessToolsAndBoundedWorkersDoNotReplaceLegacyModelOrTools() {
        var legacyModel = mock(ChatModel.class);
        var legacyTools = new ToolCallback[]{callback("terminal_operation", "unused")};
        new ApplicationContextRunner().withUserConfiguration(FocusBuddyAgentConfiguration.class)
                .withPropertyValues("spring.profiles.active=focusbuddy-dev")
                .withBean(DashScopeConnectionProperties.class, this::connection)
                .withBean(DashScopeChatProperties.class, () -> chat(false))
                .withBean(CurrentUserProvider.class, () -> identity)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService.class, AgentContextFixtures::validator)
                .withBean(UserPreferenceService.class, () -> mock(UserPreferenceService.class))
                .withBean(TaskHistoryService.class, () -> mock(TaskHistoryService.class))
                .withBean("focusBuddyTools", ToolCallback[].class, this::tools)
                .withBean("allTools", ToolCallback[].class, () -> legacyTools)
                .withBean("dashscopeChatModel", ChatModel.class, () -> legacyModel)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().hasSingleBean(FocusBuddyAgent.class);
                    assertThat(ctx.getBean("allTools")).isSameAs(legacyTools);
                    assertThat(ctx.getBean("dashscopeChatModel")).isSameAs(legacyModel);
                    assertThat(ctx.getBeansOfType(ChatModel.class)).hasSize(1);
                    var executor = ctx.getBean("focusBuddyAgentWorkers", ExecutorService.class);
                    var entered = new CountDownLatch(2);
                    var release = new CountDownLatch(1);
                    Runnable block = () -> {
                        entered.countDown();
                        try { release.await(); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
                    };
                    try {
                        executor.submit(block);
                        executor.submit(block);
                        assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                        assertThatThrownBy(() -> executor.submit(block)).isInstanceOf(RejectedExecutionException.class);
                    } finally { release.countDown(); }
                });
        assertThat(requests).isEmpty();
    }
}
