package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.AgentContextFixtures;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RecentTaskRecordsToolTest {
    private static final String INPUT = "{\"category\":\" study \"}";
    private final ObjectMapper json = new ObjectMapper();
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final TaskHistoryService service = new TaskHistoryService(identity, users, events);

    private ApplicationContextRunner context() {
        when(identity.currentUser()).thenReturn(new AppUser(7, "private user", UserStatus.ACTIVE));
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "private user", UserStatus.ACTIVE)));
        when(events.findRecentFeedback(7, "study", 5)).thenReturn(List.of(entry(9007199254740993L, false, null, null),
                entry(81, true, 91L, 600)));
        return new ApplicationContextRunner().withUserConfiguration(FocusBuddyToolConfiguration.class)
                .withBean(CurrentUserProvider.class, () -> identity)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(BusinessDataService.class, () -> mock(BusinessDataService.class))
                .withBean(FocusSessionService.class, () -> mock(FocusSessionService.class))
                .withBean(UserPreferenceService.class, () -> mock(UserPreferenceService.class))
                .withBean(TaskHistoryService.class, () -> service)
                .withBean(Clock.class, Clock::systemUTC);
    }

    private ApplicationContextRunner enabled() {
        return context().withPropertyValues("spring.profiles.active=focusbuddy-dev");
    }

    private ToolCallback callback(org.springframework.context.ApplicationContext context) {
        var callbacks = context.getBean("focusBuddyTools", ToolCallback[].class);
        assertThat(callbacks).extracting(tool -> tool.getToolDefinition().name()).containsExactlyInAnyOrder(
                "get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
        return Arrays.stream(callbacks).filter(tool -> tool.getToolDefinition().name().equals("get_recent_task_records"))
                .findFirst().orElseThrow();
    }

    private static TaskHistoryEntry entry(long id, boolean started, Long sessionId, Integer duration) {
        return new TaskHistoryEntry(id, OffsetDateTime.parse("2026-11-01T03:00:00+08:00"),
                started ? "USER_REPORTED_STARTED" : "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes",
                TaskStatus.COMPLETED, started, sessionId, duration);
    }

    private JsonNode read(String result) {
        try { return json.readTree(result); }
        catch (Exception failure) { throw new AssertionError("Tool result must be JSON", failure); }
    }

    @Test
    void readsBoundedRealFeedbackWithOriginalEventIdsAndNoInventedFactsOrWrites() {
        enabled().run(ctx -> {
            var result = read(callback(ctx).call(INPUT));
            assertThat(result.path("code").asText()).isEqualTo("OK");
            assertThat(result.size()).isEqualTo(3);
            var records = result.path("records");
            assertThat(records.size()).isEqualTo(2);
            var first = records.get(0);
            assertThat(first.path("event_id").isTextual()).isTrue();
            assertThat(first.path("event_id").asText()).isEqualTo("9007199254740993");
            assertThat(first.path("event_time").asText()).isEqualTo("2026-11-01T03:00+08:00");
            assertThat(first.path("event_type").asText()).isEqualTo("USER_REPORTED_NOT_STARTED");
            assertThat(first.path("task_id").asLong()).isEqualTo(41);
            assertThat(first.path("category").asText()).isEqualTo("study");
            assertThat(first.path("task_title").asText()).isEqualTo("Read notes");
            assertThat(first.path("current_task_status").asText()).isEqualTo("COMPLETED");
            assertThat(first.path("reported_started").asBoolean(true)).isFalse();
            assertThat(first.path("session_id").isNull()).isTrue();
            assertThat(first.path("planned_duration_seconds").isNull()).isTrue();
            assertThat(first.size()).isEqualTo(10);
            assertThat(records.get(1).path("event_id").asLong()).isEqualTo(81);
            assertThat(records.get(1).path("reported_started").asBoolean()).isTrue();
            assertThat(records.get(1).path("planned_duration_seconds").asInt()).isEqualTo(600);
            assertThat(result.toString()).doesNotContain("private", "userId", "user_id", "payload", "summary", "conversation");
            verifyNoInteractions(ctx.getBean(BusinessDataService.class), ctx.getBean(FocusSessionService.class),
                    ctx.getBean(UserPreferenceService.class));
        });
        verify(identity).currentUser();
        verify(users).findById(7);
        verify(events).findRecentFeedback(7, "study", 5);
        verifyNoMoreInteractions(identity, users, events);
    }

    @Test
    void schemaExposesOnlyCategoryAndBoundedOptionalLimit() {
        enabled().run(ctx -> {
            var schema = read(callback(ctx).getToolDefinition().inputSchema());
            assertThat(schema.path("properties").size()).isEqualTo(2);
            assertThat(schema.path("properties").path("category").path("type").asText()).isEqualTo("string");
            assertThat(schema.path("properties").path("limit").path("type").asText()).isEqualTo("integer");
            assertThat(schema.path("properties").path("limit").path("minimum").asInt()).isEqualTo(1);
            assertThat(schema.path("properties").path("limit").path("maximum").asInt()).isEqualTo(10);
            assertThat(schema.path("properties").path("limit").path("default").asInt()).isEqualTo(5);
            assertThat(schema.path("required")).containsExactly(json.getNodeFactory().textNode("category"));
            assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 10})
    void passesExplicitBoundaryLimitsToTheSharedQueryWithoutChangingOrder(int limit) {
        var runner = enabled();
        var entries = LongStream.range(100, 100 + limit).mapToObj(id -> entry(id, true, null, null)).toList();
        when(events.findRecentFeedback(7, "study", limit)).thenReturn(entries);
        runner.run(ctx -> {
            var records = read(callback(ctx).call("{\"category\":\"study\",\"limit\":" + limit + "}")).path("records");
            assertThat(records.size()).isEqualTo(limit);
            for (int i = 0; i < limit; i++) assertThat(records.get(i).path("event_id").asLong()).isEqualTo(100 + i);
        });
        verify(events).findRecentFeedback(7, "study", limit);
        verifyNoMoreInteractions(events);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "null", "[]", "{}", "{", "{\"category\":\"study\"} {}",
            "{\"category\":null}", "{\"category\":1}", "{\"category\":\"\"}", "{\"category\":\" \"}",
            "{\"category\":\"study\\u0000\"}", "{\"category\":\"study\",\"limit\":0}",
            "{\"category\":\"study\",\"limit\":11}", "{\"category\":\"study\",\"limit\":2147483648}",
            "{\"category\":\"study\",\"limit\":1.0}", "{\"category\":\"study\",\"limit\":\"5\"}",
            "{\"category\":\"study\",\"limit\":null}", "{\"category\":\"study\",\"user_id\":8}",
            "{\"category\":\"study\",\"userId\":8}", "{\"category\":\"study\",\"event_id\":999}",
            "{\"category\":\"study\",\"category\":\"work\"}", "{\"category\":\"study\",\"limit\":1,\"limit\":10}"})
    void rejectsMalformedOrUnboundedInputAndIdentityOrReferenceInjectionBeforeReading(String input) {
        enabled().run(ctx -> assertThat(read(callback(ctx).call(input)).path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(identity, users, events);
    }

    @Test
    void boundsCategoryAndInputLengthsBeforeReading() {
        enabled().run(ctx -> {
            for (String input : List.of("{\"category\":\"" + "x".repeat(65) + "\"}",
                    "{\"category\":\"study\"" + " ".repeat(16384) + "}")) {
                assertThat(read(callback(ctx).call(input)).path("code").asText()).isEqualTo("INVALID_ARGUMENT");
            }
        });
        verifyNoInteractions(identity, users, events);
    }

    @Test
    void rereadsTrustedIdentityAndStorageIgnoringSpoofedToolContext() {
        var runner = enabled();
        when(identity.currentUser()).thenReturn(new AppUser(7, "A", UserStatus.ACTIVE), new AppUser(8, "B", UserStatus.ACTIVE));
        when(users.findById(8)).thenReturn(Optional.of(new AppUser(8, "B", UserStatus.ACTIVE)));
        when(events.findRecentFeedback(8, "study", 5)).thenReturn(List.of());
        runner.run(ctx -> {
            var tool = callback(ctx);
            var spoofed = new ToolContext(Map.of("user_id", 99));
            assertThat(read(tool.call(INPUT, spoofed)).path("records").size()).isEqualTo(2);
            var second = read(tool.call(INPUT, spoofed));
            assertThat(second.path("code").asText()).isEqualTo("OK");
            assertThat(second.path("records").isArray()).isTrue();
            assertThat(second.path("records").size()).isZero();
        });
        verify(events).findRecentFeedback(7, "study", 5);
        verify(events).findRecentFeedback(8, "study", 5);
        verifyNoMoreInteractions(events);
    }

    @Test
    void deletedHistoryDisappearsOnNextRead() {
        var runner = enabled();
        when(events.findRecentFeedback(7, "study", 5)).thenReturn(List.of(entry(81, false, null, null)), List.of());
        runner.run(ctx -> {
            var tool = callback(ctx);
            assertThat(read(tool.call(INPUT)).path("records").size()).isEqualTo(1);
            var deleted = read(tool.call(INPUT));
            assertThat(deleted.path("code").asText()).isEqualTo("OK");
            assertThat(deleted.path("records").size()).isZero();
        });
    }

    @Test
    void missingDisabledOrDeletedAccountCannotReadEvidence() {
        var runner = enabled();
        var user = new AppUser(7, "private", UserStatus.ACTIVE);
        when(identity.currentUser()).thenReturn(null, new AppUser(7, "private", UserStatus.DISABLED), user, user);
        when(users.findById(7)).thenReturn(Optional.empty(), Optional.of(new AppUser(7, "private", UserStatus.DISABLED)));
        runner.run(ctx -> {
            for (int attempt = 0; attempt < 4; attempt++) {
                var result = read(callback(ctx).call(INPUT));
                assertThat(result.path("code").asText()).isEqualTo("FORBIDDEN");
                assertThat(result.path("records").isNull()).isTrue();
                assertThat(result.toString()).doesNotContain("private");
            }
        });
        verifyNoInteractions(events);
    }

    @Test
    void missingRequestContextAndStorageFailuresAreSanitized() {
        var runner = enabled();
        when(identity.currentUser()).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "private identity"))
                .thenReturn(new AppUser(7, "private", UserStatus.ACTIVE));
        when(events.findRecentFeedback(7, "study", 5)).thenThrow(new DataAccessResourceFailureException("private SQL password=secret"));
        runner.run(ctx -> {
            var tool = callback(ctx);
            var forbidden = tool.call(INPUT);
            var failed = tool.call(INPUT);
            assertThat(read(forbidden).path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(read(failed).path("code").asText()).isEqualTo("UNAVAILABLE");
            assertThat(read(failed).path("records").isNull()).isTrue();
            assertThat(forbidden + failed).doesNotContain("private", "SQL", "password", "secret");
        });
    }

    @Test
    void ordinaryProfilesDoNotRegisterBusinessTools() {
        context().run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean("focusBuddyTools"));
    }

    @Test
    void agentCallsTheHistoryServiceOnTheCallerThreadAndReceivesUnchangedEvidence() {
        var runner = enabled();
        var caller = Thread.currentThread();
        when(identity.currentUser()).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return new AppUser(7, "private", UserStatus.ACTIVE);
        });
        runner.run(ctx -> {
            var model = mock(ChatModel.class);
            var request = new AssistantMessage("", Map.of(), List.of(new AssistantMessage.ToolCall(
                    "history-call", "function", "get_recent_task_records", INPUT)));
            when(model.call(any(Prompt.class))).thenReturn(
                    new ChatResponse(List.of(new Generation(request, ChatGenerationMetadata.builder().finishReason("tool_calls").build()))),
                    new ChatResponse(List.of(new Generation(new AssistantMessage(AgentContextFixtures.output("你曾自述没有开始，可以先打开资料。")),
                            ChatGenerationMetadata.builder().finishReason("stop").build()))));
            try (var workers = Executors.newSingleThreadExecutor()) {
                var agent = new FocusBuddyAgent(model, ctx.getBean("focusBuddyTools", ToolCallback[].class), identity,
                        json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
                var result = agent.chat("帮我参考学习任务的真实反馈").toolResults().getFirst();
                assertThat(result.toolName()).isEqualTo("get_recent_task_records");
                assertThat(result.result().path("records").get(0).path("event_id").asText()).isEqualTo("9007199254740993");
                var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
                verify(model, times(2)).call(prompts.capture());
                var response = (ToolResponseMessage) prompts.getAllValues().getLast().getInstructions().getLast();
                var feedback = response.getResponses().getFirst();
                assertThat(feedback.id()).isEqualTo("history-call");
                assertThat(read(feedback.responseData())).isEqualTo(result.result());
            }
        });
        verify(events).findRecentFeedback(7, "study", 5);
        verifyNoMoreInteractions(events);
    }
}
