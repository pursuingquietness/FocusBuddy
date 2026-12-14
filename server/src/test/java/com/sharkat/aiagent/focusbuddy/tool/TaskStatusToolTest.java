package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest.HelpContext;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TaskStatusToolTest {
    private static final Instant NOW = Instant.parse("2026-11-01T02:00:00Z");
    private static final OffsetDateTime TIME = NOW.atOffset(ZoneOffset.UTC);
    private final ObjectMapper json = new ObjectMapper();
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final FocusSessionRepository sessions = mock(FocusSessionRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private ApplicationContextRunner context() {
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(identity.currentUser()).thenReturn(new AppUser(7, "private user", UserStatus.ACTIVE));
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "private user", UserStatus.ACTIVE)));
        when(tasks.findById(7, 41)).thenReturn(Optional.of(new Task(41, 7, UUID.randomUUID(),
                "private fingerprint", "private task title", "private category", TaskStatus.TODO,
                null, 9, TIME, TIME)));
        when(tasks.findSteps(7, 41)).thenReturn(List.of(
                new TaskStep(11, 41, 7, 1, "private step text", StepStatus.COMPLETED, TIME, TIME, TIME),
                new TaskStep(12, 41, 7, 2, "private step text", StepStatus.TODO, null, TIME, TIME)));
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return new ApplicationContextRunner()
                .withInitializer(ctx -> new ClassPathBeanDefinitionScanner((BeanDefinitionRegistry) ctx)
                        .scan("com.sharkat.aiagent.focusbuddy.tool"))
                .withBean(CurrentUserProvider.class, () -> identity)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(TaskHistoryService.class, () -> mock(TaskHistoryService.class))
                .withBean(UserPreferenceService.class, () -> mock(UserPreferenceService.class))
                .withBean(BusinessDataService.class, () -> new BusinessDataService(identity, users, tasks,
                        sessions, events, transactions, mock(AgentTaskConfirmationRepository.class)))
                .withBean(FocusSessionService.class, () -> new FocusSessionService(identity, users, tasks,
                        sessions, events, transactions, clock))
                .withBean(Clock.class, () -> clock);
    }

    private ApplicationContextRunner enabled() {
        return context().withPropertyValues("spring.profiles.active=focusbuddy-dev");
    }

    private ToolCallback callback(org.springframework.context.ApplicationContext context) {
        assertThat(context.containsBean("focusBuddyTools")).as("dedicated FocusBuddy tool whitelist").isTrue();
        var callbacks = context.getBean("focusBuddyTools", ToolCallback[].class);
        assertThat(callbacks).extracting(tool -> tool.getToolDefinition().name())
                .containsExactlyInAnyOrder("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
        return java.util.Arrays.stream(callbacks).filter(tool -> tool.getToolDefinition().name().equals("get_task_status"))
                .findFirst().orElseThrow();
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (Exception failure) {
            throw new AssertionError("The model must receive a JSON object", failure);
        }
    }

    private FocusSession session(long taskId, SessionStatus status, OffsetDateTime dueAt, Integer remaining) {
        return new FocusSession(91, taskId, 7, 11L, status, 600, TIME.minusSeconds(30), dueAt,
                remaining, null, null, UUID.randomUUID(), "private start fingerprint", 4, TIME, TIME);
    }

    @Test
    void executionHelpRejectsUntrustedFieldsAndStaleTargets() {
        for (String fields : List.of("{}", "{\"taskId\":1,\"userId\":2}", "{\"taskId\":1,\"status\":\"TODO\"}",
                "{\"taskId\":1,\"sessionId\":0}", "{\"taskId\":\"1\"}", "{\"taskId\":1,\"stepId\":null}")) {
            assertThatThrownBy(() -> FocusBuddyChatRequest.from(read("{\"message\":\"help\",\"context\":" + fields + "}")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        enabled().run(ctx -> {
            var tool = (TaskStatusTool) callback(ctx);
            when(tasks.executionSteps(7, 41)).thenReturn(List.of(
                    new TaskRepository.ScheduleInput(41, "Paper", "TODO", NOW, 30, 11L, "Read", "COMPLETED", null, null),
                    new TaskRepository.ScheduleInput(41, "Paper", "TODO", NOW, 30, 12L, "Write", "TODO", NOW, 15)));
            var unbound = tool.forHelp(new HelpContext(41, null, null));
            assertThat(unbound.selectedStepId()).isNull();
            assertThat(unbound.steps().getLast().estimatedMinutes()).isEqualTo(15);
            assertThat(unbound.steps().getLast().deadlineAt()).isEqualTo(NOW.toString());
            for (var target : List.of(new HelpContext(41, 11L, null), new HelpContext(41, 99L, null),
                    new HelpContext(41, 12L, 91L), new HelpContext(99, null, null))) {
                assertThatThrownBy(() -> tool.forHelp(target)).isInstanceOf(ResponseStatusException.class);
            }
            when(sessions.findActive(7)).thenReturn(Optional.of(session(41, SessionStatus.RUNNING, TIME, null)));
            assertThatThrownBy(() -> tool.forHelp(new HelpContext(41, 12L, null))).isInstanceOf(ResponseStatusException.class);
        });
    }

    @Test
    void exposesOnlyTaskIdAndReturnsResultsToTheModel() {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var schema = read(tool.getToolDefinition().inputSchema());
            assertThat(schema.path("properties").properties()).extracting(java.util.Map.Entry::getKey)
                    .containsExactly("taskId");
            assertThat(schema.path("required")).containsExactly(json.getNodeFactory().textNode("taskId"));
            assertThat(tool.getToolMetadata().returnDirect()).isFalse();
        });
    }

    @Test
    void returnsABoundedProjectionThroughTheRealServiceIdentityChecks() {
        var runner = enabled();
        when(sessions.findActive(7)).thenReturn(Optional.of(session(41, SessionStatus.RUNNING, TIME.plusNanos(1), null)));
        runner.run(ctx -> {
            var result = read(callback(ctx).call("{\"taskId\":41}"));
            assertThat(result.path("code").asText()).isEqualTo("OK");
            assertThat(result.path("task").path("id").asLong()).isEqualTo(41);
            assertThat(result.path("task").path("status").asText()).isEqualTo("TODO");
            assertThat(result.path("task").path("stepCount").asInt()).isEqualTo(2);
            assertThat(result.path("task").path("completedStepCount").asInt()).isEqualTo(1);
            assertThat(result.path("session").path("id").asLong()).isEqualTo(91);
            assertThat(result.path("session").path("status").asText()).isEqualTo("RUNNING");
            assertThat(result.path("session").path("remainingSeconds").asInt()).isEqualTo(1);
            assertThat(result.path("serverTime").asText()).isEqualTo("2026-11-01T02:00:00Z");
            assertThat(result.path("task").size()).isEqualTo(4);
            assertThat(result.path("session").size()).isEqualTo(5);
            assertThat(result.toString()).doesNotContain("private", "userId", "user_id", "version", "Request", "fingerprint");
        });
        verify(tasks).findById(7, 41);
        verify(sessions).findActive(7);
    }

    @Test
    void pausedSessionUsesPersistedRemainingTime() {
        var runner = enabled();
        when(sessions.findActive(7)).thenReturn(Optional.of(session(41, SessionStatus.PAUSED, null, 123)));
        runner.run(ctx -> {
            var result = read(callback(ctx).call("{\"taskId\":41}"));
            assertThat(result.path("session").path("status").asText()).isEqualTo("PAUSED");
            assertThat(result.path("session").path("remainingSeconds").asInt()).isEqualTo(123);
            assertThat(result.path("session").path("dueAt").isNull()).isTrue();
        });
    }

    @Test
    void readingAnOverdueSessionDoesNotSettleItOrWriteAnyEvents() {
        var runner = enabled();
        when(sessions.findActive(7)).thenReturn(Optional.of(session(41, SessionStatus.RUNNING, TIME, null)));
        runner.run(ctx -> {
            var result = read(callback(ctx).call("{\"taskId\":41}"));
            assertThat(result.path("session").path("status").asText()).isEqualTo("RUNNING");
            assertThat(result.path("session").path("remainingSeconds").asInt()).isZero();
            assertThat(result.path("task").path("status").asText()).isEqualTo("TODO");
        });
        verify(identity, times(2)).currentUser();
        verify(users, times(2)).findById(7);
        verify(tasks).findById(7, 41);
        verify(tasks).findSteps(7, 41);
        verify(sessions).findActive(7);
        verifyNoMoreInteractions(identity, users, tasks, sessions, events);
    }

    @Test
    void hidesAnActiveSessionBelongingToAnotherTask() {
        var runner = enabled();
        when(sessions.findActive(7)).thenReturn(Optional.of(session(42, SessionStatus.RUNNING, TIME.plusSeconds(30), null)));
        runner.run(ctx -> assertThat(read(callback(ctx).call("{\"taskId\":41}")).path("session").isNull()).isTrue());
    }

    @Test
    void absenceOfAnActiveSessionIsNotReportedAsTaskCompletion() {
        enabled().run(ctx -> {
            var result = read(callback(ctx).call("{\"taskId\":41}"));
            assertThat(result.path("code").asText()).isEqualTo("OK");
            assertThat(result.path("task").path("status").asText()).isEqualTo("TODO");
            assertThat(result.path("session").isNull()).isTrue();
        });
    }

    @Test
    void anotherUsersTaskIsIndistinguishableFromAMissingTask() {
        var runner = enabled();
        when(identity.currentUser()).thenReturn(new AppUser(8, "second user", UserStatus.ACTIVE));
        when(users.findById(8)).thenReturn(Optional.of(new AppUser(8, "second user", UserStatus.ACTIVE)));
        runner.run(ctx -> {
            var tool = callback(ctx);
            var foreign = read(tool.call("{\"taskId\":41}"));
            assertThat(foreign.path("code").asText()).isEqualTo("NOT_FOUND");
            assertThat(foreign).isEqualTo(read(tool.call("{\"taskId\":999}")));
            assertThat(foreign.path("task").isNull()).isTrue();
            assertThat(foreign.path("session").isNull()).isTrue();
        });
        verify(tasks).findById(8, 41);
        verify(tasks, never()).findById(7, 41);
        verifyNoInteractions(sessions, events);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"taskId\":null}", "{\"taskId\":0}", "{\"taskId\":-1}",
            "[]", "{", "{\"taskId\":\"41\"}", "{\"taskId\":true}", "{\"taskId\":41.0}", "{\"taskId\":4.1e1}",
            "{\"taskId\":9223372036854775808}", "{\"taskId\":41,\"user_id\":999}", "{\"taskId\":41,\"userId\":7}",
            "{\"taskId\":41,\"taskId\":42}", "{\"taskId\":41} {}"})
    void rejectsMissingOrNonPositiveTaskId(String input) {
        enabled().run(ctx -> assertThat(read(callback(ctx).call(input)).path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(identity, users, tasks, sessions, events);
    }

    @Test
    void disabledStoredUserCannotReadStatus() {
        var runner = enabled();
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "private", UserStatus.DISABLED)));
        runner.run(ctx -> assertThat(read(callback(ctx).call("{\"taskId\":41}")).path("code").asText()).isEqualTo("FORBIDDEN"));
        verifyNoInteractions(tasks, sessions, events);
    }

    @Test
    void unavailableRequestIdentityIsSanitized() {
        var runner = enabled();
        when(identity.currentUser()).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "private identity details"));
        runner.run(ctx -> {
            var result = callback(ctx).call("{\"taskId\":41}");
            assertThat(read(result).path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(result).doesNotContain("private identity details");
        });
        verifyNoInteractions(users, tasks, sessions, events);
    }

    @Test
    void storageFailureCannotExposeSqlOrPartialTaskData() {
        var runner = enabled();
        when(sessions.findActive(7)).thenThrow(new DataAccessResourceFailureException("private SQL password=secret"));
        runner.run(ctx -> {
            var result = callback(ctx).call("{\"taskId\":41}");
            var parsed = read(result);
            assertThat(parsed.path("code").asText()).isEqualTo("UNAVAILABLE");
            assertThat(parsed.path("task").isNull()).isTrue();
            assertThat(parsed.path("session").isNull()).isTrue();
            assertThat(result).doesNotContain("private", "password", "SQL", "secret");
        });
    }

    @Test
    void ordinaryProfilesDoNotRegisterBusinessTools() {
        context().run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean("focusBuddyTools"));
    }

    @Test
    void dedicatedWhitelistDoesNotInheritOrReplaceLegacyTools() {
        var legacyTools = new ToolCallback[]{mock(ToolCallback.class)};
        enabled().withBean("allTools", ToolCallback[].class, () -> legacyTools)
                .withBean(LegacyToolConsumer.class).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(callback(ctx)).isNotSameAs(legacyTools[0]);
            assertThat(ctx.getBean("allTools")).isSameAs(legacyTools);
            assertThat(ctx.getBean(LegacyToolConsumer.class).tools).isSameAs(legacyTools);
        });
    }

    @Test
    void springAiBuildsAStructuredToolResponseForTheNextModelTurn() {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var options = ToolCallingChatOptions.builder().toolCallbacks(tool).build();
            var prompt = new Prompt("Read confirmed task 41 status", options);
            var requested = new AssistantMessage("", Map.of(), List.of(
                    new AssistantMessage.ToolCall("status-call", "function", "get_task_status", "{\"taskId\":41}")));
            var response = new ChatResponse(List.of(new Generation(requested)));
            var manager = ToolCallingManager.builder().build();
            assertThat(manager.resolveToolDefinitions(options)).extracting(definition -> definition.name())
                    .containsExactly("get_task_status");
            var executed = manager.executeToolCalls(prompt, response);
            assertThat(executed.returnDirect()).isFalse();
            assertThat(executed.conversationHistory().getLast()).isInstanceOf(ToolResponseMessage.class);
            var result = ((ToolResponseMessage) executed.conversationHistory().getLast()).getResponses().getFirst();
            assertThat(result.id()).isEqualTo("status-call");
            assertThat(result.name()).isEqualTo("get_task_status");
            assertThat(read(result.responseData()).path("task").path("id").asLong()).isEqualTo(41);
            assertThat(result.responseData()).doesNotContain("private", "userId", "fingerprint");
        });
    }

    static class LegacyToolConsumer {
        final ToolCallback[] tools;

        LegacyToolConsumer(ToolCallback[] allTools) {
            this.tools = allTools;
        }
    }
}
