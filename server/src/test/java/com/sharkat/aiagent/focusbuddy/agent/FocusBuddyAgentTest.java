package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import com.sharkat.aiagent.focusbuddy.tool.UserPreferenceTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException.Reason.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class FocusBuddyAgentTest {
    private final ChatModel model = mock(ChatModel.class);
    private final ExecutorService workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy());
    private final AtomicInteger toolExecutions = new AtomicInteger();

    @BeforeEach
    void configuredOptions() {
        when(model.getDefaultOptions()).thenReturn(DashScopeChatOptions.builder().withModel("configured-model")
                .withInternalToolExecutionEnabled(false).build());
    }

    @AfterEach
    void stopOwnedWorkers() { workers.shutdownNow(); }

    private ToolCallback callback(String name, Supplier<String> output) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("test fixture").inputSchema("{\"type\":\"object\"}").build();
            }
            public String call(String input) {
                toolExecutions.incrementAndGet();
                return output.get();
            }
        };
    }

    private ToolCallback[] tools(Supplier<String> statusResult) {
        return new ToolCallback[]{callback("get_task_status", statusResult), callback("create_micro_task",
                () -> "{\"code\":\"PENDING_CONFIRMATION\"}"),
                callback("get_user_preferences", () -> "{\"code\":\"OK\",\"preferences\":[]}"),
                callback("get_recent_task_records", () -> "{\"code\":\"OK\",\"records\":[]}")};
    }

    private FocusBuddyAgent agent(Duration budget, ToolCallback[] callbacks) {
        return new FocusBuddyAgent(model, callbacks, () -> new AppUser(7, "private user", UserStatus.ACTIVE),
                new ObjectMapper(), workers, budget, 3, 4, AgentContextFixtures.empty(new ObjectMapper()), AgentContextFixtures.validator());
    }

    private FocusBuddyAgent agent() {
        return agent(Duration.ofSeconds(2), tools(() -> "{\"code\":\"OK\",\"task\":{\"id\":41}}"));
    }

    private static ChatResponse requested(int count, String name) {
        var calls = java.util.stream.IntStream.range(0, count)
                .mapToObj(index -> new AssistantMessage.ToolCall("call-" + index, "function", name, "{\"taskId\":41}")).toList();
        return requested(calls);
    }

    private static ChatResponse requested(AssistantMessage.ToolCall... calls) {
        return requested(List.of(calls));
    }

    private static ChatResponse requested(List<AssistantMessage.ToolCall> calls) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of(), calls),
                ChatGenerationMetadata.builder().finishReason("tool_calls").build())));
    }

    private static AssistantMessage.ToolCall call(String id, String tool, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", tool, arguments);
    }

    private static ChatResponse text(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(AgentContextFixtures.output(text)),
                ChatGenerationMetadata.builder().finishReason("stop").build())));
    }

    @Test
    void correlatesRoundToolAndFinalLogsWithoutLoggingInputs(CapturedOutput logs) {
        var tool = new AssistantMessage("", Map.of(), List.of(new AssistantMessage.ToolCall(
                "private-tool-id", "function", "get_task_status", "{\"taskId\":41,\"extra\":\"private-tool-input\"}")));
        var reply = text("private-model-reply");
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(tool,
                        ChatGenerationMetadata.builder().finishReason("tool_calls").build()))),
                new ChatResponse(reply.getResults(), ChatResponseMetadata.builder().usage(new DefaultUsage(11, 7, 18)).build()));

        assertThat(agent().chat("private-chat-prompt").reply()).isEqualTo("private-model-reply");

        var trace = java.util.regex.Pattern.compile("event=focusbuddy_agent_request entryPoint=chat requestId=([a-f0-9-]+)")
                .matcher(logs.getAll());
        assertThat(trace.find()).isTrue();
        String requestId = trace.group(1);
        assertThat(logs.getAll()).containsPattern("requestId=" + requestId + " round=1 .*status=SUCCESS elapsedMs=\\d+"
                        + " finishReason=tool_calls outputChars=0 toolCalls=1 promptTokens=unavailable")
                .containsPattern("requestId=" + requestId + " round=2 .*status=SUCCESS .*finishReason=stop"
                        + " .*promptTokens=11 completionTokens=7 totalTokens=18")
                .containsPattern("requestId=" + requestId + " round=1 toolCallIndex=1 tool=get_task_status status=OK elapsedMs=\\d+")
                .contains("modelRoundsUsed=2 modelRoundBudget=3 toolCallsUsed=1 toolCallBudget=4 crossRoundRepeat=false")
                .doesNotContain("private-tool-id", "private-tool-input", "private-model-reply", "private-chat-prompt", "private user");
    }

    @Test
    void recordsStreamUsageFromAUsageOnlyFrame(CapturedOutput logs) {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text("reply"),
                new ChatResponse(List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(20, 8, 28)).build())));
        var events = mock(FocusBuddyAgent.StreamEvents.class);

        assertThat(agent().chatStream(new FocusBuddyChatRequest("stream"), events).reply()).isEqualTo("reply");
        verify(events).done(any());
        assertThat(logs.getAll()).containsPattern("entryPoint=chat_stream .*status=SUCCESS .*finishReason=stop .*"
                + "promptTokens=20 completionTokens=8 totalTokens=28 .*responseComplete=true");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{|JSON_PARSE",
            "{\"reply\":\"valid\",\"evidence_record_ids\":[]}|DTO_VALIDATION",
            "{\"reply\":23,\"evidence_record_ids\":[],\"evidence_claims\":[]}|DTO_VALIDATION"
    })
    void distinguishesJsonAndDtoFailuresWithoutChangingTheError(String raw, String phase, CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(raw),
                ChatGenerationMetadata.builder().finishReason("stop").build()))));
        assertThatThrownBy(() -> agent().chat("private-chat-prompt")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(INVALID_MODEL_OUTPUT));
        assertThat(logs.getAll()).contains("status=INVALID_MODEL_OUTPUT phase=" + phase).doesNotContain("private-chat-prompt");
    }

    @Test
    void recordsModelRequestFailureWithoutLoggingTheExceptionMessage(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("private-api-key"));
        assertThatThrownBy(() -> agent().chat("input")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(MODEL_UNAVAILABLE));
        assertThat(logs.getAll()).contains("status=MODEL_UNAVAILABLE phase=MODEL_REQUEST")
                .containsPattern("status=MODEL_UNAVAILABLE .*finishReason=unavailable .*exceptionType=IllegalStateException")
                .doesNotContain("private-api-key");
    }

    @Test
    void streamingDisconnectCancelsProviderAndNeverFinishesTheReply() throws Exception {
        var cancelled = new CountDownLatch(1);
        var events = mock(FocusBuddyAgent.StreamEvents.class);
        doThrow(new UncheckedIOException(new IOException("client disconnected"))).when(events).delta("预览");
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                        new Generation(new AssistantMessage("{\"reply\":\"预览")))))
                .concatWith(Flux.never()).doOnCancel(cancelled::countDown));
        assertThatThrownBy(() -> agent().chatStream(new FocusBuddyChatRequest("cancel"), events))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
        verify(events, never()).done(any());
        assertThat(toolExecutions).hasValue(0);
    }

    @Test
    void streamingTimeoutCancelsAnUpstreamThatNeverFinishes(CapturedOutput logs) throws Exception {
        var cancelled = new CountDownLatch(1);
        var events = mock(FocusBuddyAgent.StreamEvents.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.<ChatResponse>never().doOnCancel(cancelled::countDown));
        var bounded = agent(Duration.ofMillis(600), tools(() -> "{}"));
        assertThatThrownBy(() -> bounded.chatStream(new FocusBuddyChatRequest("timeout"), events))
                .isInstanceOfSatisfying(FocusBuddyAgentException.class, error -> assertThat(error.reason()).isEqualTo(MODEL_TIMEOUT));
        assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
        verify(events, never()).done(any());
        assertThat(logs.getAll()).contains("status=MODEL_TIMEOUT phase=MODEL_REQUEST")
                .contains("timeoutPhase=MODEL_REQUEST budgetMs=600");
    }

    @Test
    void previewDecodesSplitEscapesAndNeverEmitsOtherJsonFields() {
        var preview = new ReplyPreview();
        assertThat(preview.append("{\"rep")).isEmpty();
        assertThat(preview.append("ly\":\"开\\uD83")).isEqualTo("开");
        assertThat(preview.append("D\\uDE")).isEmpty();
        assertThat(preview.append("03\\n下一步\",\"evidence_record_ids\":[\"123\"]}")).isEqualTo("😃\n下一步");
        assertThat(new ReplyPreview().append("{\"evidence_claims\":[],\"reply\":\"hidden\"}")).isEmpty();
    }

    @Test
    void rejectsUnstructuredFinalOutputInsteadOfDisplayingUnverifiedText() {
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("未经结构化校验的历史说法"),
                ChatGenerationMetadata.builder().finishReason("stop").build()))));
        assertThatThrownBy(() -> agent().chat("建议"))
                .isInstanceOfSatisfying(FocusBuddyAgentException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(INVALID_MODEL_OUTPUT));
    }

    @Test
    void repeatedToolRequestsCannotExceedThreeModelRounds(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"));
        assertThatThrownBy(() -> agent().chat("status 41")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(AGENT_LIMIT_REACHED));
        verify(model, times(3)).call(any(Prompt.class));
        assertThat(toolExecutions).hasValue(2);
        assertThat(logs.getAll()).containsPattern("round=2 toolCallIndex=2 .*executed=true crossRoundRepeat=true")
                .containsPattern("round=3 .*status=TOOL_ROUND_CLOSED .*executed=false")
                .contains("status=AGENT_LIMIT_REACHED phase=MODEL_ROUND_BUDGET")
                .contains("modelRoundsUsed=3 modelRoundBudget=3 toolCallsUsed=2 toolCallBudget=4 crossRoundRepeat=true");
    }

    @Test
    void toolBudgetIsSharedAcrossModelRoundsAndRejectsTheWholeExcessBatch() {
        when(model.call(any(Prompt.class))).thenReturn(requested(3, "get_task_status"), requested(2, "get_task_status"));
        assertThatThrownBy(() -> agent().chat("status 41")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(AGENT_LIMIT_REACHED));
        assertThat(toolExecutions).hasValue(3);
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void reusesSameBatchSnapshotsButRereadsInANewRoundAndRequest(CapturedOutput logs) {
        var preferences = mock(UserPreferenceService.class);
        var callbacks = tools(() -> "{}");
        callbacks[2] = new UserPreferenceTool(preferences, new ObjectMapper());
        var agent = agent(Duration.ofSeconds(3), callbacks);
        var sameBatch = requested(call("pref-a", "get_user_preferences", "{}"),
                call("pref-b", "get_user_preferences", "{ }"));
        var nextRound = requested(call("pref-c", "get_user_preferences", "{}"));
        when(model.call(any(Prompt.class))).thenReturn(sameBatch, nextRound, text("first"), nextRound, text("second"));

        assertThat(agent.chat("read preferences").toolResults()).hasSize(3);
        assertThat(agent.chat("read preferences again").toolResults()).hasSize(1);
        verify(preferences, times(3)).listPreferences();
        assertThat(logs.getAll()).containsPattern("round=1 toolCallIndex=2 .*executed=false .*sameBatchRepeat=true reused=true")
                .containsPattern("round=2 toolCallIndex=3 .*executed=true crossRoundRepeat=true .*reused=false")
                .contains("toolCallsUsed=2 toolCallBudget=4 crossRoundRepeat=true toolCallsCharged=3");
    }

    @Test
    void comparesValidatedHistoryArgumentsWithTheirDefaultsAndKeepsDifferentParametersSeparate(CapturedOutput logs) {
        var history = mock(TaskHistoryService.class);
        var callbacks = tools(() -> "{}");
        callbacks[3] = new RecentTaskRecordsTool(history, new ObjectMapper());
        when(model.call(any(Prompt.class))).thenReturn(requested(
                call("a", "get_recent_task_records", "{\"category\":\" study \"}"),
                call("b", "get_recent_task_records", "{\"limit\":5,\"category\":\"study\"}"),
                call("c", "get_recent_task_records", "{\"category\":\"study\",\"limit\":6}")), text("history checked"));

        assertThat(agent(Duration.ofSeconds(3), callbacks).chat("check history").toolResults()).hasSize(3);
        verify(history).findRecent("study", 5);
        verify(history).findRecent("study", 6);
        verifyNoMoreInteractions(history);
        assertThat(logs.getAll()).containsPattern("toolCallIndex=2 .*executed=false .*sameBatchRepeat=true reused=true")
                .containsPattern("toolCallIndex=3 .*executed=true .*sameBatchRepeat=false reused=false");
    }

    @Test
    void returnsOnePendingCandidateForEquivalentProposalsWithoutWrites(CapturedOutput logs) {
        var tasks = mock(BusinessDataService.class);
        var callbacks = tools(() -> "{}");
        callbacks[1] = new CreateMicroTaskTool(tasks, () -> new AppUser(7, "fixture", UserStatus.ACTIVE), new ObjectMapper());
        when(model.call(any(Prompt.class))).thenReturn(requested(
                call("proposal-a", "create_micro_task", "{\"title\":\"Plan\",\"steps\":[\"Open\",\"Read\"]}"),
                call("proposal-b", "create_micro_task", "{\"steps\":[\"Open\",\"Read\"],\"title\":\" Plan \",\"category\":\"general\"}")));

        var result = agent(Duration.ofSeconds(3), callbacks).chat("plan this");
        assertThat(result.toolResults()).hasSize(1);
        assertThat(result.toolResults().getFirst().result().path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
        verifyNoInteractions(tasks);
        verify(model).call(any(Prompt.class));
        assertThat(logs.getAll()).containsPattern("toolCallIndex=2 .*executed=false .*sameBatchRepeat=true reused=true");
    }

    @Test
    void lastRoundOffersNoToolsAndRejectsAnyToolResponseBeforeExecution(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"));

        assertThatThrownBy(() -> agent().chat("status 41")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(AGENT_LIMIT_REACHED));
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).call(prompts.capture());
        assertThat(((ToolCallingChatOptions) prompts.getAllValues().get(1).getOptions()).getToolCallbacks()).hasSize(4);
        var finalPrompt = prompts.getValue();
        assertThat(((ToolCallingChatOptions) finalPrompt.getOptions()).getToolCallbacks()).isEmpty();
        assertThat(finalPrompt.getInstructions().getFirst().getText()).contains("本轮不可调用工具", "JSON");
        assertThat(toolExecutions).hasValue(2);
        assertThat(logs.getAll()).containsPattern("round=3 .*status=TOOL_ROUND_CLOSED .*executed=false")
                .contains("status=AGENT_LIMIT_REACHED phase=MODEL_ROUND_BUDGET");
    }

    @Test
    void mixedBatchWithAnUnknownToolDoesNotExecuteEvenTheAllowedPrefix() {
        var requested = new AssistantMessage("", Map.of(), List.of(
                new AssistantMessage.ToolCall("one", "function", "get_task_status", "{}"),
                new AssistantMessage.ToolCall("two", "function", "file_operation", "{}")));
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(requested,
                ChatGenerationMetadata.builder().finishReason("tool_calls").build()))));
        assertThatThrownBy(() -> agent().chat("status")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(TOOL_NOT_ALLOWED));
        assertThat(toolExecutions).hasValue(0);
    }

    @Test
    void saturatedWorkerPoolFailsBeforeAnotherModelCall() throws Exception {
        var occupied = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocker = workers.submit(() -> {
            occupied.countDown();
            try { release.await(); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
        });
        try {
            assertThat(occupied.await(1, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> agent().chat("task")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(MODEL_BUSY));
            verify(model, never()).call(any(Prompt.class));
        } finally {
            release.countDown();
            blocker.get(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void timeoutCancelsTheWaitAndLateModelToolRequestsNeverExecute() throws Exception {
        var release = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            try {
                try { release.await(); } catch (InterruptedException ignored) { interrupted.countDown(); release.await(); }
                return requested(1, "get_task_status");
            } finally { finished.countDown(); }
        });
        try {
            var agent = agent(Duration.ofMillis(100), tools(() -> "{\"code\":\"OK\"}"));
            assertThatThrownBy(() -> agent.chat("task")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(MODEL_TIMEOUT));
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(toolExecutions).hasValue(0);
        } finally { release.countDown(); }
        assertThat(finished.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(toolExecutions).hasValue(0);
    }

    @Test
    void toolExceptionsAreNotFedBackToTheModelOrReturnedAsSuccess(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"));
        var agent = agent(Duration.ofSeconds(2), tools(() -> { throw new IllegalStateException("private SQL password=secret"); }));
        assertThatThrownBy(() -> agent.chat("status")).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> {
                    assertThat(failure.reason()).isEqualTo(TOOL_FAILURE);
                    assertThat(failure.getMessage()).doesNotContain("private", "password", "secret");
                });
        verify(model, times(1)).call(any(Prompt.class));
        assertThat(logs.getAll()).containsPattern("tool=get_task_status status=EXECUTION_FAILED elapsedMs=\\d+"
                        + " executed=true crossRoundRepeat=false exceptionType=IllegalStateException failureCategory=TOOL_EXECUTION")
                .contains("status=TOOL_FAILURE phase=TOOL_EXECUTION")
                .doesNotContain("private SQL password=secret");
    }

    @Test
    void recordsStructuredToolArgumentRejection(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"));
        var result = agent(Duration.ofSeconds(2), tools(() -> "{\"code\":\"INVALID_ARGUMENT\"}")).chat("status");
        assertThat(result.toolResults().getFirst().result().path("code").asText()).isEqualTo("INVALID_ARGUMENT");
        assertThat(logs.getAll()).containsPattern("tool=get_task_status status=INVALID_ARGUMENT .*failureCategory=ARGUMENT_VALIDATION")
                .contains("status=TOOL_REPORTED_FAILURE phase=TOOL_ARGUMENT_VALIDATION");
    }

    @Test
    void structuredToolFailureIsReturnedWithoutModelReinterpretation() {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"));
        var result = agent(Duration.ofSeconds(2), tools(() -> "{\"code\":\"NOT_FOUND\",\"task\":null}" )).chat("status");
        assertThat(result.toolResults()).hasSize(1);
        assertThat(result.toolResults().getFirst().result().path("code").asText()).isEqualTo("NOT_FOUND");
        verify(model, times(1)).call(any(Prompt.class));
    }

    @Test
    void laterRequestsDoNotInheritPreviousMessagesOrToolResults() {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"), text("First answer"), text("Second answer"));
        var agent = agent();
        assertThat(agent.chat("first private message").toolResults()).hasSize(1);
        assertThat(agent.chat("second message").toolResults()).isEmpty();
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).call(prompts.capture());
        var latest = prompts.getAllValues().getLast();
        assertThat(latest.getInstructions()).hasSize(3);
        assertThat(latest.getInstructions().getLast().getText()).isEqualTo("second message");
        assertThat(latest.getContents()).doesNotContain("first private message", "First answer");
    }

    @Test
    void newConversationsReloadFactsAndOnlyExplicitConversationIdsReusePlainMessages() {
        var json = new ObjectMapper();
        var preferences = mock(UserPreferenceService.class);
        var history = mock(TaskHistoryService.class);
        when(preferences.listPreferences()).thenReturn(List.of(new UserPreference(1, 7, "reply_style", "详细", "USER", OffsetDateTime.now())));
        when(history.findRecent("study", 3)).thenReturn(List.of(new TaskHistoryEntry(81, OffsetDateTime.now(),
                "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes", TaskStatus.COMPLETED, false, null, null)));
        when(model.call(any(Prompt.class))).thenReturn(text("先打开资料。"), text("接着读第一段。"), text("先打开一份资料。"));
        var context = new FocusBuddyPromptContext(preferences, history, json, 6, 3, 64);
        var agent = new FocusBuddyAgent(model, tools(() -> "{}"), () -> new AppUser(7, "private", UserStatus.ACTIVE),
                json, workers, Duration.ofSeconds(2), 3, 4, context, AgentContextFixtures.validator());
        var first = agent.chat(new FocusBuddyChatRequest("first private message", null, "study"));
        var second = agent.chat(new FocusBuddyChatRequest("what next", first.conversationId(), "study"));
        var fresh = agent.chat(new FocusBuddyChatRequest("new dialogue", null, "study"));
        assertThat(second.conversationId()).isEqualTo(first.conversationId());
        assertThat(fresh.conversationId()).isNotEqualTo(first.conversationId());
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).call(prompts.capture());
        var initial = prompts.getAllValues().getFirst();
        assertThat(initial.getInstructions().get(1)).isInstanceOf(org.springframework.ai.chat.messages.UserMessage.class);
        assertThat(initial.getInstructions().get(1).getText()).contains("reply_style", "详细", "event_id", "81", "USER_REPORTED_NOT_STARTED");
        assertThat(prompts.getAllValues().get(1).getContents()).contains("first private message", "先打开资料。");
        assertThat(prompts.getAllValues().getLast().getContents()).doesNotContain("first private message", "what next");
        verify(preferences, times(3)).listPreferences();
        verify(history, times(3)).findRecent("study", 3);
    }

    @Test
    void toolDerivedRepliesAreNotReplayedAsShortTermEvidenceEvenWithTheSameConversationId() {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"), text("private derived reply"), text("new reply"));
        var agent = agent();
        var id = UUID.randomUUID();
        agent.chat(new FocusBuddyChatRequest("first tool input", id, null));
        agent.chat(new FocusBuddyChatRequest("next question", id, null));
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).call(prompts.capture());
        assertThat(prompts.getAllValues().getLast().getContents()).doesNotContain("first tool input", "private derived reply");
    }

    @Test
    void failedModelCallsDoNotInsertPartialMessagesIntoTheWindow() {
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("private"));
        var agent = agent();
        var id = UUID.randomUUID();
        assertThatThrownBy(() -> agent.chat(new FocusBuddyChatRequest("failed private message", id, null)))
                .isInstanceOf(FocusBuddyAgentException.class);
        when(model.call(any(Prompt.class))).thenReturn(text("先打开资料。"));
        agent.chat(new FocusBuddyChatRequest("retry", id, null));
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertThat(prompts.getAllValues().getLast().getContents()).doesNotContain("failed private message");
    }

    @Test
    void legacyOrDuplicateCallbacksCannotEnterTheAgentEvenThroughBadWiring() {
        var legacy = callback("terminal_operation", () -> "private");
        assertThatIllegalArgumentException().isThrownBy(() -> agent(Duration.ofSeconds(2), new ToolCallback[]{legacy}));
        var status = callback("get_task_status", () -> "{}");
        assertThatIllegalArgumentException().isThrownBy(() -> agent(Duration.ofSeconds(2), new ToolCallback[]{status, status, callback("get_user_preferences", () -> "{}"),
                callback("get_recent_task_records", () -> "{}")}));
    }
}
