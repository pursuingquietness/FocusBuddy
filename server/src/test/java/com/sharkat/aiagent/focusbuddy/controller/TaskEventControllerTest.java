package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.dto.UserReportedPayload;
import com.sharkat.aiagent.focusbuddy.identity.LocalIdentityConfiguration;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.TaskEventService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.OffsetDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskEventControllerTest {
    private static final String PATH = "/api/focusbuddy/events/";
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());

    private WebApplicationContextRunner runner(boolean development) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(development ? "focusbuddy-dev" : "test"))
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class, TaskEventService.class,
                        TaskEventController.class, TaskEventExceptionHandler.class)
                .withBean(AppUserRepository.class, () -> users).withBean(TaskEventRepository.class, () -> events)
                .withBean(ObjectMapper.class, () -> json)
                .withPropertyValues("server.address=127.0.0.1", "server.forward-headers-strategy=none", "focusbuddy.dev.user-id=42");
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.contextPath("/api").with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private void active() {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Owner", UserStatus.ACTIVE)));
    }

    @Test
    void returnsCurrentUsersPublicEvidenceWithExactStringIdAndNoStore() {
        active();
        var payload = json.valueToTree(new UserReportedPayload(1, 7, null, false, "USER"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) payload).put("dialogue", "private text");
        when(events.findVisibleDetails(42, 9007199254740993L)).thenReturn(Optional.of(new TaskEventDetails(
                new TaskEvent(9007199254740993L, 7, 42, null, "USER_REPORTED_NOT_STARTED", "USER", payload,
                        OffsetDateTime.parse("2026-11-01T09:00:00+08:00")), "Read notes", "study", TaskStatus.COMPLETED)));
        runner(true).run(context -> MockMvcBuilders.webAppContextSetup(context).build()
                .perform(local(get(PATH + "9007199254740993")).header("X-User-Id", "999"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.event_id").value("9007199254740993"))
                .andExpect(jsonPath("$.event_time").value("2026-11-01T09:00+08:00"))
                .andExpect(jsonPath("$.task_id").value("7"))
                .andExpect(jsonPath("$.current_task_status").value("COMPLETED"))
                .andExpect(jsonPath("$.payload.reported_started").value(false))
                .andExpect(jsonPath("$.payload.dialogue").doesNotExist())
                .andExpect(jsonPath("$.user_id").doesNotExist()).andExpect(jsonPath("$.actor_type").doesNotExist()));
        verify(events).findVisibleDetails(42, 9007199254740993L);
        verifyNoMoreInteractions(events);
    }

    @Test
    void missingAndForeignIdsHaveIdenticalNotFoundResponses() {
        active();
        when(events.findVisibleDetails(eq(42L), anyLong())).thenReturn(Optional.empty());
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var first = mvc.perform(local(get(PATH + "81"))).andExpect(status().isNotFound())
                    .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code").value("NOT_FOUND"))
                    .andReturn().getResponse().getContentAsString();
            var second = mvc.perform(local(get(PATH + "82"))).andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
            assertThat(second).isEqualTo(first);
        });
    }

    @Test
    void invalidIdsExtraParametersAndGetBodiesAreRejectedWithoutDataLookup() {
        active();
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            for (String id : new String[] {"0", "-1", "01", "+1", "1.0", "abc", "9223372036854775808", "1e3"}) {
                mvc.perform(local(get(PATH + id))).andExpect(status().isBadRequest())
                        .andExpect(header().string("Cache-Control", "no-store"));
            }
            mvc.perform(local(get(PATH + "1")).param("user_id", "999")).andExpect(status().isBadRequest());
            mvc.perform(local(get(PATH + "1")).content("{}")).andExpect(status().isBadRequest());
        });
        verifyNoInteractions(events);
    }

    @Test
    void rejectsForeignHostAndOriginBeforeReadingEvents() {
        active();
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            mvc.perform(local(get(PATH + "1")).header("Host", "evil.example")).andExpect(status().isForbidden())
                    .andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(local(get(PATH + "1")).header("Origin", "https://evil.example")).andExpect(status().isForbidden());
        });
        verifyNoInteractions(events);
    }

    @Test
    void unavailableIdentityCannotReadEvidence() {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
        runner(true).run(context -> MockMvcBuilders.webAppContextSetup(context).build().perform(local(get(PATH + "1")))
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store")));
        verifyNoInteractions(events);
    }

    @Test
    void storageAndUnexpectedFailuresAreSanitizedAndNotReportedAsNotFound() {
        active();
        when(events.findVisibleDetails(42, 1)).thenThrow(new DataAccessResourceFailureException("private SQL password"));
        when(events.findVisibleDetails(42, 2)).thenThrow(new IllegalStateException("private payload"));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var storage = mvc.perform(local(get(PATH + "1"))).andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                    .andReturn().getResponse().getContentAsString();
            var unexpected = mvc.perform(local(get(PATH + "2"))).andExpect(status().isInternalServerError())
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
            assertThat(storage + unexpected).doesNotContain("private", "password", "SQL");
        });
    }

    @Test
    void nonDevelopmentProfileHasNoEndpointOrIdentityDependency() {
        runner(false).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(TaskEventController.class).doesNotHaveBean(TaskEventService.class);
            MockMvcBuilders.webAppContextSetup(context).build().perform(local(get(PATH + "1"))).andExpect(status().isNotFound());
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
