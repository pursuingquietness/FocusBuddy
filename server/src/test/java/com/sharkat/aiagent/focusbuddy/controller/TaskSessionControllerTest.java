package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskSessionControllerTest {
    private static final Instant NOW = Instant.parse("2026-10-31T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID KEY = UUID.fromString("8a2c1b3d-4e5f-4a6b-9c7d-8e9f0a1b2c3d");
    private static final String START_PATH = "/api/focusbuddy/tasks/7/sessions";

    private final FocusSessionService sessions = mock(FocusSessionService.class);

    private WebApplicationContextRunner runner() {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(WebConfiguration.class, TaskSessionController.class, SessionExceptionHandler.class)
                .withBean(FocusSessionService.class, () -> sessions)
                .withBean(Clock.class, () -> CLOCK)
                .withBean(ObjectMapper.class, () -> JsonMapper.builder().build());
    }

    private static FocusSession running(long dueInSeconds) {
        var start = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
        return new FocusSession(11, 7, 3, null, SessionStatus.RUNNING, 1500, start, start.plusSeconds(dueInSeconds),
                null, null, null, KEY, "f".repeat(64), 1, start, start);
    }

    @Test
    void startPersistsAndStartsInOneConfirmedAction() {
        when(sessions.startNew(7L, 3L, 1500, KEY)).thenReturn(running(1500));
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            mvc(context).perform(post(START_PATH).contextPath("/api")
                            .header("Idempotency-Key", KEY.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"stepId\":3,\"durationSeconds\":1500}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("RUNNING"))
                    .andExpect(jsonPath("$.remainingSeconds").value(1500))
                    .andExpect(jsonPath("$.serverTime").value("2026-10-31T12:00:00Z"))
                    .andExpect(jsonPath("$.userId").doesNotExist())
                    .andExpect(jsonPath("$.startRequestId").doesNotExist())
                    .andExpect(jsonPath("$.startRequestFingerprint").doesNotExist());
        });
        verify(sessions).startNew(7L, 3L, 1500, KEY);
    }

    @Test
    void startRequiresAnIdempotencyKey() {
        runner().run(context -> mvc(context).perform(post(START_PATH).contextPath("/api")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"durationSeconds\":1500}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST")));
        verifyNoInteractions(sessions);
    }

    @Test
    void startRejectsUnknownFieldsBeforeCallingTheService() {
        runner().run(context -> mvc(context).perform(post(START_PATH).contextPath("/api")
                        .header("Idempotency-Key", KEY.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"durationSeconds\":1500,\"status\":\"RUNNING\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST")));
        verifyNoInteractions(sessions);
    }

    @Test
    void startWithoutExistingConflictsWith409() {
        when(sessions.startNew(eq(7L), any(), eq(1500), any()))
                .thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
        runner().run(context -> mvc(context).perform(post(START_PATH).contextPath("/api")
                        .header("Idempotency-Key", KEY.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"durationSeconds\":1500}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT")));
    }

    @Test
    void foreignBrowserOriginIsRejected() {
        runner().run(context -> mvc(context).perform(post(START_PATH).contextPath("/api")
                        .header("Idempotency-Key", KEY.toString())
                        .header("Origin", "http://evil.example")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"durationSeconds\":1500}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN")));
        verifyNoInteractions(sessions);
    }

    @Test
    void ordinaryProfileDoesNotExposeTheConfirmedStartRoute() {
        new WebApplicationContextRunner()
                .withUserConfiguration(WebConfiguration.class, TaskSessionController.class, SessionExceptionHandler.class)
                .withBean(FocusSessionService.class, () -> sessions)
                .withBean(Clock.class, () -> CLOCK)
                .withBean(ObjectMapper.class, () -> JsonMapper.builder().build())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    mvc(context).perform(post(START_PATH).contextPath("/api").contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"durationSeconds\":1500}"))
                            .andExpect(status().isNotFound());
                });
    }

    private static MockMvc mvc(org.springframework.context.ApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((org.springframework.web.context.WebApplicationContext) context).build();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
