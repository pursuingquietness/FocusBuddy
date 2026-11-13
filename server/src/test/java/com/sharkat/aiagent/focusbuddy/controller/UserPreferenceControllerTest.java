package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.LocalIdentityConfiguration;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.UserPreferenceRepository;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UserPreferenceControllerTest {
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final UserPreferenceRepository preferences = mock(UserPreferenceRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ObjectMapper json = new ObjectMapper();
    private static final String ENDPOINT = "/api/focusbuddy/preferences";

    private WebApplicationContextRunner runner(boolean development) {
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(development ? "focusbuddy-dev" : "test"))
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class, UserPreferenceService.class,
                        UserPreferenceController.class, UserPreferenceExceptionHandler.class)
                .withBean(AppUserRepository.class, () -> users)
                .withBean(UserPreferenceRepository.class, () -> preferences)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(PlatformTransactionManager.class, () -> transactions)
                .withPropertyValues("server.address=127.0.0.1", "server.forward-headers-strategy=none", "focusbuddy.dev.user-id=42");
    }

    private MockMvc mvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.contextPath("/api").with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private void activeUser() {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Local A", UserStatus.ACTIVE)));
    }

    private MockHttpServletRequestBuilder write(String body) {
        return local(put(ENDPOINT)).contentType("application/json").content(body);
    }

    @Test
    void deletesOnlyTheSpecifiedCurrentUsersKeyAndRepeatsWithoutAnExistenceLeak() {
        activeUser();
        when(users.findActiveByIdForShare(42)).thenReturn(Optional.of(new AppUser(42, "Local A", UserStatus.ACTIVE)));
        when(preferences.deleteByKey(42, "reply_style")).thenReturn(1, 0);
        runner(true).run(context -> {
            var client = mvc(context);
            for (int attempt = 0; attempt < 2; attempt++) {
                client.perform(local(delete(ENDPOINT)).param("key", "reply_style").header("X-User-Id", "999"))
                        .andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(content().string(""));
            }
        });
        verify(preferences, times(2)).deleteByKey(42, "reply_style");
        verifyNoMoreInteractions(preferences);
    }

    @Test
    void rejectsMissingDuplicateInvalidKeyAndExtraDeleteInputWithoutDeletingAnything() {
        activeUser();
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(local(delete(ENDPOINT))).andExpect(status().isBadRequest());
            for (String key : List.of("", " \t", "k".repeat(65))) {
                client.perform(local(delete(ENDPOINT)).param("key", key)).andExpect(status().isBadRequest());
            }
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style", "focus_minutes"))
                    .andExpect(status().isBadRequest());
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style").param("user_id", "999"))
                    .andExpect(status().isBadRequest());
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style").contentType("application/json")
                    .content("{\"user_id\":999}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void deleteRetainsOriginAndIdentityChecksAndRejectsDisabledAccounts() {
        activeUser();
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style").header("Origin", "https://foreign.invalid"))
                    .andExpect(status().isForbidden());
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style").header("Forwarded", "for=127.0.0.1"))
                    .andExpect(status().isForbidden());
            when(users.findActiveByIdForShare(42)).thenReturn(Optional.empty());
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style")).andExpect(status().isForbidden());
            when(users.findById(42)).thenReturn(Optional.empty());
            client.perform(local(delete(ENDPOINT)).param("key", "reply_style")).andExpect(status().isForbidden());
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void deleteStorageFailureIs503WithoutRevealingSqlOrPreferenceData() {
        activeUser();
        when(users.findActiveByIdForShare(42)).thenReturn(Optional.of(new AppUser(42, "Local A", UserStatus.ACTIVE)));
        when(preferences.deleteByKey(42, "reply_style"))
                .thenThrow(new DataAccessResourceFailureException("private delete SQL detail"));
        runner(true).run(context -> {
            var response = mvc(context).perform(local(delete(ENDPOINT)).param("key", "reply_style"))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn();
            assertThat(response.getResponse().getContentAsString()).doesNotContain("private delete", "SQL detail");
        });
    }

    @Test
    void createsOrEditsOnlyTheCurrentUsersExplicitPreference() {
        activeUser();
        when(users.findActiveByIdForShare(42)).thenReturn(Optional.of(new AppUser(42, "Local A", UserStatus.ACTIVE)));
        when(preferences.save(42, "reply_style", "简短")).thenReturn(
                new UserPreference(19, 42, "reply_style", "简短", "USER", OffsetDateTime.now()));
        runner(true).run(context -> mvc(context).perform(write("""
                        {"key":"reply_style","value":"简短","source":"USER"}
                        """).header("X-User-Id", "999"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}"))
                .andExpect(jsonPath("$.userId").doesNotExist()).andExpect(jsonPath("$.id").doesNotExist()));
        verify(preferences).save(42, "reply_style", "简短");
        verifyNoMoreInteractions(preferences);
    }

    @Test
    void rejectsInvalidWriteShapeValuesSourceAndAuditFieldInjectionBeforeSaving() {
        activeUser();
        runner(true).run(context -> {
            var client = mvc(context);
            for (String body : List.of("", "null", "[]", "{}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\"}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"MODEL\"}",
                    "{\"key\":\"reply_style\",\"value\":null,\"source\":\"USER\"}",
                    "{\"key\":\"reply_style\",\"value\":5,\"source\":\"USER\"}",
                    "{\"key\":\"reply_style\",\"value\":\"任意自由文本\",\"source\":\"USER\"}",
                    "{\"key\":\"focus_minutes\",\"value\":\"5\",\"source\":\"USER\"}",
                    "{\"key\":\"health_label\",\"value\":\"ADHD\",\"source\":\"USER\"}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\",\"user_id\":999}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\",\"updated_at\":\"2000-01-01\"}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\",\"source\":\"USER\"}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"} {}",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"",
                    "{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}" + " ".repeat(8193))) {
                client.perform(write(body)).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            client.perform(write("{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}").param("userId", "999"))
                    .andExpect(status().isBadRequest());
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void writeKeepsLocalOriginAndActiveUserRestrictions() {
        activeUser();
        String body = "{\"key\":\"reply_style\",\"value\":\"详细\",\"source\":\"USER\"}";
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(write(body).header("Origin", "https://foreign.invalid")).andExpect(status().isForbidden());
            client.perform(write(body).header("Forwarded", "for=127.0.0.1")).andExpect(status().isForbidden());
            // Identity can be valid before the locked persistent user check rejects the write.
            when(users.findActiveByIdForShare(42)).thenReturn(Optional.empty());
            client.perform(write(body)).andExpect(status().isForbidden());
            when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
            client.perform(write(body)).andExpect(status().isForbidden());
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void writeStorageFailureReturns503WithoutLeakingInputOrSql() {
        activeUser();
        when(users.findActiveByIdForShare(42)).thenReturn(Optional.of(new AppUser(42, "Local A", UserStatus.ACTIVE)));
        when(preferences.save(42, "reply_style", "详细"))
                .thenThrow(new DataAccessResourceFailureException("private write SQL detail"));
        runner(true).run(context -> {
            var response = mvc(context).perform(write("{\"key\":\"reply_style\",\"value\":\"详细\",\"source\":\"USER\"}"))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn();
            assertThat(response.getResponse().getContentAsString()).doesNotContain("private write", "SQL detail");
        });
    }

    @Test
    void returnsOnlyPublicKeyValueSourceAndDisablesCaching() {
        activeUser();
        when(preferences.findAllByUserId(42)).thenReturn(List.of(
                new UserPreference(19, 42, "reply_style", "简短 😀", "USER", OffsetDateTime.now())));
        runner(true).run(context -> {
            var response = mvc(context).perform(local(get(ENDPOINT)))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(content().contentTypeCompatibleWith("application/json")).andReturn();
            assertThat(json.readTree(response.getResponse().getContentAsByteArray()))
                    .isEqualTo(json.readTree("[{\"key\":\"reply_style\",\"value\":\"简短 😀\",\"source\":\"USER\"}]"));
        });
        verify(preferences).findAllByUserId(42);
        verifyNoMoreInteractions(preferences);
    }

    @Test
    void returnsEmptyArrayForNoPreferences() {
        activeUser();
        when(preferences.findAllByUserId(42)).thenReturn(List.of());
        runner(true).run(context -> mvc(context).perform(local(get(ENDPOINT)))
                .andExpect(status().isOk()).andExpect(content().json("[]")));
    }

    @Test
    void rejectsCallerSuppliedIdentityAndUnknownQueryParameters() {
        activeUser();
        runner(true).run(context -> {
            var client = mvc(context);
            for (String parameter : List.of("user_id", "userId", "chatId", "unknown")) {
                client.perform(local(get(ENDPOINT)).param(parameter, "999"))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void identityHeadersCannotChooseAnotherUser() {
        activeUser();
        when(preferences.findAllByUserId(42)).thenReturn(List.of());
        runner(true).run(context -> mvc(context).perform(local(get(ENDPOINT))
                        .header("X-User-Id", "999").header("user_id", "999").header("chatId", "999"))
                .andExpect(status().isOk()).andExpect(content().json("[]")));
        verify(preferences).findAllByUserId(42);
        verifyNoMoreInteractions(preferences);
    }

    @Test
    void rejectsDisabledOrDeletedCurrentUserWithoutReadingPreferences() {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)), Optional.empty());
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(local(get(ENDPOINT))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
            client.perform(local(get(ENDPOINT))).andExpect(status().isForbidden());
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void blocksForeignHostOriginRemoteAddressAndForwardedIdentity() {
        activeUser();
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(local(get(ENDPOINT)).with(request -> {
                request.setServerName("foreign.invalid");
                return request;
            })).andExpect(status().isForbidden());
            client.perform(local(get(ENDPOINT)).header("Origin", "https://foreign.invalid")).andExpect(status().isForbidden());
            client.perform(local(get(ENDPOINT)).with(request -> {
                request.setRemoteAddr("192.0.2.5");
                return request;
            })).andExpect(status().isForbidden());
            for (String header : List.of("Forwarded", "X-Forwarded-For", "X-Real-IP")) {
                client.perform(local(get(ENDPOINT)).header(header, "127.0.0.1")).andExpect(status().isForbidden());
            }
        });
        verifyNoInteractions(preferences);
    }

    @Test
    void storageFailureIs503WithNoSqlOrPreferenceContent() {
        activeUser();
        when(preferences.findAllByUserId(42)).thenThrow(new DataAccessResourceFailureException("private preference SQL detail"));
        runner(true).run(context -> {
            var response = mvc(context).perform(local(get(ENDPOINT)))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn();
            assertThat(response.getResponse().getContentAsString()).doesNotContain("private preference", "SQL detail");
        });
    }

    @Test
    void unexpectedFailureIs500AndCannotPretendToBeAnEmptySuccess() {
        activeUser();
        when(preferences.findAllByUserId(42)).thenThrow(new IllegalStateException("private internal detail"));
        runner(true).run(context -> {
            var response = mvc(context).perform(local(get(ENDPOINT)))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR")).andReturn();
            assertThat(response.getResponse().getContentAsString()).doesNotContain("private internal detail");
        });
    }

    @Test
    void endpointHasNoPostAndIsUnavailableInOrdinaryProfiles() {
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(local(post(ENDPOINT))).andExpect(status().isMethodNotAllowed());
        });
        runner(false).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(UserPreferenceService.class);
            mvc(context).perform(local(get(ENDPOINT))).andExpect(status().isNotFound());
        });
        verifyNoInteractions(preferences);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
