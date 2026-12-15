package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.support.LoopbackModelRateLimitFixture;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Permit;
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
import com.sun.net.httpserver.HttpHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.prompt.Prompt;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class FocusBuddyAgentConfigurationTest {
    private final ObjectMapper json = new ObjectMapper();
    private final QwenCallTransport transport = new QwenCallTransport(json, LoopbackModelRateLimitFixture.allow());
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final CurrentUserProvider identity = () -> new AppUser(7, "private user", UserStatus.ACTIVE);
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ExecutorService providerWorkers = Executors.newFixedThreadPool(2);
    private HttpServer server;
    private volatile int status = 200;
    private volatile String requestedTool = "get_task_status";
    private volatile boolean stallStream;
    private volatile HttpHandler providerReply;
    private final CountDownLatch providerDisconnected = new CountDownLatch(1);

    @BeforeEach
    void startOwnedFakeProvider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(providerWorkers);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            requests.add(json.readTree(exchange.getRequestBody()));
            var reply = providerReply;
            if (reply != null) {
                reply.handle(exchange);
                return;
            }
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
        providerWorkers.shutdownNow();
        workers.shutdownNow();
        transport.close();
    }

    private DashScopeConnectionProperties connection() {
        var result = new DashScopeConnectionProperties();
        result.setApiKey("fake-not-a-real-key");
        result.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        return result;
    }

    @Test
    void stoppingAnAgentRoundClosesTheProviderConnectionBeforeTheProviderFinishes(CapturedOutput logs) throws Exception {
        stallStream = true;
        var events = mock(FocusBuddyAgent.StreamEvents.class);
        doThrow(new UncheckedIOException(new IOException("disconnected"))).when(events).delta("preview");
        var agent = new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), chat(true), transport), tools(),
                identity, json, workers, Duration.ofSeconds(4), 3, 4,
                AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        assertThatThrownBy(() -> agent.chatStream(new FocusBuddyChatRequest("cancel"), events))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(providerDisconnected.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(requests).hasSize(1);
        assertThat(logs.getAll()).contains("sendStage=SENT providerOutcome=unknown httpStatus=200",
                "failureCategory=CANCELLED");
        assertThat(logs.getAll().lines().filter(line -> line.contains("event=focusbuddy_model_call"))).hasSize(1);
    }

    @Test
    void observesTailUsageAndBothFirstFrameTimesAcrossAStreamLongerThanItsIdleLimit(CapturedOutput logs) {
        String privateReply = "private-stream-output";
        String reply = """
                {"reply":"%s","evidence_record_ids":[],"evidence_claims":[]}
                """.formatted(privateReply).strip();
        providerReply = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                int split = reply.length() / 3;
                writeEvent(body, streamChunk(reply.substring(0, split), "null"));
                pause(210);
                writeEvent(body, streamChunk(reply.substring(split, 2 * split), "null"));
                pause(210);
                writeEvent(body, streamChunk(reply.substring(2 * split), "stop"));
                pause(210);
                writeEvent(body, json.writeValueAsString(Map.of("request_id", "fake", "output", Map.of("choices", List.of()),
                        "usage", Map.of("input_tokens", 23, "output_tokens", 9, "total_tokens", 32))));
                writeEvent(body, "[DONE]");
            }
        };
        try (var fast = new QwenCallTransport(json, LoopbackModelRateLimitFixture.allow(), Duration.ofSeconds(1), Duration.ofMillis(500))) {
            var result = observedAgent(fast, Duration.ofSeconds(5)).chatStream(
                    new FocusBuddyChatRequest("private-stream-input"), mock(FocusBuddyAgent.StreamEvents.class));
            assertThat(result.reply()).isEqualTo(privateReply);
        }
        assertThat(requests).hasSize(1);
        assertThat(logs.getAll()).containsPattern("entryPoint=chat_stream .*status=SUCCESS .*promptTokens=23 completionTokens=9 totalTokens=32")
                .containsPattern("firstProviderFrameMs=\\d+ ttftMs=\\d+ usageStatus=reported")
                .doesNotContain("private-stream-input", privateReply, "fake-not-a-real-key", "Authorization");
    }

    @Test
    void distinguishesReadIdleTimeoutFromBusinessDeadlineAfterSending(CapturedOutput logs) {
        assertThat(ModelCallLog.classify(new ExecutionException(new io.netty.channel.ConnectTimeoutException())))
                .isEqualTo(ModelCallLog.Failure.CONNECT_TIMEOUT);
        assertThat(ModelCallLog.classify(new ExecutionException(new TimeoutException())))
                .isEqualTo(ModelCallLog.Failure.TRANSPORT_TIMEOUT);
        providerReply = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                writeEvent(body, streamChunk("{\"reply\":\"waiting", "null"));
                pause(1100);
            }
        };
        try (var fast = new QwenCallTransport(json, LoopbackModelRateLimitFixture.allow(), Duration.ofSeconds(1), Duration.ofMillis(300))) {
            assertThatThrownBy(() -> observedAgent(fast, Duration.ofSeconds(4)).chatStream(
                    new FocusBuddyChatRequest("idle"), mock(FocusBuddyAgent.StreamEvents.class)))
                    .isInstanceOfSatisfying(FocusBuddyAgentException.class, failure ->
                            assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.MODEL_TIMEOUT));
        }
        assertThat(logs.getAll()).contains("failureCategory=READ_IDLE_TIMEOUT")
                .contains("sendStage=SENT providerOutcome=unknown httpStatus=200");

        providerReply = exchange -> {
            try { pause(1200); } finally { exchange.close(); }
        };
        assertThatThrownBy(() -> observedAgent(transport, Duration.ofMillis(450)).chat("total-deadline"))
                .isInstanceOfSatisfying(FocusBuddyAgentException.class, failure ->
                        assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.MODEL_TIMEOUT));
        assertThat(logs.getAll()).contains("failureCategory=BUSINESS_DEADLINE");
        assertThat(requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aConnectionClosedAfterReceivingTheRequestIsNeverSilentlyResent(boolean stream, CapturedOutput logs) {
        providerReply = HttpExchange::close;
        var agent = observedAgent(transport, Duration.ofSeconds(4));
        assertThatThrownBy(() -> {
            if (stream) agent.chatStream(new FocusBuddyChatRequest("private-drop-input"), mock(FocusBuddyAgent.StreamEvents.class));
            else agent.chat("private-drop-input");
        }).isInstanceOfSatisfying(FocusBuddyAgentException.class, failure ->
                assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.MODEL_UNAVAILABLE));
        assertThat(requests).hasSize(1);
        assertThat(logs.getAll()).contains("logicalAttempts=1 httpAttempts=1 sentRequests=1 sendStage=SENT providerOutcome=unknown",
                "failureCategory=UPSTREAM_DISCONNECT", "usageStatus=unknown")
                .doesNotContain("private-drop-input", "fake-not-a-real-key");
    }

    @Test
    void truncatedSseNeverLooksLikeACompleteProviderResponse(CapturedOutput logs) {
        providerReply = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 4096);
            try {
                writeEvent(exchange.getResponseBody(), streamChunk("{\"reply\":\"partial", "null"));
            } finally {
                exchange.close();
            }
        };
        assertThatThrownBy(() -> observedAgent(transport, Duration.ofSeconds(4)).chatStream(
                new FocusBuddyChatRequest("truncated"), mock(FocusBuddyAgent.StreamEvents.class)))
                .isInstanceOf(FocusBuddyAgentException.class);
        assertThat(requests).hasSize(1);
        assertThat(logs.getAll()).contains("sendStage=SENT providerOutcome=unknown httpStatus=200",
                "responseComplete=false", "failureCategory=UPSTREAM_DISCONNECT");
        assertThat(logs.getAll().lines().filter(line -> line.contains("event=focusbuddy_model_call"))).hasSize(1);
    }

    @Test
    void connectRefusalAndWorkerCancellationBeforeSendLeaveNoProviderAttempt(CapturedOutput logs) throws Exception {
        var agent = observedAgent(transport, Duration.ofSeconds(3));
        server.stop(0);
        assertThatThrownBy(() -> agent.chat("connection-refused")).isInstanceOf(FocusBuddyAgentException.class);
        assertThat(logs.getAll()).contains("logicalAttempts=1 httpAttempts=0 sentRequests=0 sendStage=NOT_SENT providerOutcome=not_sent",
                "failureCategory=CONNECT_FAILED");

        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 2; i++) workers.submit(() -> {
                occupied.countDown();
                release.await();
                return null;
            });
            assertThat(occupied.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> observedAgent(transport, Duration.ofMillis(100)).chat("queued-timeout"))
                    .isInstanceOf(FocusBuddyAgentException.class);
            assertThat(logs.getAll()).containsPattern("status=MODEL_TIMEOUT .*modelCallStarted=false .*logicalAttempts=0 "
                    + "httpAttempts=0 sentRequests=0 sendStage=NOT_SENT providerOutcome=not_sent");
        } finally {
            release.countDown();
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void explicitLogicalRetryHasOneTransportAttemptPerExchangeAndNoSecrets(CapturedOutput logs) throws Exception {
        var call = ModelCallLog.start(ModelCallLog.EntryPoint.CHAT, UUID.randomUUID().toString(), 1, ModelCallLog.Mode.SYNC);
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(false), transport);
        providerReply = exchange -> jsonReply(exchange, requests.size() == 1 ? 429 : 200, "private-retry-output", 10);
        call.submitting();
        assertThat(call.startWorker()).isTrue();
        QwenCallTransport.callSynchronously(call, () -> {
            assertThatThrownBy(() -> model.call(new Prompt("private-retry-input"))).isInstanceOf(RuntimeException.class);
            return model.call(new Prompt("private-retry-input"));
        });
        call.finish(LoggerFactory.getLogger(getClass()), "SUCCESS", true);
        assertThat(requests).hasSize(2);
        assertThat(logs.getAll()).contains("logicalAttempt=1 httpAttempt=1 transportAttempt=1 sendStage=SENT providerOutcome=response_observed httpStatus=429",
                "logicalAttempt=2 httpAttempt=2 transportAttempt=1 sendStage=SENT providerOutcome=response_observed httpStatus=200",
                "logicalAttempts=2 httpAttempts=2 sentRequests=2")
                .doesNotContain("private-retry-input", "private-retry-output", "fake-not-a-real-key", "Authorization");
    }

    @Test
    void concurrentRequestsKeepTheirTraceAndUsageOnTheCorrectIoCallbacks(CapturedOutput logs) throws Exception {
        var bothReceived = new CountDownLatch(2);
        providerReply = exchange -> {
            bothReceived.countDown();
            try {
                if (!bothReceived.await(3, TimeUnit.SECONDS)) throw new IOException("Fixture did not receive both requests");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            // Derive different usage from the known fake request path.
            boolean multimodal = exchange.getRequestURI().getPath().contains("multimodal");
            jsonReply(exchange, 200, multimodal ? "private-beta-output" : "private-alpha-output", multimodal ? 71 : 31);
        };
        var alpha = observedAgent(transport, Duration.ofSeconds(6));
        var betaSettings = chat(true);
        betaSettings.getOptions().setModel("configured-beta");
        var beta = new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), betaSettings, transport),
                tools(), identity, json, workers, Duration.ofSeconds(6), 3, 4,
                AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(() -> alpha.chat("private-alpha-input"));
            var second = callers.submit(() -> beta.chat("private-beta-input"));
            assertThat(first.get(7, TimeUnit.SECONDS).reply()).isEqualTo("private-alpha-output");
            assertThat(second.get(7, TimeUnit.SECONDS).reply()).isEqualTo("private-beta-output");
        }
        assertThat(requests).hasSize(2);
        var modelLogs = logs.getAll().lines().filter(line -> line.contains("event=focusbuddy_model_call")).toList();
        assertThat(modelLogs).hasSize(2).allSatisfy(line ->
                assertThat(line).contains("logicalAttempts=1 httpAttempts=1 sentRequests=1"));
        var tracePattern = Pattern.compile("requestId=([a-f0-9-]{36})");
        var traceIds = modelLogs.stream().map(line -> tracePattern.matcher(line).results().findFirst().orElseThrow().group(1)).toList();
        assertThat(traceIds).doesNotHaveDuplicates();
        for (String trace : traceIds) {
            assertThat(logs.getAll().lines().filter(line -> line.contains(trace) && line.contains("event=focusbuddy_qwen_http_attempt")))
                    .hasSize(1);
        }
        assertThat(logs.getAll()).containsPattern("model=configured-model .*promptTokens=31")
                .containsPattern("model=configured-beta .*promptTokens=71")
                .doesNotContain("private-alpha-input", "private-beta-input", "private-alpha-output", "private-beta-output");
    }

    @Test
    void closingTheOwnedTransportTerminatesItsEventLoopThreads() {
        var existing = ioThreads();
        providerReply = exchange -> jsonReply(exchange, 200, "close-fixture", 6);
        java.util.Set<Long> started;
        try (var owned = new QwenCallTransport(json, LoopbackModelRateLimitFixture.allow())) {
            assertThat(observedAgent(owned, Duration.ofSeconds(4)).chat("close-check").reply()).isEqualTo("close-fixture");
            started = ioThreads();
            started.removeAll(existing);
            assertThat(started).isNotEmpty();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(ioThreads()).doesNotContainAnyElementsOf(started));
    }

    private static java.util.Set<Long> ioThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("focusbuddy-qwen-io"))
                .map(Thread::threadId).collect(Collectors.toSet());
    }

    private FocusBuddyAgent observedAgent(QwenCallTransport client, Duration budget) {
        return new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), chat(false), client),
                tools(), identity, json, workers, budget, 3, 4,
                AgentContextFixtures.empty(json), AgentContextFixtures.validator());
    }

    private void jsonReply(HttpExchange exchange, int status, String text, int inputTokens) throws IOException {
        var body = json.writeValueAsBytes(Map.of("request_id", "fake", "output", Map.of("choices", List.of(Map.of(
                "finish_reason", "stop", "message", Map.of("role", "assistant", "content", AgentContextFixtures.output(text))))),
                "usage", Map.of("input_tokens", inputTokens, "output_tokens", 3, "total_tokens", inputTokens + 3)));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) { output.write(body); }
    }

    @Test
    void repeatedIdArgumentDeltasReachTheToolOnceThroughDashScope(CapturedOutput logs) {
        providerReply = exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                if (requests.size() == 1) {
                    String arguments = "{\"taskId\":" + " ".repeat(130) + "41}";
                    for (int i = 0; i < arguments.length(); i++) {
                        var function = Map.of("name", i == 0 ? "get_task_status" : "",
                                "arguments", arguments.substring(i, i + 1));
                        var call = Map.of("id", "same-id", "type", "function", "function", function);
                        var message = Map.of("role", "assistant", "content", "", "tool_calls", List.of(call));
                        var choice = Map.of("finish_reason", "null", "message", message);
                        writeEvent(body, json.writeValueAsString(Map.of("request_id", "fake",
                                "output", Map.of("choices", List.of(choice)))));
                    }
                    writeEvent(body, streamChunk("", "tool_calls"));
                } else {
                    writeEvent(body, streamChunk(AgentContextFixtures.output("Task checked."), "stop"));
                }
                writeEvent(body, "[DONE]");
            }
        };
        var agent = new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), chat(true), transport),
                tools(), identity, json, workers, Duration.ofSeconds(8), 3, 4,
                AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        var result = agent.chatStream(new FocusBuddyChatRequest("Read task 41"), mock(FocusBuddyAgent.StreamEvents.class));
        assertThat(result.toolResults()).hasSize(1);
        assertThat(requests).hasSize(2);
        assertThat(logs.getAll()).contains("toolCallsCharged=1");
    }

    private String streamChunk(String text, String finish) throws IOException {
        return json.writeValueAsString(Map.of("request_id", "fake", "output", Map.of("choices", List.of(Map.of(
                "finish_reason", finish, "message", Map.of("role", "assistant", "content", text))))));
    }

    private static void writeEvent(java.io.OutputStream body, String event) throws IOException {
        body.write(("data: " + event + "\n\n").getBytes(StandardCharsets.UTF_8));
        body.flush();
    }

    private static void pause(long millis) throws IOException {
        try { Thread.sleep(millis); }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException(failure);
        }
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
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat, transport);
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
    void customAndLegacyModelFactoriesSendTheirOwnTokenLimits() {
        var chat = chat(false);
        var configured = FocusBuddyAgentConfiguration.createModel(connection(), chat, transport, 3072);
        var legacy = FocusBuddyAgentConfiguration.createModel(connection(), chat, transport);

        configured.call(new Prompt("Plan multiple tasks"));
        legacy.call(new Prompt("Plan a task"));

        assertThat(requests).extracting(request -> request.path("parameters").path("max_tokens").asInt())
                .containsExactly(3072, 1536);
        assertThat(chat.getOptions().getMaxTokens()).isEqualTo(9000);
    }

    @ParameterizedTest
    @ValueSource(ints = {511, 4097})
    void rejectsAgentTokenLimitsOutsideTheSupportedRange(int maxTokens) {
        assertThatThrownBy(() -> FocusBuddyAgentConfiguration.createModel(connection(), chat(false), transport, maxTokens))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxTokens must be between 512 and 4096");
        assertThat(requests).isEmpty();
    }

    @Test
    void nativeProviderCanRequestTheNoArgumentPreferenceToolAndReceiveItsStructuredResult() {
        requestedTool = "get_user_preferences";
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(false), transport);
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
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(multimodal), transport);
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
        var agent = new FocusBuddyAgent(FocusBuddyAgentConfiguration.createModel(connection(), chat(false), transport), tools(), identity,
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
        var model = FocusBuddyAgentConfiguration.createModel(connection(), chat(false), transport);
        var agent = new FocusBuddyAgent(model, tools(), identity, json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
        assertThatThrownBy(() -> agent.chat("Task")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.MODEL_UNAVAILABLE));
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void generationLossAtNettyWriteNeverReachesProviderAndClosesApproval(boolean streaming) {
        var settled = new CopyOnWriteArrayList<Permit.State>();
        var acquisitionOnIo = new java.util.concurrent.atomic.AtomicBoolean();
        try (var guarded = new QwenCallTransport(json, id -> {
            acquisitionOnIo.set(reactor.core.scheduler.Schedulers.isInNonBlockingThread());
            return new Permit(System.nanoTime() + Duration.ofSeconds(2).toNanos(), false, () -> false, settled::add);
        })) {
            var agent = observedAgent(guarded, Duration.ofSeconds(4));
            assertThatThrownBy(() -> {
                if (streaming) agent.chatStream(new FocusBuddyChatRequest("guard check"), mock(FocusBuddyAgent.StreamEvents.class));
                else agent.chat("guard check");
            }).isInstanceOfSatisfying(FocusBuddyAgentException.class, failure ->
                    assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.GLOBAL_LIMITER_UNAVAILABLE));
        }
        assertThat(acquisitionOnIo).isFalse();
        assertThat(requests).isEmpty();
        assertThat(settled).containsExactly(Permit.State.APPROVED_UNSENT);
    }

    private ApplicationContextRunner timeoutRunner(String... properties) {
        return new ApplicationContextRunner().withUserConfiguration(FocusBuddyAgentConfiguration.class)
                .withUserConfiguration(com.sharkat.aiagent.focusbuddy.redis.RedisRateLimitConfiguration.class)
                .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(
                        org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()))
                .withPropertyValues("spring.profiles.active=focusbuddy-dev")
                .withPropertyValues(properties)
                .withBean(DashScopeConnectionProperties.class, this::connection)
                .withBean(DashScopeChatProperties.class, () -> chat(false))
                .withBean(CurrentUserProvider.class, () -> identity)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService.class, AgentContextFixtures::validator)
                .withBean(UserPreferenceService.class, () -> mock(UserPreferenceService.class))
                .withBean(TaskHistoryService.class, () -> mock(TaskHistoryService.class))
                .withBean("focusBuddyTools", ToolCallback[].class, this::tools);
    }

    @Test
    void bindsBothTimeouts() {
        timeoutRunner("focusbuddy.agent.timeout-seconds=73", "focusbuddy.agent.read-idle-timeout-seconds=39")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(org.springframework.test.util.ReflectionTestUtils.getField(ctx.getBean(FocusBuddyAgent.class), "timeoutNanos"))
                            .isEqualTo(Duration.ofSeconds(73).toNanos());
                    var client = (reactor.netty.http.client.HttpClient) org.springframework.test.util.ReflectionTestUtils
                            .getField(ctx.getBean(QwenCallTransport.class), "stream");
                    assertThat(client.configuration().responseTimeout()).isEqualTo(Duration.ofSeconds(39));
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 181})
    void rejectsInvalidTimeouts(int value) {
        timeoutRunner("focusbuddy.agent.timeout-seconds=" + value).run(ctx ->
                assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("timeoutSeconds must be between 1 and 180"));
        timeoutRunner("focusbuddy.agent.read-idle-timeout-seconds=" + value).run(ctx ->
                assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("readIdleTimeoutSeconds must be between 1 and 180"));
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
                .withUserConfiguration(com.sharkat.aiagent.focusbuddy.redis.RedisRateLimitConfiguration.class)
                .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(
                        org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()))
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
