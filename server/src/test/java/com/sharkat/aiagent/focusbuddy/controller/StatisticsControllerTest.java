package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.identity.LocalIdentityConfiguration;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.StatisticsService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.OffsetDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StatisticsControllerTest {
    private static final String PATH = "/api/focusbuddy/stats/overview";
    private static final String FROM = "2026-11-01T08:00:00+08:00";
    private static final String TO = "2026-11-02T08:00:00+08:00";
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final FocusSessionRepository sessions = mock(FocusSessionRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final StatisticsRange range = new StatisticsRange(OffsetDateTime.parse(FROM), OffsetDateTime.parse(TO));

    private WebApplicationContextRunner runner(boolean development) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(development ? "focusbuddy-dev" : "test"))
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class, StatisticsService.class,
                        StatisticsController.class, StatisticsExceptionHandler.class)
                .withBean(AppUserRepository.class, () -> users).withBean(TaskRepository.class, () -> tasks)
                .withBean(FocusSessionRepository.class, () -> sessions).withBean(TaskEventRepository.class, () -> events)
                .withBean(PlatformTransactionManager.class, () -> transactions)
                .withPropertyValues("server.address=127.0.0.1", "server.forward-headers-strategy=none", "focusbuddy.dev.user-id=42");
    }

    private MockHttpServletRequestBuilder local() {
        return get(PATH).contextPath("/api").with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private MockHttpServletRequestBuilder valid() {
        return local().param("from", FROM).param("to", TO);
    }

    private void active() {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Owner", UserStatus.ACTIVE)));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    }

    @Test
    void returnsOnlyIndependentCountsAndNormalizedExplicitRangeForTrustedOwner() {
        active();
        when(tasks.countCompleted(42, range)).thenReturn(2L);
        when(sessions.countEnded(42, range)).thenReturn(new StatisticsResponse.Sessions(3, 4));
        when(events.countSelfReports(42, range)).thenReturn(new StatisticsResponse.SelfReports(5, 6));
        runner(true).run(context -> {
            var response = MockMvcBuilders.webAppContextSetup(context).build().perform(valid().header("X-User-Id", "999"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.from").value("2026-11-01T00:00Z"))
                    .andExpect(jsonPath("$.to").value("2026-11-02T00:00Z"))
                    .andExpect(jsonPath("$.tasks.completed_count").value(2))
                    .andExpect(jsonPath("$.sessions.expired_count").value(3))
                    .andExpect(jsonPath("$.sessions.user_ended_count").value(4))
                    .andExpect(jsonPath("$.self_reports.started_count").value(5))
                    .andExpect(jsonPath("$.self_reports.not_started_count").value(6)).andReturn().getResponse().getContentAsString();
            assertThat(response).doesNotContain("user_id", "success_rate", "duration", "score");
        });
        verify(tasks).countCompleted(42, range);
        verify(sessions).countEnded(42, range);
        verify(events).countSelfReports(42, range);
        verifyNoMoreInteractions(tasks, sessions, events);
    }

    @Test
    void rejectsMissingDuplicateExtraReversedUnboundedAndUnzonedInputWithoutQuerying() {
        active();
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            mvc.perform(local()).andExpect(status().isBadRequest());
            mvc.perform(local().param("from", FROM)).andExpect(status().isBadRequest());
            mvc.perform(valid().param("from", FROM)).andExpect(status().isBadRequest());
            mvc.perform(valid().param("user_id", "999")).andExpect(status().isBadRequest());
            mvc.perform(valid().content("{}")).andExpect(status().isBadRequest());
            for (String from : new String[] {"", "bad", "2026-11-01", "2026-11-01T00:00:00", "2026-11-01T00:00:00.000000001Z", TO, "2027-01-01T00:00Z", "2020-01-01T00:00Z", "x".repeat(41)}) {
                mvc.perform(local().param("from", from).param("to", TO)).andExpect(status().isBadRequest())
                        .andExpect(header().string("Cache-Control", "no-store"));
            }
        });
        verifyNoInteractions(tasks, sessions, events);
    }

    @Test
    void rejectsForeignHostOrOriginBeforeAggregating() {
        active();
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            mvc.perform(valid().header("Host", "evil.example")).andExpect(status().isForbidden())
                    .andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(valid().header("Origin", "https://evil.example")).andExpect(status().isForbidden());
        });
        verifyNoInteractions(tasks, sessions, events);
    }

    @Test
    void disabledUserCannotReadEvenEmptyStatistics() {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
        runner(true).run(context -> MockMvcBuilders.webAppContextSetup(context).build().perform(valid())
                .andExpect(status().isForbidden()).andExpect(header().string("Cache-Control", "no-store")));
        verifyNoInteractions(tasks, sessions, events);
    }

    @Test
    void storageTransactionAndUnexpectedFailuresAreSanitizedWithoutPartialData() {
        active();
        when(tasks.countCompleted(42, range)).thenThrow(new DataAccessResourceFailureException("private SQL"),
                new IllegalStateException("private data"));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var first = mvc.perform(valid()).andExpect(status().isServiceUnavailable()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.tasks").doesNotExist()).andReturn().getResponse().getContentAsString();
            var second = mvc.perform(valid()).andExpect(status().isInternalServerError()).andExpect(header().string("Cache-Control", "no-store"))
                    .andReturn().getResponse().getContentAsString();
            when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("private connection"));
            var third = mvc.perform(valid()).andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
            assertThat(first + second + third).doesNotContain("private", "SQL", "connection");
        });
    }

    @Test
    void ordinaryProfilesDoNotExposeTheEndpoint() {
        runner(false).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(StatisticsController.class).doesNotHaveBean(StatisticsService.class);
            MockMvcBuilders.webAppContextSetup(context).build().perform(valid()).andExpect(status().isNotFound());
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
