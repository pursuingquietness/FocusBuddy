package com.sharkat.aiagent.focusbuddy.controller;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.AgentContextFixtures;
import com.sharkat.aiagent.focusbuddy.dto.TaskDetails;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskStatusTool;
import com.sharkat.aiagent.focusbuddy.tool.UserPreferenceTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import reactor.core.publisher.Flux;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FocusBuddyChatControllerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ChatModel model = mock(ChatModel.class);
    private final BusinessDataService tasks = mock(BusinessDataService.class);
    private final FocusSessionService sessions = mock(FocusSessionService.class);
    private final AtomicReference<AppUser> user = new AtomicReference<>(new AppUser(7, "private user", UserStatus.ACTIVE));
    private final CurrentUserProvider identity = () -> {
        assertThat(RequestContextHolder.getRequestAttributes()).as("identity stays on the servlet thread").isNotNull();
        return user.get();
    };
    private final ExecutorService workers = Executors.newFixedThreadPool(2);

    @AfterEach
    void stopOwnedWorkers() { workers.shutdownNow(); }

    private ToolCallback[] tools() {
        return new ToolCallback[]{new TaskStatusTool(tasks, sessions, Clock.systemUTC(), json),
                new CreateMicroTaskTool(tasks, identity, json),
                new UserPreferenceTool(mock(UserPreferenceService.class), json),
                new RecentTaskRecordsTool(mock(TaskHistoryService.class), json)};
    }

    private WebApplicationContextRunner runner(boolean enabled) {
        when(model.getDefaultOptions()).thenReturn(DashScopeChatOptions.builder().withModel("configured-model")
                .withInternalToolExecutionEnabled(false).build());
        return new WebApplicationContextRunner().withUserConfiguration(WebConfiguration.class,
                        FocusBuddyChatController.class, FocusBuddyChatExceptionHandler.class)
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles(enabled ? "focusbuddy-dev" : "test"))
                .withBean(FocusBuddyAgent.class, () -> new FocusBuddyAgent(model, tools(), identity, json, workers,
                        Duration.ofSeconds(2), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator())).withBean(ObjectMapper.class, () -> json);
    }

    private MockHttpServletRequestBuilder request(String input) {
        return post("/api/focusbuddy/chat").contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(input);
    }

    @Test
    void streamPublishesDecodedReplyPiecesAndReturnsTheValidatedResult() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                chunk("{ \"reply\" : \"先打开", ""), chunk("资料\\u3002", ""),
                chunk("\",\"evidence_record_ids\":[],\"evidence_claims\":[]}", "stop")));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var response = mvc.perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"suggest\"}"))
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse();
            assertThat(response.getContentAsString()).containsSubsequence(
                    "event: delta", "先打开", "event: delta", "资料。", "event: done", "先打开资料。");
            assertThat(response.getContentAsString()).doesNotContain("evidence_claims", "event: app_error");
            verify(model, never()).call(any(Prompt.class));
        });
    }

    @Test
    void streamUsesTheSameToolConfirmationBoundaryAndKeepsArgumentsOutOfEvents() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(tool("create_micro_task",
                "{\"title\":\"写提纲\",\"steps\":[\"打开资料\",\"列要点\"]}")));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String body = mvc.perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"create\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(body).containsSubsequence("event: tool", "\"phase\":\"running\"", "event: tool",
                    "\"phase\":\"finished\"", "event: done", "PENDING_CONFIRMATION");
            assertThat(body.substring(0, body.indexOf("event: done"))).doesNotContain("写提纲", "arguments", "call-1");
            verifyNoInteractions(tasks, sessions);
        });
    }

    @Test
    void invalidStreamHasNoDoneAndDoesNotExposeProviderErrors() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(chunk("{\"reply\":\"临时片段", "")),
                Flux.error(new IllegalStateException("private provider message"))));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String body = mvc.perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"suggest\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(body).containsSubsequence("event: delta", "临时片段", "event: app_error", "MODEL_UNAVAILABLE");
            assertThat(body).doesNotContain("event: done", "private provider message");
        });
    }

    @Test
    void streamRejectsInvalidEvidenceAfterShowingPreview() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("{\"reply\":\"临时建议", ""),
                chunk("\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":["
                        + "{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":true}]}", "stop")));
        runner(true).run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build()
                    .perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"请给出有依据的建议\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(body).containsSubsequence("event: delta", "临时建议", "event: app_error", "INVALID_EVIDENCE")
                    .doesNotContain("event: done", "evidence_records");
        });
    }

    private static ChatResponse chunk(String part, String reason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(part),
                ChatGenerationMetadata.builder().finishReason(reason).build())));
    }

    private static ChatResponse text(String text, String reason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(AgentContextFixtures.output(text)),
                ChatGenerationMetadata.builder().finishReason(reason).build())));
    }

    private static ChatResponse tool(String name, String arguments) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of(), List.of(
                new AssistantMessage.ToolCall("call-1", "function", name, arguments))),
                ChatGenerationMetadata.builder().finishReason("tool_calls").build())));
    }

    @Test
    void independentJsonRouteReturnsAReplyWithoutLegacyContextOrIdentityData() {
        when(model.call(any(Prompt.class))).thenReturn(text("先打开组会资料。", "stop"));
        runner(true).run(ctx -> {
            var result = MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"准备组会 {userId:99}\"}"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.reply").value("先打开组会资料。"))
                    .andExpect(jsonPath("$.toolResults").isEmpty()).andReturn().getResponse();
            assertThat(json.readTree(result.getContentAsByteArray()).size()).isEqualTo(6);
            assertThat(result.getContentAsString()).doesNotContain("private user", "systemPrompt");
        });
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompts.capture());
        assertThat(prompts.getValue().getInstructions().getLast().getText()).isEqualTo("准备组会 {userId:99}");
        var options = (ToolCallingChatOptions) prompts.getValue().getOptions();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
        assertThat(options.getToolCallbacks()).extracting(callback -> callback.getToolDefinition().name())
                .containsExactlyInAnyOrder("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
        assertThat(prompts.getValue().getSystemMessage().getText()).contains("FocusBuddy").doesNotContain("恋爱", "all-capable");
    }

    @Test
    void nativeToolCallingReadsStatusOnTheRequestThreadAndReturnsStructuredEvidence() {
        var now = OffsetDateTime.parse("2026-11-01T03:00:00Z");
        when(tasks.getTask(41)).thenAnswer(call -> {
            assertThat(RequestContextHolder.getRequestAttributes()).isNotNull();
            return Optional.of(new TaskDetails(new Task(41, 7, UUID.randomUUID(), "private fingerprint", "private title",
                    "general", TaskStatus.TODO, null, 0, now, now), List.of()));
        });
        when(model.call(any(Prompt.class))).thenAnswer(new org.mockito.stubbing.Answer<ChatResponse>() {
            int calls;
            public ChatResponse answer(org.mockito.invocation.InvocationOnMock call) {
                assertThat(RequestContextHolder.getRequestAttributes()).as("no servlet context is copied to model workers").isNull();
                return ++calls == 1 ? tool("get_task_status", "{\"taskId\":41}") : text("任务尚未完成。", "stop");
            }
        });
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"查看任务 41\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.toolResults[0].toolName").value("get_task_status"))
                .andExpect(jsonPath("$.toolResults[0].result.task.id").value(41))
                .andExpect(jsonPath("$.toolResults[0].result.task.status").value("TODO")));
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertThat(prompts.getAllValues().getLast().getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)).isTrue();
        verify(tasks).getTask(41);
    }

    @Test
    void creationReturnsTheActualPendingActionAndNeverTreatsChatConfirmationAsWriteAuthority() {
        when(model.call(any(Prompt.class))).thenReturn(tool("create_micro_task",
                "{\"title\":\" Meeting \",\"steps\":[\"Open notes\",\"Write an outline\"]}"));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build()
                .perform(request("{\"message\":\"确认创建会议任务\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.toolResults[0].result.code").value("PENDING_CONFIRMATION"))
                .andExpect(jsonPath("$.toolResults[0].result.pendingAction.candidate.title").value("Meeting"))
                .andExpect(jsonPath("$.toolResults[0].result.task").doesNotExist()));
        verify(model, times(1)).call(any(Prompt.class));
        verifyNoInteractions(tasks, sessions);
    }

    @Test
    void optionalConversationAndCategoryReachTheAgentWhileLegacyRequestsGetAFreshId() {
        when(model.call(any(Prompt.class))).thenReturn(text("先打开资料。", "stop"));
        String id = "d1c641ae-0ed8-4d05-8f7c-97b6f3bdd465";
        runner(true).run(ctx -> {
            var client = MockMvcBuilders.webAppContextSetup(ctx).build();
            client.perform(request("{\"message\":\"task\",\"category\":\" study \",\"conversationId\":\"" + id + "\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.conversationId").value(id))
                    .andExpect(header().string("Cache-Control", "no-store"));
            var fresh = client.perform(request("{\"message\":\"new dialogue\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.conversationId").isString())
                    .andReturn().getResponse();
            assertThat(json.readTree(fresh.getContentAsByteArray()).path("conversationId").asText()).isNotEqualTo(id);
        });
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertThat(prompts.getAllValues().getFirst().getInstructions().get(1).getText()).contains("study", "history_status");
        assertThat(prompts.getAllValues().getLast().getInstructions().get(1).getText()).contains("NOT_REQUESTED", "use_generic_start");
    }

    @Test
    void invalidHistoryReferencesDoNotExposeTheAnswerOrAnyVerifiedEvidence() {
        var output = "{\"reply\":\"private fabricated history\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":["
                + "{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":true}]}";
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(output),
                ChatGenerationMetadata.builder().finishReason("stop").build()))));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"给建议\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("INVALID_EVIDENCE"))
                .andExpect(jsonPath("$.reply").doesNotExist()).andExpect(jsonPath("$.evidence_records").doesNotExist())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
    }

    @Test
    void malformedOrAuthorityBearingBodiesCannotReachTheModel() {
        runner(true).run(ctx -> {
            var client = MockMvcBuilders.webAppContextSetup(ctx).build();
            for (String bad : List.of("", "null", "[]", "{}", "{", "{\"message\":42}", "{\"message\":\" \"}",
                    "{\"message\":\"a\",\"user_id\":7}", "{\"message\":\"a\",\"confirmed\":true}",
                    "{\"message\":\"a\",\"toolContext\":{}}", "{\"message\":\"a\",\"history\":[]}",
                    "{\"message\":\"a\",\"message\":\"b\"}", "{\"message\":\"a\"}{}",
                    "{\"message\":\"" + "x".repeat(2001) + "\"}", " ".repeat(16385))) {
                client.perform(request(bad)).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                        .andExpect(header().string("Cache-Control", "no-store"));
            }
        });
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void foreignHostAndOriginAreRejectedBeforeModelUse() {
        runner(true).run(ctx -> {
            var client = MockMvcBuilders.webAppContextSetup(ctx).build();
            client.perform(request("{\"message\":\"task\"}").with(servlet -> {
                servlet.setServerName("foreign.invalid"); return servlet;
            })).andExpect(status().isForbidden());
            client.perform(request("{\"message\":\"task\"}").header("Origin", "https://foreign.invalid"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        });
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void disabledIdentityCannotSpendModelQuota() {
        user.set(new AppUser(7, "private user", UserStatus.DISABLED));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN")));
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void modelFailureAndTransportTimeoutHaveSanitizedHttpErrors() {
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("private-provider-key"));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("MODEL_UNAVAILABLE"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
        doThrow(new ResourceAccessException("private-provider-key", new java.net.http.HttpTimeoutException("private detail")))
                .when(model).call(any(Prompt.class));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("MODEL_TIMEOUT")));
    }

    @Test
    void emptyAndTruncatedResponsesCannotMasqueradeAsSuccess() {
        for (var response : List.of(new ChatResponse(List.of()), text(" ", "stop"),
                text("private partial answer", "length"), text("answer", "unknown"))) {
            when(model.call(any(Prompt.class))).thenReturn(response);
            runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                    .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("INVALID_MODEL_OUTPUT"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
        }
    }

    @Test
    void unknownToolIsRejectedWithoutResolvingLegacyTools() {
        when(model.call(any(Prompt.class))).thenReturn(tool("terminal_operation", "{}"));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"run a command\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("TOOL_NOT_ALLOWED")));
        verifyNoInteractions(tasks, sessions);
    }

    @Test
    void ordinaryProfilesDoNotExposeTheChatRoute() {
        runner(false).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isNotFound()));
        verify(model, never()).call(any(Prompt.class));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
