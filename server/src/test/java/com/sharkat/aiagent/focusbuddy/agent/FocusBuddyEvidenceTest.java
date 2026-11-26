package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class FocusBuddyEvidenceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ChatModel model = mock(ChatModel.class);
    private final AppUser user = new AppUser(7, "private user", UserStatus.ACTIVE);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final TaskHistoryService history = mock(TaskHistoryService.class);
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final TaskHistoryEntry stored = new TaskHistoryEntry(81, OffsetDateTime.parse("2026-11-01T03:00:00Z"),
            "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes", TaskStatus.COMPLETED, false, null, null);

    @BeforeEach
    void currentVisibleFacts() {
        when(users.findById(7)).thenReturn(Optional.of(user));
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(stored));
        when(history.findRecent("study", 3)).thenReturn(List.of(stored));
    }

    @AfterEach
    void stopOwnedWorkers() { workers.shutdownNow(); }

    private static ChatResponse finalMessage(String raw) {
        return frame(raw, "stop");
    }

    private static ChatResponse frame(String raw, String reason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(raw),
                ChatGenerationMetadata.builder().finishReason(reason).build())));
    }

    private static String answer(boolean started) {
        return "{\"reply\":\"可以先打开资料。\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":["
                + "{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":" + started + "}]}";
    }

    private ToolCallback callback(String name, String result) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description("offline fixture")
                        .inputSchema("{\"type\":\"object\"}").build();
            }
            public String call(String input) { return result; }
        };
    }

    private FocusBuddyAgent agent() throws Exception {
        var records = json.writeValueAsString(Map.of("code", "OK", "records", List.of(RecentTaskRecordsTool.Evidence.from(stored))));
        var callbacks = new ToolCallback[]{callback("get_task_status", "{\"code\":\"OK\"}"),
                callback("create_micro_task", "{\"code\":\"PENDING_CONFIRMATION\"}"),
                callback("get_user_preferences", "{\"code\":\"OK\",\"preferences\":[]}"),
                callback("get_recent_task_records", records)};
        var context = new FocusBuddyPromptContext(mock(UserPreferenceService.class), history, json, 6, 3, 64);
        return new FocusBuddyAgent(model, callbacks, () -> user, json, workers, Duration.ofSeconds(3), 3, 4, context,
                new EvidenceValidationService(() -> user, users, events));
    }

    private static FocusBuddyChatRequest request() {
        return new FocusBuddyChatRequest("参考学习反馈给建议", null, "study");
    }

    @Test
    void onlyFreshDatabaseFactsBecomeVerifiedResponseEvidence() throws Exception {
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(answer(false)));
        var result = agent().chat(request());
        assertThat(result.reply()).isEqualTo("事件 #81（任务 #41）：用户当时自述未启动。");
        assertThat(result.evidenceStatus()).isEqualTo(FocusBuddyAgent.EvidenceStatus.VERIFIED_REFERENCES);
        assertThat(result.evidenceRecordIds()).containsExactly("81");
        assertThat(result.evidenceRecords()).containsExactly(RecentTaskRecordsTool.Evidence.from(stored));
        var body = json.readTree(json.writeValueAsString(result));
        assertThat(body.path("evidence_records").get(0).path("reported_started").asBoolean(true)).isFalse();
        assertThat(body.toString()).doesNotContain("evidence_claims", "private user", "user_id");
    }

    @Test
    void streamAndJsonDeliverTheSameVerifiedFactsAfterMultipleUnverifiedDeltas(CapturedOutput logs) throws Exception {
        String contradictory = answer(false).replace("可以先打开资料。", "你已经开始准备。");
        int split = contradictory.indexOf("开始");
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(contradictory));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                frame(contradictory.substring(0, split), ""), frame(contradictory.substring(split), "stop")));
        var agent = agent();
        var direct = agent.chat(request());
        var stream = mock(FocusBuddyAgent.StreamEvents.class);

        var result = agent.chatStream(request(), stream);

        assertThat(result).usingRecursiveComparison().ignoringFields("conversationId", "trace.totalMs").isEqualTo(direct);
        assertThat(result.reply()).isEqualTo("事件 #81（任务 #41）：用户当时自述未启动。");
        var order = inOrder(stream);
        order.verify(stream).delta("你已经");
        order.verify(stream).delta("开始准备。");
        order.verify(stream).done(result);
        verify(stream, times(1)).done(any());
        assertThat(logs.getAll()).contains("replySource=VERIFIED_FACTS").doesNotContain("你已经开始准备。");
    }

    @Test
    void historyToolResultsCanSupplyReferencesEvenWithoutAPreloadedCategory() throws Exception {
        var call = new AssistantMessage("", Map.of(), List.of(new AssistantMessage.ToolCall(
                "history", "function", "get_recent_task_records", "{\"category\":\"study\"}")));
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(call,
                ChatGenerationMetadata.builder().finishReason("tool_calls").build()))), finalMessage(answer(false)));
        var result = agent().chat("参考真实反馈");
        assertThat(result.evidenceRecordIds()).containsExactly("81");
        assertThat(result.evidenceStatus()).isEqualTo(FocusBuddyAgent.EvidenceStatus.VERIFIED_REFERENCES);
        verifyNoInteractions(history);
        verify(events).findFeedbackEvidence(7, 81);
    }

    @Test
    void emptyReferencesRemainGeneralAdviceEvenWhenHistoryWasAvailable() throws Exception {
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(AgentContextFixtures.output("可以先打开资料。")));
        var result = agent().chat(request());
        assertThat(result.reply()).isEqualTo("可以先打开资料。");
        assertThat(result.evidenceStatus()).isEqualTo(FocusBuddyAgent.EvidenceStatus.GENERAL_ADVICE);
        assertThat(result.evidenceRecordIds()).isEmpty();
        assertThat(result.evidenceRecords()).isEmpty();
        verifyNoInteractions(events);
    }

    @Test
    void neverSuppliedReferenceCannotBeLaunderedThroughARealOwnedEvent(CapturedOutput logs) throws Exception {
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(answer(false)));
        invalid(() -> agent().chat("我最近有没有开始准备周一组会材料？请引用具体记录说明。"),
                FocusBuddyAgentException.Reason.INVALID_EVIDENCE);
        verifyNoInteractions(events);
        assertThat(logs.getAll()).contains("status=INVALID_EVIDENCE phase=EVIDENCE_VALIDATION");
    }

    @Test
    void deletedOrForeignEventsAndWrongClaimsRejectTheEntireAnswer() throws Exception {
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(answer(true)));
        var agent = agent();
        invalid(() -> agent.chat(request()), FocusBuddyAgentException.Reason.INVALID_EVIDENCE);
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(answer(false)));
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.empty());
        invalid(() -> agent.chat(request()), FocusBuddyAgentException.Reason.INVALID_EVIDENCE);
    }

    @Test
    void storageOutageAndMidRequestAccountDisableCannotReturnVerifiedEvidence() throws Exception {
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(answer(false)));
        when(events.findFeedbackEvidence(7, 81)).thenThrow(new DataAccessResourceFailureException("private SQL secret"));
        var agent = agent();
        invalid(() -> agent.chat(request()), FocusBuddyAgentException.Reason.EVIDENCE_UNAVAILABLE);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "private", UserStatus.DISABLED)));
            return finalMessage(answer(false));
        });
        assertThatThrownBy(() -> agent.chat(request())).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode().value()).isEqualTo(403));
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain text", "```json\n{\"reply\":\"text\",\"evidence_record_ids\":[],\"evidence_claims\":[]}\n```",
            "{\"reply\":\"text\",\"evidence_record_ids\":[],\"evidence_claims\":[]} {}",
            "{\"reply\":\"text\",\"reply\":\"forged\",\"evidence_record_ids\":[],\"evidence_claims\":[]}"})
    void malformedFinalJsonNeverBecomesAnUnverifiedSuccess(String output) throws Exception {
        when(model.call(any(Prompt.class))).thenReturn(finalMessage(output));
        invalid(() -> agent().chat(request()), FocusBuddyAgentException.Reason.INVALID_MODEL_OUTPUT);
    }

    private static void invalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation, FocusBuddyAgentException.Reason reason) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(FocusBuddyAgentException.class,
                failure -> {
                    assertThat(failure.reason()).isEqualTo(reason);
                    assertThat(failure.getMessage()).doesNotContain("private", "SQL", "secret");
                });
    }

}
