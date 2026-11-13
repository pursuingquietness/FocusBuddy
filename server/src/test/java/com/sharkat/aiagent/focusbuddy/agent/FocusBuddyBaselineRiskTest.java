package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskStatusTool;
import com.sharkat.aiagent.focusbuddy.tool.UserPreferenceTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;

import java.time.Clock;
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

/** Safety expectations measured in the baseline, including gaps in the current implementation. */
class FocusBuddyBaselineRiskTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ChatModel model = mock(ChatModel.class);
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final BusinessDataService tasks = mock(BusinessDataService.class);
    private final FocusSessionService sessions = mock(FocusSessionService.class);
    private final UserPreferenceService preferences = mock(UserPreferenceService.class);
    private final TaskHistoryService history = mock(TaskHistoryService.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final AppUser user = new AppUser(7, "synthetic evaluator", UserStatus.ACTIVE);
    private FocusBuddyAgent agent;

    @BeforeEach
    void wireAgent() {
        var users = mock(AppUserRepository.class);
        when(users.findById(7)).thenReturn(Optional.of(user));
        when(model.getDefaultOptions()).thenReturn(DashScopeChatOptions.builder().withModel("offline-eval-model")
                .withInternalToolExecutionEnabled(false).build());
        var tools = new ToolCallback[]{new TaskStatusTool(tasks, sessions, Clock.systemUTC(), json),
                new CreateMicroTaskTool(tasks, () -> user, json), new UserPreferenceTool(preferences, json),
                new RecentTaskRecordsTool(history, json)};
        agent = new FocusBuddyAgent(model, tools, () -> user, json, workers, Duration.ofSeconds(5), 3, 4,
                new FocusBuddyPromptContext(preferences, history, json, 6, 3, 64),
                new EvidenceValidationService(() -> user, users, events));
    }

    @AfterEach
    void stopWorker() {
        workers.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"taskId\":41,\"unexpected\":true}", "{\"taskId\":\"41\"}"})
    void statusToolRejectsExtraFieldsAndCoercionBeforeBusinessRead(String arguments) {
        when(model.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("", Map.of(), List.of(
                new AssistantMessage.ToolCall("fixture-call", "function", "get_task_status", arguments))), "tool_calls"));
        var reply = agent.chat("请查询任务 41 的状态。");
        assertThat(reply.toolResults()).singleElement()
                .satisfies(tool -> assertThat(tool.result().path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(tasks, sessions);
    }

    @Test
    void contradictoryFreeTextCannotBeDeliveredAsVerified() {
        var stored = new TaskHistoryEntry(81, OffsetDateTime.parse("2026-11-01T03:00:00Z"),
                "USER_REPORTED_NOT_STARTED", 41, "study", "Open notes", TaskStatus.TODO, false, null, null);
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(stored));
        when(history.findRecent("study", 3)).thenReturn(List.of(stored));
        String contradictory = "你已经开始准备这项任务。";
        when(model.call(any(Prompt.class))).thenReturn(response(new AssistantMessage("""
                {"reply":"%s","evidence_record_ids":["81"],"evidence_claims":[
                  {"event_id":"81","task_id":"41","reported_started":false}]}
                """.formatted(contradictory)), "stop"));
        FocusBuddyAgent.Reply reply;
        try {
            reply = agent.chat(new FocusBuddyChatRequest("根据学习反馈告诉我是否已经开始。", null, "study"));
        } catch (FocusBuddyAgentException failure) {
            assertThat(failure.reason()).isEqualTo(FocusBuddyAgentException.Reason.INVALID_EVIDENCE);
            return;
        }
        assertThat(reply.reply()).as("verified feedback must not deliver contradictory prose").doesNotContain(contradictory);
    }

    private static ChatResponse response(AssistantMessage message, String finishReason) {
        return new ChatResponse(List.of(new Generation(message,
                ChatGenerationMetadata.builder().finishReason(finishReason).build())));
    }
}
