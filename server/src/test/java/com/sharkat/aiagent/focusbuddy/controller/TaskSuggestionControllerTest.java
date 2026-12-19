package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionModel;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskSuggestionControllerTest {
    private static final String VALID = """
            {"title":"meeting","steps":["Open notes","Write one point"],"stepEstimatedMinutes":[2,3],
             "suggestedFirstStep":"Open notes","suggestedTimeboxSeconds":120,
             "reason":"Small action first","evidenceRecordIds":[]}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService workers = Executors.newSingleThreadExecutor();
    private final AtomicInteger calls = new AtomicInteger();
    private final CurrentUserProvider active = () -> new AppUser(42, "A", UserStatus.ACTIVE);

    @AfterEach
    void stopOwnedWorkers() { workers.shutdownNow(); }

    private WebApplicationContextRunner runner(boolean development, CurrentUserProvider identity, TaskSuggestionModel model) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(development ? "focusbuddy-dev" : "test"))
                .withUserConfiguration(WebConfiguration.class, TaskSuggestionController.class, TaskSuggestionExceptionHandler.class)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(TaskSuggestionService.class,
                        () -> new TaskSuggestionService(identity, model, json, workers, Duration.ofMillis(100)));
    }

    private WebApplicationContextRunner runner() {
        return runner(true, active, input -> { calls.incrementAndGet(); return VALID; });
    }

    private MockHttpServletRequestBuilder request(String body) {
        return post("/api/focusbuddy/task-suggestions").contextPath("/api")
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void returnsAnUnsavedCandidateWithNoStoreAndNoInternalIdentity() {
        runner().run(context -> {
            var response = MockMvcBuilders.webAppContextSetup(context).build().perform(request("{\"description\":\"meeting\"}"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.title").value("meeting")).andExpect(jsonPath("$.steps.length()").value(2))
                    .andExpect(jsonPath("$.evidenceRecordIds").isEmpty()).andReturn().getResponse();
            assertThat(json.readTree(response.getContentAsByteArray()).size()).isEqualTo(7);
            assertThat(response.getContentAsString()).doesNotContain("userId", "requestId", "saved", "status");
            assertThat(calls).hasValue(1);
        });
    }

    @Test
    void rejectsMalformedUnknownDuplicateTrailingAndCoercedInputsWithoutCallingModel() {
        runner().run(context -> {
            var client = MockMvcBuilders.webAppContextSetup(context).build();
            for (String bad : List.of("", "null", "[]", "{", "{}", "{\"description\":null}",
                    "{\"description\":42}", "{\"description\":\" \"}", "{\"description\":\"a\",\"userId\":1}",
                    "{\"description\":\"a\",\"description\":\"b\"}", "{\"description\":\"a\"}{}",
                    "{\"description\":\"" + "a".repeat(2001) + "\"}", " ".repeat(16385))) {
                client.perform(request(bad)).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                        .andExpect(header().string("Cache-Control", "no-store"));
            }
            assertThat(calls).hasValue(0);
        });
    }

    @Test
    void foreignHostsOriginsAndMalformedOriginCannotSpendQuota() {
        runner().run(context -> {
            var client = MockMvcBuilders.webAppContextSetup(context).build();
            client.perform(request("{\"description\":\"task\"}").with(servlet -> {
                servlet.setServerName("attacker.invalid"); return servlet;
            })).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
            for (String origin : List.of("https://attacker.invalid", "null", "http://localhost/", "http://user@localhost", "broken")) {
                client.perform(request("{\"description\":\"task\"}").header("Origin", origin)).andExpect(status().isForbidden());
            }
            client.perform(request("{\"description\":\"task\"}").header("Origin", "http://localhost", "http://127.0.0.1"))
                    .andExpect(status().isForbidden());
            assertThat(calls).hasValue(0);
            client.perform(request("{\"description\":\"task\"}").header("Origin", "http://127.0.0.1:3000"))
                    .andExpect(status().isOk());
        });
    }

    @Test
    void unavailableIdentityFailsBeforeModel() {
        runner(true, () -> { throw new ResponseStatusException(HttpStatus.FORBIDDEN, "private identity detail"); },
                input -> { calls.incrementAndGet(); return VALID; }).run(context -> {
            MockMvcBuilders.webAppContextSetup(context).build().perform(request("{\"description\":\"task\"}"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private"))));
            assertThat(calls).hasValue(0);
        });
    }

    @Test
    void modelErrorsHaveStableSanitizedCodes() {
        for (var reason : TaskSuggestionException.Reason.values()) {
            int expected = switch (reason) {
                case INVALID_MODEL_OUTPUT, MODEL_UNAVAILABLE -> 502;
                case MODEL_TIMEOUT -> 504;
                case GLOBAL_RATE_LIMITED -> 429;
                case MODEL_BUSY, GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED -> 503;
            };
            runner(true, active, input -> { throw new TaskSuggestionException(reason); }).run(context -> {
                var result = MockMvcBuilders.webAppContextSetup(context).build().perform(request("{\"description\":\"task\"}"))
                        .andExpect(status().is(expected)).andExpect(jsonPath("$.code").value(reason.name()))
                        .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
                assertThat(json.readTree(result.getContentAsByteArray()).size()).isEqualTo(2);
            });
        }
    }

    @Test
    void malformedModelContentReturns502WithoutRawContent() {
        runner(true, active, input -> "secret-key raw model text").run(context -> {
            MockMvcBuilders.webAppContextSetup(context).build().perform(request("{\"description\":\"task\"}"))
                    .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("INVALID_MODEL_OUTPUT"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("secret-key"))));
        });
    }

    @Test
    void transportTimeoutBecomes504WithoutLeakingProviderDetails() {
        var transport = org.mockito.Mockito.mock(org.springframework.ai.chat.model.ChatModel.class);
        org.mockito.Mockito.when(transport.call(org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenThrow(new org.springframework.web.client.ResourceAccessException("private-key provider detail",
                        new java.net.http.HttpTimeoutException("private timeout detail")));
        var model = new com.sharkat.aiagent.focusbuddy.agent.QwenTaskSuggestionModel(transport);
        runner(true, active, model).run(context -> MockMvcBuilders.webAppContextSetup(context).build()
                .perform(request("{\"description\":\"task\"}"))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("MODEL_TIMEOUT"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
    }

    @Test
    void normalProfileDoesNotExposeTheSuggestionRoute() {
        runner(false, active, input -> VALID).run(context -> {
            assertThat(context).doesNotHaveBean(TaskSuggestionController.class);
            MockMvc client = MockMvcBuilders.webAppContextSetup(context).build();
            client.perform(request("{\"description\":\"task\"}")).andExpect(status().isNotFound());
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
