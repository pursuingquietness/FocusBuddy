package com.sharkat.aiagent.focusbuddy.identity;

import com.sharkat.aiagent.focusbuddy.controller.LocalIdentityController;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LocalIdentityTest {
    private final AppUserRepository users = mock(AppUserRepository.class);

    private WebApplicationContextRunner runner(boolean development) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(
                        development ? "focusbuddy-dev" : "test"))
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class,
                        LocalIdentityController.class)
                .withBean(AppUserRepository.class, () -> users)
                .withPropertyValues("server.address=127.0.0.1", "server.forward-headers-strategy=none");
    }

    private MockMvc mvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private MockHttpServletRequestBuilder localRequest() {
        return get("/focusbuddy/me").with(request -> {
            request.setRemoteAddr("127.0.0.1");
            request.setLocalAddr("127.0.0.1");
            return request;
        });
    }

    @Test
    void localRequestUsesConfiguredIdentityInsteadOfClientSuppliedIds() {
        when(users.findById(42L)).thenReturn(Optional.of(new AppUser(42L, "Demo A", UserStatus.ACTIVE)));
        runner(true).withPropertyValues("focusbuddy.dev.user-id=42").run(context -> {
            assertThat(context).hasNotFailed();
            mvc(context).perform(localRequest().param("user_id", "99").param("chatId", "99")
                            .header("X-User-Id", "99"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(42))
                    .andExpect(jsonPath("$.displayName").value("Demo A"))
                    .andExpect(jsonPath("$.identityMode").value("LOCAL_DEVELOPMENT"));
        });
    }

    @Test
    void missingOrDisabledUserIsForbiddenIncludingAfterAnEarlierSuccessfulRequest() {
        when(users.findById(42L)).thenReturn(Optional.of(new AppUser(42L, "Demo A", UserStatus.ACTIVE)),
                Optional.of(new AppUser(42L, "Demo A", UserStatus.DISABLED)), Optional.empty());
        runner(true).withPropertyValues("focusbuddy.dev.user-id=42").run(context -> {
            MockMvc client = mvc(context);
            client.perform(localRequest()).andExpect(status().isOk());
            client.perform(localRequest()).andExpect(status().isForbidden());
            client.perform(localRequest()).andExpect(status().isForbidden());
        });
    }

    @Test
    void nonLocalPeerOrLocalAddressAndProxyHeadersAreRejected() {
        when(users.findById(42L)).thenReturn(Optional.of(new AppUser(42L, "Demo A", UserStatus.ACTIVE)));
        runner(true).withPropertyValues("focusbuddy.dev.user-id=42").run(context -> {
            MockMvc client = mvc(context);
            client.perform(localRequest().with(request -> {
                request.setRemoteAddr("192.0.2.10");
                return request;
            })).andExpect(status().isForbidden());
            client.perform(localRequest().with(request -> {
                request.setRemoteAddr("192.0.2.10");
                return request;
            }).header("X-Forwarded-For", "127.0.0.1")).andExpect(status().isForbidden());
            client.perform(localRequest().with(request -> {
                request.setLocalAddr("192.0.2.11");
                return request;
            })).andExpect(status().isForbidden());
            for (String header : new String[]{"Forwarded", "X-Forwarded-For", "X-Real-IP"}) {
                client.perform(localRequest().header(header, "127.0.0.1")).andExpect(status().isForbidden());
            }
        });
    }

    @Test
    void databaseFailureReturnsUnavailableWithoutPrivateDetails() {
        when(users.findById(42L)).thenThrow(new DataAccessResourceFailureException("private-database-detail"));
        runner(true).withPropertyValues("focusbuddy.dev.user-id=42").run(context ->
                mvc(context).perform(localRequest()).andExpect(status().isServiceUnavailable())
                        .andExpect(content().string(org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("private-database-detail")))));
    }

    @Test
    void normalProfileHasNoFixedIdentityAndNoIdentityEndpoint() {
        runner(false).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(CurrentUserProvider.class);
            mvc(context).perform(localRequest()).andExpect(status().isNotFound());
        });
    }

    @Test
    void missingOrInvalidIdAndUnsafeServerOverridesFailStartup() {
        runner(true).run(context -> assertThat(context).hasFailed());
        for (String id : new String[]{"", "0", "-1", "abc"}) {
            runner(true).withPropertyValues("focusbuddy.dev.user-id=" + id)
                    .run(context -> assertThat(context).hasFailed());
        }
        runner(true).withPropertyValues("focusbuddy.dev.user-id=42", "server.address=0.0.0.0")
                .run(context -> assertThat(context).hasFailed());
        runner(true).withPropertyValues("focusbuddy.dev.user-id=42", "server.forward-headers-strategy=framework")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void actualDevelopmentYamlLoadsExplicitIdAndLoopbackDefaults() {
        new WebApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class,
                        LocalIdentityController.class)
                .withBean(AppUserRepository.class, () -> users)
                .withPropertyValues("spring.config.location=classpath:application-focusbuddy-dev.yml",
                        "spring.profiles.active=focusbuddy-dev", "FOCUSBUDDY_DEV_USER_ID=42")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(CurrentUserProvider.class);
                    assertThat(context.getEnvironment().getProperty("server.address")).isEqualTo("127.0.0.1");
                    assertThat(context.getEnvironment().getProperty("server.forward-headers-strategy")).isEqualTo("none");
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
