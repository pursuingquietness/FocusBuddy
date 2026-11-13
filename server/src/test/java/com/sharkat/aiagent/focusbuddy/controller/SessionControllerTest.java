package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SessionControllerTest {
    private static final Instant NOW = Instant.parse("2026-10-31T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID KEY = UUID.fromString("6f1c1a2e-1c1f-4b4b-9d1e-2b2b2b2b2b2b");

    private final FocusSessionService sessions = mock(FocusSessionService.class);

    private WebApplicationContextRunner runner() {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(WebConfiguration.class, SessionController.class, SessionExceptionHandler.class)
                .withBean(FocusSessionService.class, () -> sessions)
                .withBean(Clock.class, () -> CLOCK);
    }

    private static FocusSession running(long dueInSeconds) {
        var start = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
        return new FocusSession(11, 7, 3, null, SessionStatus.RUNNING, 1500, start, start.plusSeconds(dueInSeconds),
                null, null, null, KEY, "f".repeat(64), 1, start, start);
    }

    @Test
    void pauseResumeEndCancelAndReadUseTheService() {
        var paused = new FocusSession(11, 7, 3, null, SessionStatus.PAUSED, 1500, OffsetDateTime.parse("2026-10-31T11:50:00Z"),
                null, 900, null, null, KEY, "f".repeat(64), 2, NOW.atOffset(ZoneOffset.UTC), NOW.atOffset(ZoneOffset.UTC));
        when(sessions.pause(11L)).thenReturn(paused);
        when(sessions.resume(11L)).thenReturn(running(900));
        when(sessions.end(11L)).thenReturn(paused);
        when(sessions.cancel(11L)).thenReturn(paused);
        when(sessions.find(11L)).thenReturn(java.util.Optional.of(paused));
        runner().run(context -> {
            var mvc = mvc(context);
            mvc.perform(post("/api/focusbuddy/sessions/11/pause").contextPath("/api"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"))
                    .andExpect(jsonPath("$.remainingSeconds").value(900));
            mvc.perform(post("/api/focusbuddy/sessions/11/resume").contextPath("/api"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"))
                    .andExpect(jsonPath("$.remainingSeconds").value(900));
            mvc.perform(post("/api/focusbuddy/sessions/11/end").contextPath("/api"))
                    .andExpect(status().isOk());
            mvc.perform(post("/api/focusbuddy/sessions/11/cancel").contextPath("/api"))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/focusbuddy/sessions/11").contextPath("/api"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(11))
                    .andExpect(jsonPath("$.status").value("PAUSED"))
                    .andExpect(jsonPath("$.remainingSeconds").value(900))
                    .andExpect(jsonPath("$.serverTime").value("2026-10-31T12:00:00Z"));
        });
    }

    @Test
    void activeReadReturns404WhenNoSessionIsOpen() {
        when(sessions.active()).thenReturn(java.util.Optional.empty());
        runner().run(context -> mvc(context).perform(get("/api/focusbuddy/sessions/active").contextPath("/api"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND")));
    }

    @Test
    void activeReadReturnsTheRunningSession() {
        when(sessions.active()).thenReturn(java.util.Optional.of(running(300)));
        runner().run(context -> mvc(context).perform(get("/api/focusbuddy/sessions/active").contextPath("/api"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.remainingSeconds").value(300))
                .andExpect(jsonPath("$.dueAt").value("2026-10-31T12:05:00Z"))
                .andExpect(jsonPath("$.serverTime").value("2026-10-31T12:00:00Z")));
    }

    @Test
    void unknownOrForeignSessionReadReturns404() {
        when(sessions.find(11L)).thenReturn(java.util.Optional.empty());
        runner().run(context -> mvc(context).perform(get("/api/focusbuddy/sessions/11").contextPath("/api"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND")));
    }

    @Test
    void foreignBrowserOriginIsRejected() {
        runner().run(context -> mvc(context).perform(get("/api/focusbuddy/sessions/active").contextPath("/api")
                        .header("Origin", "http://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN")));
    }

    @Test
    void ordinaryProfileDoesNotExposeSessionRoutes() {
        new WebApplicationContextRunner()
                .withUserConfiguration(WebConfiguration.class, SessionController.class, SessionExceptionHandler.class)
                .withBean(FocusSessionService.class, () -> sessions)
                .withBean(Clock.class, () -> CLOCK)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    mvc(context).perform(get("/api/focusbuddy/sessions/active").contextPath("/api"))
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
