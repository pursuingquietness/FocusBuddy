package com.sharkat.aiagent.focusbuddy.identity;

import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy-dev & !prod")
public class LocalIdentityConfiguration {
    @Bean
    CurrentUserProvider currentUserProvider(AppUserRepository users,
            @Value("${focusbuddy.dev.user-id}") long userId,
            @Value("${server.address:}") String serverAddress,
            @Value("${server.forward-headers-strategy:none}") String forwardHeadersStrategy,
            ObjectProvider<HttpServletRequest> requests) {
        // Fail closed even when an environment variable overrides the profile's safe defaults.
        if (!"127.0.0.1".equals(serverAddress) || !"none".equalsIgnoreCase(forwardHeadersStrategy)) {
            throw new IllegalArgumentException("Development identity requires loopback binding and no forwarded headers");
        }
        return new LocalCurrentUserProvider(users, userId, requests::getObject);
    }
}
