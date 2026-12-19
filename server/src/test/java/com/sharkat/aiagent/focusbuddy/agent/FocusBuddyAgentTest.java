package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.OutputGuardPolicy;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.StageEvent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.StreamEvents;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.TraceSummary;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskCreateRequest;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Denied;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Permit;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskCreationConfirmation;
import com.sharkat.aiagent.focusbuddy.tool.UserPreferenceTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.PrematureCloseException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.AgentStage.*;
import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException.Reason.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class FocusBuddyAgentTest {
    private static final OutputGuardPolicy REPAIR_ENABLED = new OutputGuardPolicy(false, 1);
    private static final FocusBuddyChatRequest STUDY_REQUEST = new FocusBuddyChatRequest("review study feedback", null, "study");
    private static final TaskHistoryEntry STUDY_FACT = new TaskHistoryEntry(81, OffsetDateTime.parse("2026-11-01T03:00:00Z"),
            "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes", TaskStatus.COMPLETED, false, null, null);
    private static final String EVIDENCE_OUTPUT = """
            {"reply":"You already started studying.","evidence_record_ids":["81"],"evidence_claims":[
              {"event_id":"81","task_id":"41","reported_started":false}]}
            """;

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

    @Test
    void streamingDoesNotMergeCompleteDuplicatesOrRelaxTheToolBudget() {
        var round = new StreamedAgentRound();
        var complete = call("id", "get_task_status", "{}");
        round.accept(requested(complete, complete), 4, ignored -> {});
        assertThat(round.result().getResult().getOutput().getToolCalls()).containsExactly(complete, complete);
        assertAgentFailure(() -> new StreamedAgentRound().accept(requested(5, "get_task_status"), 4,
                ignored -> {}), AGENT_LIMIT_REACHED);
    }

    @Test
    void streamedFragmentsCannotSwitchToolsOrSmuggleExtraArguments() {
        var start = call("id", "get_task_status", "{");
        for (var end : List.of(call("id", "create_micro_task", "}"), call("id", "", "}{}"),
                call("id", "", " ".repeat(16384) + "}"), call("id", "", "unfinished"))) {
            assertAgentFailure(() -> new StreamedAgentRound().accept(requested(start, end), 4,
                    ignored -> {}), INVALID_MODEL_OUTPUT);
        }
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
        return frame(AgentContextFixtures.output(text), "stop");
    }

    private static ChatResponse streamText(String reply) {
        var output = new ObjectMapper().createObjectNode().put("reply", reply);
        output.putArray("evidence_record_ids");
        output.putArray("evidence_claims");
        return frame(output.toString(), "stop");
    }

    private static ChatResponse frame(String raw, String finishReason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(raw),
                ChatGenerationMetadata.builder().finishReason(finishReason).build())));
    }

    private static ChatResponse withUsage(ChatResponse response, Usage usage) {
        return new ChatResponse(response.getResults(), ChatResponseMetadata.builder().usage(usage).build());
    }

    private FocusBuddyAgent guardedAgent(OutputGuardPolicy policy, ToolCallback[] callbacks,
                                         TaskHistoryService history, EvidenceValidationService validator) {
        var json = new ObjectMapper();
        var context = new FocusBuddyPromptContext(mock(UserPreferenceService.class), history, json, 6, 3, 64);
        return new FocusBuddyAgent(model, callbacks, () -> new AppUser(7, "fixture", UserStatus.ACTIVE),
                json, workers, Duration.ofSeconds(5), 3, 4, context, validator, policy);
    }

    private FocusBuddyAgent guardedAgent(OutputGuardPolicy policy) {
        return guardedAgent(policy, tools(() -> "{\"code\":\"OK\"}"), mock(TaskHistoryService.class),
                AgentContextFixtures.validator());
    }

    private FocusBuddyAgent repairAgentWithStudyEvidence(TaskEventRepository events, UserStatus storedUserStatus) {
        return agentWithStudyEvidence(REPAIR_ENABLED, events, storedUserStatus);
    }

    private FocusBuddyAgent agentWithStudyEvidence(OutputGuardPolicy policy, TaskEventRepository events,
                                                   UserStatus storedUserStatus) {
        var history = mock(TaskHistoryService.class);
        when(history.findRecent("study", 3)).thenReturn(List.of(STUDY_FACT));
        var user = new AppUser(7, "fixture", UserStatus.ACTIVE);
        var users = mock(AppUserRepository.class);
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "fixture", storedUserStatus)));
        return guardedAgent(policy, tools(() -> "{}"), history, new EvidenceValidationService(() -> user, users, events));
    }

    private static void assertRepairPrompt(Prompt prompt, String violationText) {
        assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks()).isEmpty();
        assertThat(prompt.getInstructions().getFirst().getText()).containsOnlyOnce("本轮不可调用工具");
        var instruction = prompt.getInstructions().getLast();
        assertThat(instruction).isInstanceOf(UserMessage.class);
        assertThat(instruction.getText()).contains("上一轮输出未通过" + violationText, "reply", "evidence_record_ids",
                "evidence_claims", "Markdown 围栏", "额外文字", "不要调用工具");
    }

    private static void assertGuardLog(CapturedOutput logs, int round, int repairAttempt, boolean passed,
                                       AgentOutputGuard.Violation violation, boolean cleaned,
                                       AgentOutputGuard.Disposition disposition) {
        assertThat(logs.getAll()).containsPattern("event=focusbuddy_output_guard entryPoint=chat(?:_stream)? requestId=[a-f0-9-]+"
                + " round=" + round + " repairAttempt=" + repairAttempt + " passed=" + passed + " violation=" + violation
                + " formatCleaned=" + cleaned + " disposition=" + disposition + " elapsedMs=\\d+");
    }

    private static void assertAgentFailure(org.assertj.core.api.ThrowableAssert.ThrowingCallable request,
                                           FocusBuddyAgentException.Reason reason) {
        assertThatThrownBy(request).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

    private static List<StageEvent> assertStages(StreamEvents events, org.assertj.core.groups.Tuple... expected) {
        var stages = ArgumentCaptor.forClass(StageEvent.class);
        verify(events, times(expected.length)).stage(stages.capture());
        var actual = stages.getAllValues();
        assertThat(actual).extracting(StageEvent::stage, StageEvent::round, StageEvent::code).containsExactly(expected);
        assertThat(actual).extracting(StageEvent::elapsedMs).allMatch(elapsed -> elapsed >= 0).isSorted();
        return actual;
    }

    @Test
    void directStreamFinalizesBeforeDone() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(text("start here")));
        var events = mock(StreamEvents.class);

        var reply = guardedAgent(OutputGuardPolicy.disabled()).chatStream(new FocusBuddyChatRequest("start"), events);

        var stages = assertStages(events, tuple(THINKING, 1, null), tuple(OUTPUT_VALIDATING, 1, null),
                tuple(FINALIZING, 1, null));
        var order = inOrder(events);
        order.verify(events).stage(stages.getLast());
        order.verify(events).done(reply);
        assertThat(reply.reply()).isEqualTo("start here");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamFinalizesWithVerifiedEvidenceAfterValidation(boolean fenced) {
        var storage = mock(TaskEventRepository.class);
        when(storage.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(STUDY_FACT));
        String output = fenced ? "```json\n" + EVIDENCE_OUTPUT + "\n```" : EVIDENCE_OUTPUT;
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(frame(output, "stop")));
        var events = mock(StreamEvents.class);

        var reply = agentWithStudyEvidence(new OutputGuardPolicy(fenced, 0), storage, UserStatus.ACTIVE)
                .chatStream(STUDY_REQUEST, events);

        var thinking = tuple(THINKING, 1, null);
        var validating = tuple(OUTPUT_VALIDATING, 1, null);
        var finalizing = tuple(FINALIZING, 1, "EVIDENCE_VERIFIED");
        if (fenced) {
            assertStages(events, thinking, validating, tuple(OUTPUT_VALIDATING, 1, "CLEANED_FENCE"), finalizing);
        } else {
            assertStages(events, thinking, validating, finalizing);
        }
        assertThat(reply.reply()).isEqualTo("事件 #81（任务 #41）：用户当时自述未启动。");
        assertThat(reply.evidenceRecords()).containsExactly(RecentTaskRecordsTool.Evidence.from(STUDY_FACT));
        verify(storage).findFeedbackEvidence(7, 81);
        verify(events).done(reply);
    }

    @Test
    void toolStagePrecedesRunningAndTheNextRoundSummarizes() {
        when(model.stream(any(Prompt.class))).thenReturn(
                Flux.just(requested(1, "get_task_status")), Flux.just(text("task summary")));
        var events = mock(StreamEvents.class);

        var reply = guardedAgent(OutputGuardPolicy.disabled()).chatStream(new FocusBuddyChatRequest("status"), events);

        var stages = assertStages(events, tuple(THINKING, 1, null), tuple(TOOL_CALLING, 1, null),
                tuple(THINKING, 2, null), tuple(OUTPUT_VALIDATING, 2, null), tuple(FINALIZING, 2, null));
        var order = inOrder(events);
        order.verify(events).stage(stages.get(1));
        order.verify(events).tool("get_task_status", "running");
        order.verify(events).tool("get_task_status", "finished");
        order.verify(events).stage(stages.get(2));
        order.verify(events).done(reply);
        assertThat(reply.reply()).isEqualTo("task summary");
        assertThat(toolExecutions).hasValue(1);
    }

    @Test
    void missingTaskFinalizesWithoutAnotherRound() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(requested(1, "get_task_status")));
        var events = mock(StreamEvents.class);
        var runner = guardedAgent(OutputGuardPolicy.disabled(), tools(() -> "{\"code\":\"NOT_FOUND\"}"),
                mock(TaskHistoryService.class), AgentContextFixtures.validator());

        var reply = runner.chatStream(new FocusBuddyChatRequest("task"), events);

        var stages = assertStages(events, tuple(THINKING, 1, null), tuple(TOOL_CALLING, 1, null),
                tuple(FINALIZING, 1, null));
        var order = inOrder(events);
        order.verify(events).stage(stages.get(1));
        order.verify(events).tool("get_task_status", "running");
        order.verify(events).tool("get_task_status", "finished");
        order.verify(events).stage(stages.getLast());
        order.verify(events).done(reply);
        assertThat(reply.toolResults().getFirst().result().path("code").asText()).isEqualTo("NOT_FOUND");
        verify(model).stream(any(Prompt.class));
    }

    private static ChatResponse proposal() {
        return requested(call("proposal", "create_micro_task", "{\"title\":\"Plan\",\"steps\":[\"Open\",\"Read\"],\"stepEstimatedMinutes\":[2,5]}"));
    }

    private FocusBuddyAgent candidateAgent() {
        var callbacks = tools(() -> "{\"code\":\"OK\"}");
        callbacks[1] = new CreateMicroTaskTool(() -> new AppUser(7, "fixture", UserStatus.ACTIVE), new ObjectMapper());
        return guardedAgent(OutputGuardPolicy.disabled(), callbacks, mock(TaskHistoryService.class), AgentContextFixtures.validator());
    }

    private static ChatResponse thinking(String value) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of("reasoningContent", value), List.of()),
                ChatGenerationMetadata.builder().finishReason("").build())));
    }

    @Test
    void streamsReasoningAcrossRoundsWithoutCountingItAsFirstRoundTtft() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(thinking("first"), proposal()),
                Flux.just(thinking("second"), streamText("ready")));
        var events = mock(StreamEvents.class);
        var reply = candidateAgent().chatStream(new FocusBuddyChatRequest("plan"), events);
        var order = inOrder(events);
        order.verify(events).reasoning("first", 1);
        order.verify(events).reasoning("second", 2);
        order.verify(events).delta("ready");
        order.verify(events).done(reply);
        assertThat(reply.trace().firstRoundModelTtftMs()).isNull();
    }

    @Test
    void repairSuppressesReasoningAndDelta() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(frame("{", "stop")),
                Flux.just(thinking("private repair"), streamText("repaired")));
        var events = mock(StreamEvents.class);
        var reply = guardedAgent(REPAIR_ENABLED).chatStream(new FocusBuddyChatRequest("start"), events);
        assertThat(reply.reply()).isEqualTo("repaired");
        verify(events, never()).reasoning(anyString(), anyInt());
        verify(events, never()).delta("repaired");
        verify(events).done(reply);
    }

    @Test
    void reasoningIsTruncatedAtLimitWithoutFailingReply() {
        String first = "a".repeat(24570);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(thinking(first), thinking("123456789"),
                thinking("ignored"), streamText("ready")));
        var events = mock(StreamEvents.class);
        var reply = agent().chatStream(new FocusBuddyChatRequest("start"), events);
        verify(events).reasoning(first, 1);
        verify(events).reasoning("123456", 1);
        verify(events, times(2)).reasoning(anyString(), anyInt());
        assertThat(reply.reply()).isEqualTo("ready");
    }

    @Test
    void streamsExplanationAfterRegisteringPendingCandidate() {
        String explanation = "可以先打开资料，在下方勾选后到右侧确认保存。";
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(proposal()), Flux.just(streamText(explanation)));
        var events = mock(StreamEvents.class);

        var reply = candidateAgent().chatStream(new FocusBuddyChatRequest("plan"), events);

        var stages = assertStages(events, tuple(THINKING, 1, null), tuple(TOOL_CALLING, 1, null), tuple(THINKING, 2, null),
                tuple(OUTPUT_VALIDATING, 2, null), tuple(FINALIZING, 2, null));
        var order = inOrder(events);
        order.verify(events).stage(stages.get(2));
        order.verify(events).delta(explanation);
        order.verify(events).stage(stages.get(3));
        order.verify(events).stage(stages.getLast());
        order.verify(events).done(reply);
        assertThat(reply.reply()).isEqualTo(explanation);
        assertThat(reply.toolResults()).singleElement().satisfies(result -> {
            assertThat(result.result().path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(result.result().at("/pendingAction/candidate/title").asText()).isEqualTo("Plan");
        });
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(prompts.capture());
        var prompt = prompts.getValue();
        assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks()).isEmpty();
        assertThat(prompt.getInstructions().getFirst().getText()).contains("本轮不可调用工具", "右侧确认面板");
        assertThat(prompt.getInstructions().getLast()).isInstanceOf(ToolResponseMessage.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"timeout", "invalid JSON", "tool call", "missing response"})
    void explanationFailurePreservesTheRegisteredJobSlotWithoutWrites(String failure) {
        Flux<ChatResponse> second = switch (failure) {
            case "timeout" -> Flux.error(new TimeoutException("provider timeout"));
            case "invalid JSON" -> Flux.just(frame("invalid", "stop"));
            case "tool call" -> Flux.just(proposal());
            case "missing response" -> Flux.empty();
            default -> throw new AssertionError(failure);
        };
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(proposal()), second);
        var writer = mock(CreateMicroTaskTool.ConfirmedWriter.class);
        var slots = new ArrayList<FocusBuddyAgent.PendingCandidate>();
        var hooks = new FocusBuddyAgent.JobHooks(UUID.randomUUID(), attempt -> Long.MAX_VALUE, ignored -> {},
                ignored -> {}, ignored -> {}, Map.of(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY, writer), slots::add);
        var events = mock(StreamEvents.class);

        var reply = candidateAgent().executeJob(new FocusBuddyChatRequest("plan"), events, hooks);

        assertThat(reply.reply()).isEqualTo(failure.equals("timeout")
                ? "已为你生成候选任务，但详细说明生成超时未完整输出。你可以直接在下方勾选并核对后确认保存。"
                : "候选任务尚未保存，请核对并通过任务确认接口明确保存。");
        assertThat(reply.toolResults()).singleElement().satisfies(result -> {
            assertThat(result.result().path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            var action = result.result().path("pendingAction");
            assertThat(slots).singleElement().satisfies(slot -> {
                assertThat(slot.candidateId().toString()).isEqualTo(action.path("requestId").asText());
                assertThat(slot.callIndex()).isEqualTo(1);
                assertThat(slot.snapshot().path("steps")).isEqualTo(action.at("/candidate/steps"));
            });
        });
        assertThat(reply.trace().disposition()).isEqualTo("PASSED");
        verify(events).stage(argThat(stage -> stage.stage() == FINALIZING && stage.round() == 2));
        verify(model, times(2)).stream(any(Prompt.class));
        verifyNoInteractions(writer);
    }

    @Test
    void clientDisconnectDuringPendingExplanationPropagates() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(proposal()), Flux.just(streamText("预览")));
        var events = mock(StreamEvents.class);
        var disconnected = new UncheckedIOException(new IOException("client disconnected"));
        doThrow(disconnected).when(events).delta("预览");

        assertThatThrownBy(() -> candidateAgent().chatStream(new FocusBuddyChatRequest("plan"), events)).isSameAs(disconnected);
        verify(events, never()).done(any());
    }

    @Test
    void finalExplanationAtRoundLimitPreservesEarlierToolResultsAndCannotRepair() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(requested(1, "get_task_status")),
                Flux.just(requested(1, "create_micro_task")), Flux.just(frame("{\"reply\":\"预览\"}", "stop")));
        var events = mock(StreamEvents.class);

        var reply = guardedAgent(REPAIR_ENABLED).chatStream(new FocusBuddyChatRequest("plan"), events);

        assertStages(events, tuple(THINKING, 1, null), tuple(TOOL_CALLING, 1, null), tuple(THINKING, 2, null),
                tuple(TOOL_CALLING, 2, null), tuple(THINKING, 3, null), tuple(OUTPUT_VALIDATING, 3, null),
                tuple(FINALIZING, 3, null));
        assertThat(reply.toolResults()).extracting(result -> result.result().path("code").asText())
                .containsExactly("OK", "PENDING_CONFIRMATION");
        assertThat(reply.reply()).isEqualTo("候选任务尚未保存，请核对并通过任务确认接口明确保存。");
        assertThat(reply.trace().repairAttempts()).isZero();
        verify(events).done(reply);
        verify(model, times(3)).stream(any(Prompt.class));
    }

    @Test
    void fencedStreamReportsCleanupAndFinalizesWithoutRepair() {
        String fenced = "```json\n" + AgentContextFixtures.output("cleaned reply") + "\n```";
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(frame(fenced, "stop")));
        var events = mock(StreamEvents.class);

        var reply = guardedAgent(new OutputGuardPolicy(true, 0)).chatStream(new FocusBuddyChatRequest("start"), events);

        assertStages(events, tuple(THINKING, 1, null), tuple(OUTPUT_VALIDATING, 1, null),
                tuple(OUTPUT_VALIDATING, 1, "CLEANED_FENCE"), tuple(FINALIZING, 1, null));
        assertThat(reply.reply()).isEqualTo("cleaned reply");
        verify(model).stream(any(Prompt.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"get_task_status", "create_micro_task"})
    void streamRepairsSchemaInThirdRoundAfterToolExecution(String tool) {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(requested(1, tool)),
                Flux.just(frame("{\"reply\":\"invalid summary\"}", "stop")), Flux.just(streamText("repaired summary")));
        var events = mock(StreamEvents.class);

        var reply = guardedAgent(REPAIR_ENABLED).chatStream(new FocusBuddyChatRequest("status"), events);

        assertStages(events, tuple(THINKING, 1, null), tuple(TOOL_CALLING, 1, null),
                tuple(THINKING, 2, null), tuple(OUTPUT_VALIDATING, 2, null),
                tuple(OUTPUT_REPAIRING, 3, "REPAIR_INVALID_SCHEMA"), tuple(OUTPUT_VALIDATING, 3, null),
                tuple(FINALIZING, 3, null));
        assertThat(reply.reply()).isEqualTo("repaired summary");
        assertThat(reply.toolResults()).singleElement().extracting(FocusBuddyAgent.ToolResult::toolName).isEqualTo(tool);
        assertThat(toolExecutions).hasValue(1);
        verify(events, never()).delta("repaired summary");
    }

    @Test
    void invalidStreamEvidenceStopsAtValidationEvenWithRepairEnabled() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(frame(EVIDENCE_OUTPUT, "stop")));
        var events = mock(StreamEvents.class);

        assertAgentFailure(() -> guardedAgent(REPAIR_ENABLED).chatStream(new FocusBuddyChatRequest("start"), events),
                INVALID_EVIDENCE);

        assertStages(events, tuple(THINKING, 1, null), tuple(OUTPUT_VALIDATING, 1, null));
        verify(events, never()).done(any());
        verify(model).stream(any(Prompt.class));
    }

    @Test
    void stageEventAcceptsOnlyControlledCodesAndValidBoundaries() {
        assertThat(new StageEvent(THINKING, 1, null, 0).code()).isNull();
        for (String code : List.of("CLEANED_FENCE", "REPAIR_INVALID_JSON", "REPAIR_INVALID_SCHEMA",
                "EVIDENCE_VERIFIED", "PARTIAL_RESULT")) {
            assertThat(new StageEvent(FINALIZING, 1, code, 0).code()).isEqualTo(code);
        }
        for (String code : List.of("synthetic-private text", "UNKNOWN_CODE", "")) {
            assertThatIllegalArgumentException().isThrownBy(() -> new StageEvent(THINKING, 1, code, 0))
                    .withMessage("Unsupported stage code");
        }
        assertThatIllegalArgumentException().isThrownBy(() -> new StageEvent(THINKING, 0, null, 0))
                .withMessage("round must be positive");
        assertThatIllegalArgumentException().isThrownBy(() -> new StageEvent(THINKING, -1, null, 0))
                .withMessage("round must be positive");
        assertThatIllegalArgumentException().isThrownBy(() -> new StageEvent(THINKING, 1, null, -1))
                .withMessage("elapsedMs must be non-negative");
        assertThatNullPointerException().isThrownBy(() -> new StageEvent(null, 1, null, 0))
                .withMessage("stage is required");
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

    @Test
    void synchronousReplyRecordsTraceWithoutTtftOrUnreportedUsage() {
        when(model.call(any(Prompt.class))).thenReturn(text("reply"));

        var trace = agent().chat("start").trace();

        assertThat(trace).isNotNull();
        assertThat(trace.totalMs()).isNotNegative();
        assertThat(trace).isEqualTo(new TraceSummary(trace.totalMs(), null, 1, 0, 0, false,
                "PASSED", null, null, null));
    }

    @Test
    void firstStreamingRoundRecordsTtftWhenItEmitsVisibleText() {
        when(model.stream(any(Prompt.class))).thenReturn(
                sentStream(UUID.randomUUID(), mock(Permit.class), Flux.just(streamText("visible reply"))));
        var events = mock(StreamEvents.class);

        var trace = agent().chatStream(new FocusBuddyChatRequest("start"), events).trace();

        verify(events).delta("visible reply");
        assertThat(trace.firstRoundModelTtftMs()).isNotNull().isNotNegative();
        assertThat(trace.modelRounds()).isEqualTo(1);
    }

    @Test
    void visibleSecondRoundDoesNotBackfillTtftAfterAToolOnlyFirstRound() {
        var permit = mock(Permit.class);
        when(model.stream(any(Prompt.class))).thenReturn(
                sentStream(UUID.randomUUID(), permit, Flux.just(requested(1, "get_task_status"))),
                sentStream(UUID.randomUUID(), permit, Flux.just(streamText("visible reply"))));
        var events = mock(StreamEvents.class);

        var trace = agent().chatStream(new FocusBuddyChatRequest("start"), events).trace();

        verify(events).delta("visible reply");
        assertThat(trace.firstRoundModelTtftMs()).isNull();
        assertThat(trace.modelRounds()).isEqualTo(2);
        assertThat(trace.toolCalls()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aggregatesUsageOnlyWhenAllEffectiveRoundsReportIt(boolean toolRoundReportsUsage) {
        var toolRound = requested(1, "get_task_status");
        when(model.call(any(Prompt.class))).thenReturn(
                toolRoundReportsUsage ? withUsage(toolRound, new DefaultUsage(2, 3, 5)) : toolRound,
                withUsage(text("reply"), new DefaultUsage(11, 7, 18)));

        var trace = agent().chat("start").trace();

        assertThat(trace.modelRounds()).isEqualTo(2);
        assertThat(trace.promptTokens()).isEqualTo(toolRoundReportsUsage ? Long.valueOf(13) : null);
        assertThat(trace.completionTokens()).isEqualTo(toolRoundReportsUsage ? Long.valueOf(10) : null);
        assertThat(trace.totalTokens()).isEqualTo(toolRoundReportsUsage ? Long.valueOf(23) : null);
    }

    @Test
    void preservesReportedInputAndOutputWhenTotalUsageIsMissing() {
        var usage = mock(Usage.class);
        when(usage.getPromptTokens()).thenReturn(2);
        when(usage.getCompletionTokens()).thenReturn(3);
        when(usage.getTotalTokens()).thenReturn(null);
        when(model.call(any(Prompt.class))).thenReturn(withUsage(text("reply"), usage));

        var trace = agent().chat("start").trace();

        assertThat(trace.promptTokens()).isEqualTo(2L);
        assertThat(trace.completionTokens()).isEqualTo(3L);
        assertThat(trace.totalTokens()).isNull();
    }

    @Test
    void replyJsonReadsLegacyPayloadAndRoundTripsTrace() throws Exception {
        var json = new ObjectMapper();
        var legacy = json.readTree("""
                {"reply":"Legacy reply","toolResults":[],"conversationId":"322e199a-49a9-4ae3-ae72-de518913bcc0",
                 "evidence_record_ids":[],"evidence_status":"GENERAL_ADVICE","evidence_records":[]}
                """);
        var old = json.treeToValue(legacy, FocusBuddyAgent.Reply.class);
        assertThat(old.trace()).isNull();
        assertThat(json.readTree(json.writeValueAsBytes(old))).isEqualTo(legacy);

        var trace = new TraceSummary(17, null, 1, 0, 0, false, "PASSED", 2L, 3L, 5L);
        var reply = new FocusBuddyAgent.Reply(old.reply(), old.toolResults(), old.conversationId(),
                old.evidenceRecordIds(), old.evidenceStatus(), old.evidenceRecords(), trace);
        var encoded = json.writeValueAsBytes(reply);
        assertThat(json.readTree(encoded).path("trace").size()).isEqualTo(10);
        assertThat(json.readValue(encoded, FocusBuddyAgent.Reply.class)).isEqualTo(reply);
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

    @ParameterizedTest
    @ValueSource(strings = {"{", "```json\n{\"reply\":\"fenced\",\"evidence_record_ids\":[],\"evidence_claims\":[]}\n```"})
    void disabledOutputGuardRejectsBrokenOrFencedJsonWithoutRepair(String raw, CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(frame(raw, "stop"));

        assertAgentFailure(() -> guardedAgent(OutputGuardPolicy.disabled()).chat("start"), INVALID_MODEL_OUTPUT);

        verify(model).call(any(Prompt.class));
        assertGuardLog(logs, 1, 0, false, AgentOutputGuard.Violation.INVALID_JSON, false, AgentOutputGuard.Disposition.REJECTED);
    }

    @Test
    void enabledFenceCleaningPassesWithoutAnotherModelCall(CapturedOutput logs) {
        var fenced = "```json\n" + AgentContextFixtures.output("cleaned reply") + "\n```";
        when(model.call(any(Prompt.class))).thenReturn(frame(fenced, "stop"));

        var reply = guardedAgent(new OutputGuardPolicy(true, 0)).chat("start");
        assertThat(reply.reply()).isEqualTo("cleaned reply");
        assertThat(reply.trace().formatCleaned()).isTrue();
        assertThat(reply.trace().repairAttempts()).isZero();
        assertThat(reply.trace().disposition()).isEqualTo("CLEANED_PASSED");

        verify(model).call(any(Prompt.class));
        assertGuardLog(logs, 1, 0, true, AgentOutputGuard.Violation.NONE, true, AgentOutputGuard.Disposition.CLEANED_PASSED);
    }

    @Test
    void repairsFirstRoundJsonInSecondRoundAndClearsTheRequestException(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(frame("{", "stop"), text("repaired reply"));

        assertThat(guardedAgent(REPAIR_ENABLED).chat("start").reply()).isEqualTo("repaired reply");

        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertRepairPrompt(prompts.getValue(), "JSON 解析");
        assertGuardLog(logs, 1, 0, false, AgentOutputGuard.Violation.INVALID_JSON, false, AgentOutputGuard.Disposition.REJECTED);
        assertGuardLog(logs, 2, 1, true, AgentOutputGuard.Violation.NONE, false, AgentOutputGuard.Disposition.REPAIRED_PASSED);
        assertThat(logs.getAll()).containsPattern("event=focusbuddy_agent_request .*status=REPLIED .*exceptionType=unavailable");
    }

    @Test
    void repairsSecondRoundSchemaAfterToolAndKeepsPrivateTextOutOfLogs(CapturedOutput logs) {
        String userInput = "synthetic-private-user-1b";
        String brokenOutput = "synthetic-private-invalid-1b";
        String repairedReply = "synthetic-private-repaired-1b";
        String toolArgument = "synthetic-private-argument-1b";
        when(model.call(any(Prompt.class))).thenReturn(
                requested(call("lookup", "get_task_status", "{\"taskId\":41,\"extra\":\"" + toolArgument + "\"}")),
                frame("{\"reply\":\"" + brokenOutput + "\"}", "stop"), text(repairedReply));

        var reply = guardedAgent(REPAIR_ENABLED).chat(userInput);

        assertThat(reply.reply()).isEqualTo(repairedReply);
        assertThat(reply.toolResults()).hasSize(1);
        assertThat(toolExecutions).hasValue(1);
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).call(prompts.capture());
        assertThat(prompts.getAllValues().get(1).getInstructions().getLast()).isInstanceOf(ToolResponseMessage.class);
        assertRepairPrompt(prompts.getValue(), "JSON 结构校验");
        assertThat(prompts.getValue().getInstructions()).anyMatch(ToolResponseMessage.class::isInstance);
        assertThat(prompts.getValue().getContents()).doesNotContain(brokenOutput);
        assertGuardLog(logs, 2, 0, false, AgentOutputGuard.Violation.INVALID_SCHEMA, false, AgentOutputGuard.Disposition.REJECTED);
        assertGuardLog(logs, 3, 1, true, AgentOutputGuard.Violation.NONE, false, AgentOutputGuard.Disposition.REPAIRED_PASSED);
        assertThat(logs.getAll()).doesNotContain(userInput, brokenOutput, repairedReply, toolArgument);
    }

    @Test
    void thirdRoundFormatErrorCannotTriggerAFourthCall(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(requested(1, "get_task_status"),
                requested(1, "get_task_status"), frame("{", "stop"));

        assertAgentFailure(() -> guardedAgent(REPAIR_ENABLED).chat("status 41"), INVALID_MODEL_OUTPUT);

        verify(model, times(3)).call(any(Prompt.class));
        assertThat(toolExecutions).hasValue(2);
        assertGuardLog(logs, 3, 0, false, AgentOutputGuard.Violation.INVALID_JSON, false, AgentOutputGuard.Disposition.REJECTED);
        assertThat(logs.getAll()).doesNotContain("repairAttempt=1");
    }

    @Test
    void failedRepairCannotUseTheRemainingRound(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(frame("{", "stop"));

        assertAgentFailure(() -> guardedAgent(REPAIR_ENABLED).chat("start"), INVALID_MODEL_OUTPUT);

        verify(model, times(2)).call(any(Prompt.class));
        assertGuardLog(logs, 2, 1, false, AgentOutputGuard.Violation.INVALID_JSON, false, AgentOutputGuard.Disposition.REJECTED);
    }

    @Test
    void repairRoundRejectsToolCallsBeforeExecutionEvenWithBudgetLeft(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(frame("{", "stop"), requested(1, "get_task_status"));

        assertAgentFailure(() -> guardedAgent(REPAIR_ENABLED).chat("start"), AGENT_LIMIT_REACHED);

        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertRepairPrompt(prompts.getValue(), "JSON 解析");
        assertThat(toolExecutions).hasValue(0);
        assertThat(logs.getAll()).containsPattern("round=2 .*status=TOOL_ROUND_CLOSED .*executed=false");
    }

    @Test
    void streamingJobRepairKeepsSendFenceUsageAndHeartbeatWithoutPreview(CapturedOutput logs) {
        var events = mock(FocusBuddyAgent.StreamEvents.class);
        var release = Sinks.<ChatResponse>one();
        var repairWaiting = new AtomicBoolean();
        String prefix = "{\"reply\":\"repaired";
        String suffix = " reply\",\"evidence_record_ids\":[],\"evidence_claims\":[]}";
        doAnswer(invocation -> {
            if (repairWaiting.get()) release.tryEmitValue(frame(suffix, "stop"));
            return null;
        }).when(events).heartbeat();
        var firstAttempt = UUID.randomUUID();
        var secondAttempt = UUID.randomUUID();
        var permit = mock(Permit.class);
        var rejected = withUsage(frame("{", "stop"), new DefaultUsage(2, 3, 5));
        var usage = new ChatResponse(List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(20, 8, 28)).build());
        when(model.stream(any(Prompt.class))).thenReturn(
                sentStream(firstAttempt, permit, Flux.just(rejected)),
                sentStream(secondAttempt, permit, Flux.just(frame(prefix, ""))
                        .concatWith(release.asMono().doOnSubscribe(subscription -> repairWaiting.set(true)))
                        .concatWithValues(usage)));
        var sends = new ArrayList<UUID>();
        var summaries = new ArrayList<ModelCallLog.CallSummary>();
        var hooks = new FocusBuddyAgent.JobHooks(UUID.randomUUID(), attempt -> {
            sends.add(attempt);
            return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        }, summaries::add, ignored -> {}, ignored -> {}, Map.of(), ignored -> {});

        var reply = guardedAgent(REPAIR_ENABLED).executeJob(new FocusBuddyChatRequest("start"), events, hooks);

        assertThat(reply.reply()).isEqualTo("repaired reply");
        assertThat(reply.trace()).isEqualTo(new TraceSummary(reply.trace().totalMs(), null, 2, 0, 1, false,
                "REPAIRED_PASSED", 22L, 11L, 33L));
        assertStages(events, tuple(THINKING, 1, null), tuple(OUTPUT_VALIDATING, 1, null),
                tuple(OUTPUT_REPAIRING, 2, "REPAIR_INVALID_JSON"), tuple(OUTPUT_VALIDATING, 2, null),
                tuple(FINALIZING, 2, null));
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(prompts.capture());
        verify(model, never()).call(any(Prompt.class));
        assertRepairPrompt(prompts.getValue(), "JSON 解析");
        assertThat(sends).containsExactly(firstAttempt, secondAttempt);
        verify(permit, times(2)).startSending();
        assertThat(summaries).extracting(ModelCallLog.CallSummary::round).containsExactly(1, 2);
        assertThat(summaries.getLast().totalTokens()).isEqualTo(28);
        verify(events, atLeastOnce()).heartbeat();
        verify(events, never()).delta(any());
        verify(events, never()).done(any());
        assertThat(logs.getAll()).containsPattern("event=focusbuddy_model_call entryPoint=chat_stream requestId=" + hooks.jobId()
                + " round=2 .*finishReason=stop outputChars=" + (prefix.length() + suffix.length())
                + " .*totalTokens=28 .*mode=STREAM .*sentRequests=1 .*ttftMs=unavailable");
    }

    private static Flux<ChatResponse> sentStream(UUID attemptId, Permit permit, Flux<ChatResponse> frames) {
        return Flux.deferContextual(context -> {
            var callLog = context.<ModelCallLog>get(ModelCallLog.class);
            int logicalAttempt = callLog.beginLogicalAttempt(attemptId);
            callLog.fenceSend(attemptId);
            var attempt = callLog.beginHttpAttempt(logicalAttempt, attemptId, null);
            assertThat(attempt.startWriting(permit)).isTrue();
            attempt.sent();
            attempt.response(200);
            return frames.doOnComplete(attempt::responseFinished);
        });
    }

    @Test
    void streamingRepairDeliversOnlyServerRenderedVerifiedEvidence(CapturedOutput logs) {
        var storage = mock(TaskEventRepository.class);
        when(storage.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(STUDY_FACT));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(frame("{", "stop")),
                Flux.just(frame(EVIDENCE_OUTPUT, "stop")));
        var events = mock(FocusBuddyAgent.StreamEvents.class);

        var reply = repairAgentWithStudyEvidence(storage, UserStatus.ACTIVE).chatStream(STUDY_REQUEST, events);

        assertThat(reply.reply()).isEqualTo("事件 #81（任务 #41）：用户当时自述未启动。");
        assertThat(reply.evidenceStatus()).isEqualTo(FocusBuddyAgent.EvidenceStatus.VERIFIED_REFERENCES);
        assertThat(reply.evidenceRecords()).containsExactly(RecentTaskRecordsTool.Evidence.from(STUDY_FACT));
        verify(storage).findFeedbackEvidence(7, 81);
        verify(model, times(2)).stream(any(Prompt.class));
        verify(model, never()).call(any(Prompt.class));
        verify(events, never()).delta(any());
        verify(events).done(reply);
        assertThat(logs.getAll()).contains("replySource=VERIFIED_FACTS");
    }

    @Test
    void unsuppliedEvidenceIsNeverRepaired(CapturedOutput logs) {
        when(model.call(any(Prompt.class))).thenReturn(frame(EVIDENCE_OUTPUT, "stop"));

        assertAgentFailure(() -> guardedAgent(REPAIR_ENABLED).chat("start"), INVALID_EVIDENCE);

        verify(model).call(any(Prompt.class));
        assertGuardLog(logs, 1, 0, false, AgentOutputGuard.Violation.INVALID_EVIDENCE, false, AgentOutputGuard.Disposition.REJECTED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disabledUserDuringEvidenceValidationIsForbiddenWithoutRepair(boolean afterCandidate, CapturedOutput logs) {
        var storage = mock(TaskEventRepository.class);
        var output = frame(EVIDENCE_OUTPUT, "stop");
        if (afterCandidate) {
            when(model.call(any(Prompt.class))).thenReturn(proposal(), output);
        } else {
            when(model.call(any(Prompt.class))).thenReturn(output);
        }
        var agent = repairAgentWithStudyEvidence(storage, UserStatus.DISABLED);

        assertThatThrownBy(() -> agent.chat(STUDY_REQUEST)).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode().value()).isEqualTo(403));

        int validationRound = afterCandidate ? 2 : 1;
        verify(model, times(validationRound)).call(any(Prompt.class));
        verifyNoInteractions(storage);
        assertGuardLog(logs, validationRound, 0, false, AgentOutputGuard.Violation.FORBIDDEN, false, AgentOutputGuard.Disposition.REJECTED);
        assertThat(logs.getAll()).containsPattern("event=focusbuddy_agent_request .*status=FORBIDDEN phase=EVIDENCE_VALIDATION");
    }

    @Test
    void evidenceStorageFailureIsNeverRepaired(CapturedOutput logs) {
        var storage = mock(TaskEventRepository.class);
        when(storage.findFeedbackEvidence(7, 81)).thenThrow(new DataAccessResourceFailureException("synthetic-private-storage-1b"));
        when(model.call(any(Prompt.class))).thenReturn(frame(EVIDENCE_OUTPUT, "stop"));
        var agent = repairAgentWithStudyEvidence(storage, UserStatus.ACTIVE);

        assertAgentFailure(() -> agent.chat(STUDY_REQUEST), EVIDENCE_UNAVAILABLE);

        verify(model).call(any(Prompt.class));
        verify(storage).findFeedbackEvidence(7, 81);
        assertGuardLog(logs, 1, 0, false, AgentOutputGuard.Violation.EVIDENCE_UNAVAILABLE, false, AgentOutputGuard.Disposition.REJECTED);
        assertThat(logs.getAll()).doesNotContain("synthetic-private-storage-1b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void summaryRepairNeverRepeatsAConfirmedWrite(boolean repairPasses, CapturedOutput logs) {
        var user = new AppUser(7, "fixture", UserStatus.ACTIVE);
        var command = new TaskCreateRequest("Read notes", "study", List.of("Open notes", "Read first page"))
                .command(UUID.randomUUID());
        var confirmation = TaskCreationConfirmation.afterExplicitUserConfirmation(() -> user, command);
        var writer = mock(CreateMicroTaskTool.ConfirmedWriter.class);
        when(writer.save(confirmation)).thenReturn(new CreateMicroTaskTool.Result("SAVED", "Saved", null,
                new CreateMicroTaskTool.SavedTask(41, TaskStatus.TODO, 2)));
        var callbacks = tools(() -> "{}");
        callbacks[1] = new CreateMicroTaskTool(() -> user, new ObjectMapper());
        when(model.call(any(Prompt.class))).thenReturn(requested(call("save", "create_micro_task",
                        "{\"title\":\"Read notes\",\"category\":\"study\",\"steps\":[\"Open notes\",\"Read first page\"]}")),
                frame("{", "stop"), repairPasses ? text("The task was saved.") : frame("{", "stop"));
        var rounds = new ArrayList<Integer>();
        var hooks = new FocusBuddyAgent.JobHooks(UUID.randomUUID(), ignored -> Long.MAX_VALUE, summary -> rounds.add(summary.round()),
                ignored -> {}, ignored -> {}, Map.of(TaskCreationConfirmation.CONTEXT_KEY, confirmation,
                CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY, writer), ignored -> {});
        var agent = guardedAgent(REPAIR_ENABLED, callbacks, mock(TaskHistoryService.class), AgentContextFixtures.validator());
        var request = new FocusBuddyChatRequest("save this confirmed task");

        if (repairPasses) {
            var reply = agent.executeJob(request, null, hooks);
            assertThat(reply.reply()).isEqualTo("The task was saved.");
            assertThat(reply.toolResults()).singleElement().satisfies(result -> {
                assertThat(result.toolName()).isEqualTo("create_micro_task");
                assertThat(result.result().path("code").asText()).isEqualTo("SAVED");
                assertThat(result.result().path("task").path("id").asLong()).isEqualTo(41);
            });
            assertGuardLog(logs, 3, 1, true, AgentOutputGuard.Violation.NONE, false, AgentOutputGuard.Disposition.REPAIRED_PASSED);
        } else {
            // The job service uses this error and the saved checkpoint to return PARTIALLY_SUCCEEDED.
            assertAgentFailure(() -> agent.executeJob(request, null, hooks), INVALID_MODEL_OUTPUT);
            assertGuardLog(logs, 3, 1, false, AgentOutputGuard.Violation.INVALID_JSON, false, AgentOutputGuard.Disposition.REJECTED);
        }

        verify(writer).save(confirmation);
        verifyNoMoreInteractions(writer);
        verify(model, times(3)).call(any(Prompt.class));
        assertThat(rounds).containsExactly(1, 2, 3);
    }

    @ParameterizedTest
    @EnumSource(value = FocusBuddyAgentException.Reason.class,
            names = {"GLOBAL_RATE_LIMITED", "MODEL_DISCONNECTED", "INVALID_MODEL_OUTPUT"})
    void recordsTraceWhenSummaryFailsAfterAConfirmedWrite(FocusBuddyAgentException.Reason failure) {
        var user = new AppUser(7, "fixture", UserStatus.ACTIVE);
        var command = new TaskCreateRequest("Read notes", "study", List.of("Open notes", "Read first page"))
                .command(UUID.randomUUID());
        var confirmation = TaskCreationConfirmation.afterExplicitUserConfirmation(() -> user, command);
        var writer = mock(CreateMicroTaskTool.ConfirmedWriter.class);
        when(writer.save(confirmation)).thenReturn(new CreateMicroTaskTool.Result("SAVED", "Saved", null,
                new CreateMicroTaskTool.SavedTask(41, TaskStatus.TODO, 2)));
        var callbacks = tools(() -> "{}");
        callbacks[1] = new CreateMicroTaskTool(() -> user, new ObjectMapper());
        var permit = mock(Permit.class);
        var toolRound = withUsage(requested(call("save", "create_micro_task",
                "{\"title\":\"Read notes\",\"category\":\"study\",\"steps\":[\"Open notes\",\"Read first page\"]}")),
                new DefaultUsage(2, 3, 5));
        var secondAttempt = UUID.randomUUID();
        Flux<ChatResponse> failedSummary = switch (failure) {
            case GLOBAL_RATE_LIMITED -> sentStream(secondAttempt, permit, Flux.empty());
            case MODEL_DISCONNECTED -> sentStream(secondAttempt, permit, Flux.error(PrematureCloseException.TEST_EXCEPTION));
            case INVALID_MODEL_OUTPUT -> sentStream(secondAttempt, permit,
                    Flux.just(withUsage(frame("{", "stop"), new DefaultUsage(7, 4, 11))));
            default -> throw new AssertionError(failure);
        };
        when(model.stream(any(Prompt.class))).thenReturn(
                sentStream(UUID.randomUUID(), permit, Flux.just(toolRound)), failedSummary);
        var rounds = new ArrayList<ModelCallLog.CallSummary>();
        var recorded = new ArrayList<TraceSummary>();
        var hooks = new FocusBuddyAgent.JobHooks(UUID.randomUUID(), attempt -> {
            if (failure == GLOBAL_RATE_LIMITED && attempt.equals(secondAttempt)) {
                throw new Denied(GlobalModelRateLimiter.Reason.GLOBAL_RATE_LIMITED);
            }
            return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        }, rounds::add, ignored -> {}, ignored -> {}, Map.of(TaskCreationConfirmation.CONTEXT_KEY, confirmation,
                CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY, writer), ignored -> {}, recorded::add);
        var agent = guardedAgent(OutputGuardPolicy.disabled(), callbacks, mock(TaskHistoryService.class),
                AgentContextFixtures.validator());
        var request = new FocusBuddyChatRequest("save this confirmed task");

        assertAgentFailure(() -> agent.executeJob(request, mock(StreamEvents.class), hooks), failure);

        verify(writer).save(confirmation);
        assertThat(rounds).extracting(ModelCallLog.CallSummary::providerOutcome)
                .containsExactly(ModelCallLog.ProviderOutcome.RESPONSE_OBSERVED, switch (failure) {
                    case GLOBAL_RATE_LIMITED -> ModelCallLog.ProviderOutcome.NOT_SENT;
                    case MODEL_DISCONNECTED -> ModelCallLog.ProviderOutcome.UNKNOWN;
                    default -> ModelCallLog.ProviderOutcome.RESPONSE_OBSERVED;
                });
        assertThat(recorded).singleElement().satisfies(trace -> {
            var expected = switch (failure) {
                case GLOBAL_RATE_LIMITED -> new TraceSummary(trace.totalMs(), null, 2, 1, 0, false,
                        "REJECTED", 2L, 3L, 5L);
                case MODEL_DISCONNECTED -> new TraceSummary(trace.totalMs(), null, 2, 1, 0, false,
                        "REJECTED", null, null, null);
                default -> new TraceSummary(trace.totalMs(), null, 2, 1, 0, false,
                        "REJECTED", 9L, 7L, 16L);
            };
            assertThat(trace).isEqualTo(expected);
        });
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
        callbacks[1] = new CreateMicroTaskTool(() -> new AppUser(7, "fixture", UserStatus.ACTIVE), new ObjectMapper());
        when(model.call(any(Prompt.class))).thenReturn(requested(
                call("proposal-a", "create_micro_task", "{\"title\":\"Plan\",\"steps\":[\"Open\",\"Read\"],\"stepEstimatedMinutes\":[2,5]}"),
                call("proposal-b", "create_micro_task", "{\"steps\":[\"Open\",\"Read\"],\"title\":\" Plan \",\"category\":\"general\",\"stepEstimatedMinutes\":[2,5]}")),
                text("先浏览资料，准备好再确认保存。"));

        var result = agent(Duration.ofSeconds(3), callbacks).chat("plan this");
        assertThat(result.toolResults()).hasSize(1);
        assertThat(result.reply()).isEqualTo("先浏览资料，准备好再确认保存。");
        assertThat(result.toolResults().getFirst().result().path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
        verifyNoInteractions(tasks);
        verify(model, times(2)).call(any(Prompt.class));
        assertThat(logs.getAll()).containsPattern("toolCallIndex=2 .*executed=false .*sameBatchRepeat=true reused=true");
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 4})
    void returnsEveryDistinctMultiPathCandidateFromOneModelRound(int taskCount) {
        var callbacks = tools(() -> "{}");
        callbacks[1] = new CreateMicroTaskTool(() -> new AppUser(7, "fixture", UserStatus.ACTIVE), new ObjectMapper());
        var calls = new ArrayList<AssistantMessage.ToolCall>();
        for (int i = 1; i <= taskCount; i++) {
            calls.add(call("proposal-" + i, "create_micro_task", """
                    {"title":"Plan","steps":["Open","Read"],"stepEstimatedMinutes":[2,5],"paths":[
                      {"label":"Read first","approach":"Review the source.","steps":["Open","Read"],"stepEstimatedMinutes":[2,5]},
                      {"label":"Action first","approach":"Start from a concrete action.","steps":["Try option %d","Record the result"],"stepEstimatedMinutes":[2,4]}
                    ]}
                    """.formatted(i)));
        }
        when(model.call(any(Prompt.class))).thenReturn(requested(calls), frame("{}", "stop"));

        var result = agent(Duration.ofSeconds(3), callbacks).chat("Break down my independent tasks");
        assertThat(result.reply()).isEqualTo("候选任务尚未保存（共 " + taskCount + " 个大任务），请在下方勾选要保存的任务填入右侧并明确保存。");
        assertThat(result.toolResults()).hasSize(taskCount);
        var requestIds = new ArrayList<String>();
        for (int i = 0; i < taskCount; i++) {
            var tool = result.toolResults().get(i);
            assertThat(tool.toolName()).isEqualTo("create_micro_task");
            assertThat(tool.result().path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            var action = tool.result().path("pendingAction");
            assertThat(action.path("candidate").path("title").asText()).isEqualTo("Plan");
            assertThat(action.path("paths")).hasSize(2);
            assertThat(action.path("paths").get(1).path("steps").get(0).asText()).isEqualTo("Try option " + (i + 1));
            requestIds.add(action.path("requestId").asText());
        }
        assertThat(requestIds).doesNotHaveDuplicates();
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void reportsAllPathsForASinglePendingCandidate() {
        var callbacks = tools(() -> "{}");
        callbacks[1] = new CreateMicroTaskTool(() -> new AppUser(7, "fixture", UserStatus.ACTIVE), new ObjectMapper());
        when(model.call(any(Prompt.class))).thenReturn(requested(call("proposal", "create_micro_task", """
                {"title":"Paper talk","steps":["Open the paper","Note the main claim"],"stepEstimatedMinutes":[2,5],"paths":[
                  {"label":"Read first","approach":"Start with the paper.","steps":["Open the paper","Note the main claim"],"stepEstimatedMinutes":[2,5]},
                  {"label":"Outline first","approach":"Start with the structure.","steps":["List three sections","Write a heading"],"stepEstimatedMinutes":[2,4]},
                  {"label":"Rehearse first","approach":"Start by speaking.","steps":["Record a summary","Review the recording"],"stepEstimatedMinutes":[3,5]}
                ]}
                """)), (ChatResponse) null);

        var result = agent(Duration.ofSeconds(3), callbacks).chat("准备明天的论文分享");

        assertThat(result.reply()).isEqualTo("候选任务尚未保存（共 3 条完成路径），请在下方勾选需要的方案填入右侧并确认保存。");
        assertThat(result.toolResults()).hasSize(1);
        var pendingAction = result.toolResults().getFirst().result().path("pendingAction");
        assertThat(pendingAction.path("paths")).extracting(path -> path.path("label").asText())
                .containsExactly("Read first", "Outline first", "Rehearse first");
    }

    @Test
    void promptsModelToCallCreateMicroTaskForBreakdownGoals() {
        when(model.call(any(Prompt.class))).thenReturn(text("可以从一小步开始。"));

        agent().chat("我想写论文");

        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompts.capture());
        assertThat(prompts.getValue().getInstructions().getFirst().getText())
                .contains("想开始、规划或拆解的任务或目标", "必须直接调用 create_micro_task",
                        "不要只在 reply 中用纯文本列步骤或路径", "无需等用户说“保存”");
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
    void retriesInvalidCandidateToolCallAtMostOnceBeforeRecovering() {
        var callbacks = tools(() -> "{}");
        callbacks[1] = new CreateMicroTaskTool(() -> new AppUser(7, "fixture", UserStatus.ACTIVE), new ObjectMapper());
        var repairAgent = guardedAgent(REPAIR_ENABLED, callbacks, mock(TaskHistoryService.class), AgentContextFixtures.validator());
        when(model.call(any(Prompt.class))).thenReturn(
                requested(call("bad", "create_micro_task", "{\"title\":\"减少饮料\",\"steps\":[\"用 2 分钟写下饮料\",\"选无糖饮品\"],\"stepEstimatedMinutes\":[2,1]}")),
                requested(call("good", "create_micro_task", "{\"title\":\"减少含糖饮料\",\"steps\":[\"写下今天喝过的含糖饮料\",\"选一种无糖饮品替代\"],\"stepEstimatedMinutes\":[2,1]}")),
                text("先写下今天喝过的含糖饮料。"));

        var result = repairAgent.chat("少喝含糖饮料");
        assertThat(result.toolResults()).singleElement().satisfies(tool -> {
            assertThat(tool.result().path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(tool.result().at("/pendingAction/candidate/steps").get(0).asText()).isEqualTo("写下今天喝过的含糖饮料");
        });
        assertThat(result.trace().repairAttempts()).isEqualTo(1);
        verify(model, times(3)).call(any(Prompt.class));

        reset(model);
        configuredOptions();
        when(model.call(any(Prompt.class))).thenReturn(
                requested(call("bad1", "create_micro_task", "{\"title\":\"减少饮料\",\"steps\":[\"用 2 分钟写下饮料\",\"选无糖饮品\"],\"stepEstimatedMinutes\":[2,1]}")),
                requested(call("bad2", "create_micro_task", "{\"title\":\"减少饮料\",\"steps\":[\"再花 3 分钟写下饮料\",\"选无糖饮品\"],\"stepEstimatedMinutes\":[3,1]}")));
        var exhausted = repairAgent.chat("少喝含糖饮料");
        assertThat(exhausted.reply()).contains("工具未完成请求");
        assertThat(exhausted.toolResults()).singleElement().satisfies(tool ->
                assertThat(tool.result().path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verify(model, times(2)).call(any(Prompt.class));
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
