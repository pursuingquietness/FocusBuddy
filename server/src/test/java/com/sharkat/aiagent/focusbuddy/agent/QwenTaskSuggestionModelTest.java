package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.support.LoopbackModelRateLimitFixture;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionConfiguration;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionService;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class QwenTaskSuggestionModelTest {
    private final ObjectMapper json = new ObjectMapper();
    private final QwenCallTransport transport = new QwenCallTransport(json, LoopbackModelRateLimitFixture.allow());
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private volatile int status = 200;
    private volatile String finishReason = "stop";
    private volatile String output = "validated later";

    @BeforeEach
    void startOwnedFakeProvider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            requests.add(json.readTree(exchange.getRequestBody()));
            var body = json.writeValueAsBytes(Map.of("request_id", "fake", "output", Map.of("choices", List.of(Map.of(
                    "finish_reason", finishReason, "message", Map.of("role", "assistant", "content", output)))),
                    "usage", Map.of("input_tokens", 10, "output_tokens", 10, "total_tokens", 20)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopOnlyOwnedFakeProvider() {
        server.stop(0);
        transport.close();
    }

    private DashScopeConnectionProperties connection() {
        var connection = new DashScopeConnectionProperties();
        connection.setApiKey("fake-not-a-real-key");
        connection.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        return connection;
    }

    private DashScopeChatProperties chat(boolean multimodal) {
        var chat = new DashScopeChatProperties();
        // The library initializes chat.baseUrl independently of the common connection properties.
        // Pin both so a default can never redirect this fake-key fixture to the remote provider.
        chat.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        chat.setOptions(DashScopeChatOptions.builder().withModel("configured-model")
                .withMultiModel(multimodal).withEnableThinking(false).withMaxToken(9000)
                .withSeed(12345).withRepetitionPenalty(1.2)
                .withInternalToolExecutionEnabled(true).build());
        return chat;
    }

    @Test
    void preservesConfiguredModelAndModalityWithoutChangingSharedOptionsOrAddingTools() {
        var chat = chat(true);
        var model = new TaskSuggestionConfiguration().taskSuggestionModel(connection(), chat, transport);
        assertThat(model.generate("Prepare meeting {userId:999}")).isEqualTo(output);
        assertThat(paths).containsExactly("/api/v1/services/aigc/multimodal-generation/generation");
        var request = requests.getFirst();
        assertThat(request.path("model").asText()).isEqualTo("configured-model");
        assertThat(request.path("parameters").path("max_tokens").asInt()).isEqualTo(1536);
        assertThat(request.path("parameters").path("seed").asInt()).isEqualTo(12345);
        assertThat(request.path("parameters").path("repetition_penalty").asDouble()).isEqualTo(1.2);
        assertThat(request.path("input").path("messages").size()).isEqualTo(2);
        String body = request.toString();
        assertThat(body).contains("Prepare meeting {userId:999}", "evidenceRecordIds", "suggestedTimeboxSeconds");
        assertThat(body).doesNotContain("tool_calls", "function", "恋爱", "fake-not-a-real-key");
        assertThat(request.path("parameters").path("tools").size()).isZero();
        assertThat(chat.getOptions().getMaxTokens()).isEqualTo(9000);
        assertThat(chat.getOptions().getInternalToolExecutionEnabled()).isTrue();
        assertThat(chat.getOptions().getMultiModel()).isTrue();
        assertThat(chat.getOptions().getSeed()).isEqualTo(12345);
        assertThat(chat.getOptions().getRepetitionPenalty()).isEqualTo(1.2);
    }

    @Test
    void supportsConfiguredTextModeAsWell() {
        var model = new TaskSuggestionConfiguration().taskSuggestionModel(connection(), chat(false), transport);
        assertThat(model.generate("Open report")).isEqualTo(output);
        assertThat(paths).containsExactly("/api/v1/services/aigc/text-generation/generation");
    }

    @Test
    void provider500DoesNotAutomaticallyRetry() {
        status = 500;
        var model = new TaskSuggestionConfiguration().taskSuggestionModel(connection(), chat(true), transport);
        assertThatThrownBy(() -> model.generate("task")).isInstanceOf(RuntimeException.class);
        assertThat(requests).hasSize(1);
    }

    @Test
    void recordsProviderUsageOnTheSameTraceAsTheActualSuggestionRequest(CapturedOutput logs) {
        output = """
                {"title":"private-suggestion","steps":["Open the file","Read the first line"],
                 "stepEstimatedMinutes":[2,5],
                 "suggestedFirstStep":"Open the file","suggestedTimeboxSeconds":120,
                 "reason":"Start with one line","evidenceRecordIds":[]}
                """;
        var model = new TaskSuggestionConfiguration().taskSuggestionModel(connection(), chat(false), transport);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var service = new TaskSuggestionService(() -> new AppUser(7, "Fixture", UserStatus.ACTIVE),
                    model, json, workers, Duration.ofSeconds(5));
            assertThat(service.suggest("private-suggestion-input").title()).isEqualTo("private-suggestion");
        }
        assertThat(requests).hasSize(1);
        assertThat(logs.getAll()).containsPattern("event=focusbuddy_model_call entryPoint=task_suggestion .*"
                        + "promptTokens=10 completionTokens=10 totalTokens=20 .*sentRequests=1 .*usageStatus=reported")
                .containsPattern("event=focusbuddy_qwen_http_attempt entryPoint=task_suggestion .*sendStage=SENT")
                .containsPattern("event=focusbuddy_task_suggestion entryPoint=task_suggestion .*status=SUCCESS")
                .doesNotContain("private-suggestion-input", "private-suggestion", "fake-not-a-real-key");
    }

    @Test
    void truncatedOrEmptyCompletionCannotMasqueradeAsValidCandidate() {
        finishReason = "length";
        var model = new TaskSuggestionConfiguration().taskSuggestionModel(connection(), chat(true), transport);
        assertThatThrownBy(() -> model.generate("task")).isInstanceOf(RuntimeException.class);
        finishReason = "stop";
        output = "";
        assertThatThrownBy(() -> model.generate("task")).isInstanceOf(RuntimeException.class);
        assertThat(requests).hasSize(2);
    }
}
