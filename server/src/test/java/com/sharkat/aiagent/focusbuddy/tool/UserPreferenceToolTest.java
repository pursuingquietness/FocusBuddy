package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.AgentContextFixtures;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.UserPreferenceRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class UserPreferenceToolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final UserPreferenceRepository preferences = mock(UserPreferenceRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final UserPreferenceService service = new UserPreferenceService(identity, users, preferences, transactions);

    private ApplicationContextRunner context() {
        when(identity.currentUser()).thenReturn(new AppUser(7, "private user", UserStatus.ACTIVE));
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "private user", UserStatus.ACTIVE)));
        when(preferences.findAllByUserId(7)).thenReturn(List.of(preference(7, "简短")));
        return new ApplicationContextRunner().withUserConfiguration(FocusBuddyToolConfiguration.class)
                .withBean(CurrentUserProvider.class, () -> identity)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(TaskHistoryService.class, () -> mock(TaskHistoryService.class))
                .withBean(BusinessDataService.class, () -> mock(BusinessDataService.class))
                .withBean(FocusSessionService.class, () -> mock(FocusSessionService.class))
                .withBean(UserPreferenceService.class, () -> service)
                .withBean(Clock.class, Clock::systemUTC);
    }

    private ApplicationContextRunner enabled() {
        return context().withPropertyValues("spring.profiles.active=focusbuddy-dev");
    }

    private ToolCallback callback(org.springframework.context.ApplicationContext context) {
        var callbacks = context.getBean("focusBuddyTools", ToolCallback[].class);
        assertThat(callbacks).extracting(tool -> tool.getToolDefinition().name())
                .containsExactlyInAnyOrder("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
        return Arrays.stream(callbacks).filter(tool -> tool.getToolDefinition().name().equals("get_user_preferences"))
                .findFirst().orElseThrow();
    }

    private static UserPreference preference(long owner, String value) {
        return new UserPreference(91, owner, "reply_style", value, "USER", OffsetDateTime.parse("2026-11-01T03:00:00Z"));
    }

    private JsonNode read(String result) {
        try { return json.readTree(result); }
        catch (Exception failure) { throw new AssertionError("Tool result must be JSON", failure); }
    }

    @Test
    void readsOnlyPublicPreferenceFieldsThroughTheTrustedServiceWithoutWrites() {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var schema = read(tool.getToolDefinition().inputSchema());
            assertThat(schema.path("type").asText()).isEqualTo("object");
            assertThat(schema.path("properties").isObject()).isTrue();
            assertThat(schema.path("properties").size()).isZero();
            assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
            var result = read(tool.call("{}"));
            assertThat(result.path("code").asText()).isEqualTo("OK");
            assertThat(result.path("preferences")).isEqualTo(read("[{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}]"));
            assertThat(result.size()).isEqualTo(3);
            assertThat(result.toString()).doesNotContain("private", "userId", "user_id", "updatedAt", "conversation", "chatId");
        });
        verify(identity).currentUser();
        verify(users).findById(7);
        verify(preferences).findAllByUserId(7);
        verifyNoMoreInteractions(identity, users, preferences);
        verifyNoInteractions(transactions);
    }

    @Test
    void noPreferencesIsASuccessfulEmptyArray() {
        var runner = enabled();
        when(preferences.findAllByUserId(7)).thenReturn(List.of());
        runner.run(ctx -> {
            var result = read(callback(ctx).call("{}"));
            assertThat(result.path("code").asText()).isEqualTo("OK");
            assertThat(result.path("preferences").isArray()).isTrue();
            assertThat(result.path("preferences").size()).isZero();
        });
    }

    @Test
    void deletedPreferenceIsAbsentOnTheNextToolRead() {
        var runner = enabled();
        when(preferences.findAllByUserId(7)).thenReturn(List.of(preference(7, "简短")), List.of());
        runner.run(ctx -> {
            var tool = callback(ctx);
            assertThat(read(tool.call("{}")).path("preferences").size()).isEqualTo(1);
            var afterDeletion = read(tool.call("{}"));
            assertThat(afterDeletion.path("code").asText()).isEqualTo("OK");
            assertThat(afterDeletion.path("preferences").size()).isZero();
        });
        verify(preferences, times(2)).findAllByUserId(7);
        verifyNoMoreInteractions(preferences);
        verifyNoInteractions(transactions);
    }

    @Test
    void rereadsCurrentIdentityAndStorageInsteadOfCachingOrTrustingToolContext() {
        var runner = enabled();
        when(identity.currentUser()).thenReturn(new AppUser(7, "A", UserStatus.ACTIVE), new AppUser(8, "B", UserStatus.ACTIVE));
        when(users.findById(8)).thenReturn(Optional.of(new AppUser(8, "B", UserStatus.ACTIVE)));
        when(preferences.findAllByUserId(8)).thenReturn(List.of(preference(8, "详细")));
        runner.run(ctx -> {
            var tool = callback(ctx);
            var spoofed = new ToolContext(Map.of("user_id", 99, "userId", 99));
            assertThat(read(tool.call("{}", spoofed)).path("preferences").get(0).path("value").asText()).isEqualTo("简短");
            assertThat(read(tool.call("{}", spoofed)).path("preferences").get(0).path("value").asText()).isEqualTo("详细");
        });
        verify(preferences).findAllByUserId(7);
        verify(preferences).findAllByUserId(8);
        verifyNoMoreInteractions(preferences);
        verifyNoInteractions(transactions);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "null", "[]", "true", "{", "{} {}", "{\"user_id\":8}", "{\"userId\":8}",
            "{\"key\":\"reply_style\"}", "{\"source\":\"USER\"}"})
    void rejectsNonEmptyOrMalformedArgumentsBeforeReadingAnyUserData(String input) {
        enabled().run(ctx -> assertThat(read(callback(ctx).call(input)).path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(identity, users, preferences, transactions);
    }

    @Test
    void boundsArgumentSizeBeforeReadingUserData() {
        enabled().run(ctx -> assertThat(read(callback(ctx).call("{" + " ".repeat(16384) + "}"))
                .path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(identity, users, preferences, transactions);
    }

    @Test
    void missingOrDisabledIdentityAndDisabledOrDeletedStoredAccountAreForbidden() {
        var runner = enabled();
        var user = new AppUser(7, "private user", UserStatus.ACTIVE);
        when(identity.currentUser()).thenReturn(null, new AppUser(7, "private", UserStatus.DISABLED), user, user);
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "private", UserStatus.DISABLED)), Optional.empty());
        runner.run(ctx -> {
            var tool = callback(ctx);
            for (int attempt = 0; attempt < 4; attempt++) {
                var result = read(tool.call("{}"));
                assertThat(result.path("code").asText()).isEqualTo("FORBIDDEN");
                assertThat(result.path("preferences").isNull()).isTrue();
                assertThat(result.toString()).doesNotContain("private");
            }
        });
        verifyNoInteractions(preferences, transactions);
    }

    @Test
    void unavailableRequestIdentityIsSanitized() {
        var runner = enabled();
        when(identity.currentUser()).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "private identity details"));
        runner.run(ctx -> {
            var result = callback(ctx).call("{}");
            assertThat(read(result).path("code").asText()).isEqualTo("FORBIDDEN");
            assertThat(result).doesNotContain("private identity details");
        });
        verifyNoInteractions(users, preferences, transactions);
    }

    @Test
    void storageFailureIsNotAnEmptySuccessAndDoesNotExposeInternalData() {
        var runner = enabled();
        when(preferences.findAllByUserId(7)).thenThrow(new DataAccessResourceFailureException("private SQL password=secret"));
        runner.run(ctx -> {
            var result = callback(ctx).call("{}");
            assertThat(read(result).path("code").asText()).isEqualTo("UNAVAILABLE");
            assertThat(read(result).path("preferences").isNull()).isTrue();
            assertThat(result).doesNotContain("private", "SQL", "password", "secret");
        });
        verifyNoInteractions(transactions);
    }

    @Test
    void ordinaryProfilesDoNotRegisterTheTool() {
        context().run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean("focusBuddyTools"));
    }

    @Test
    void agentExecutesTheRegisteredPreferenceReadOnTheCallerThreadAndFeedsBackOnlyTheProjection() {
        var runner = enabled();
        var caller = Thread.currentThread();
        when(identity.currentUser()).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return new AppUser(7, "private user", UserStatus.ACTIVE);
        });
        runner.run(ctx -> {
            var model = mock(ChatModel.class);
            var request = new AssistantMessage("", Map.of(), List.of(
                    new AssistantMessage.ToolCall("preference-call", "function", "get_user_preferences", "{}")));
            when(model.call(any(Prompt.class))).thenReturn(
                    new ChatResponse(List.of(new Generation(request, ChatGenerationMetadata.builder().finishReason("tool_calls").build()))),
                    new ChatResponse(List.of(new Generation(new AssistantMessage(AgentContextFixtures.output("我会简短回答。")), ChatGenerationMetadata.builder().finishReason("stop").build()))));
            try (var workers = Executors.newSingleThreadExecutor()) {
                var agent = new FocusBuddyAgent(model, ctx.getBean("focusBuddyTools", ToolCallback[].class), identity,
                        json, workers, Duration.ofSeconds(3), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator());
                var reply = agent.chat("我保存了哪些偏好？");
                assertThat(reply.reply()).isEqualTo("我会简短回答。");
                assertThat(reply.toolResults()).hasSize(1);
                assertThat(reply.toolResults().getFirst().toolName()).isEqualTo("get_user_preferences");
                assertThat(reply.toolResults().getFirst().result().path("preferences").get(0).path("value").asText()).isEqualTo("简短");
                var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
                verify(model, times(2)).call(prompts.capture());
                var result = (ToolResponseMessage) prompts.getAllValues().getLast().getInstructions().getLast();
                assertThat(result.getResponses().getFirst().id()).isEqualTo("preference-call");
                assertThat(result.getResponses().getFirst().responseData()).doesNotContain("private", "userId", "updatedAt");
            }
        });
        verify(preferences).findAllByUserId(7);
        verifyNoMoreInteractions(preferences);
        verifyNoInteractions(transactions);
    }
}
