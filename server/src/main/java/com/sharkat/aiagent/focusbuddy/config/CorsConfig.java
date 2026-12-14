package com.sharkat.aiagent.focusbuddy.config;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

@Configuration(proxyBeanMethods = false)
public class CorsConfig {
    @Bean
    FilterRegistrationBean<CorsFilter> focusBuddyCors(Environment environment) {
        var source = new UrlBasedCorsConfigurationSource();
        if (environment.acceptsProfiles(Profiles.of("local & !prod"))) {
            var development = new CorsConfiguration();
            development.setAllowedOrigins(List.of("http://127.0.0.1:3000", "http://localhost:3000"));
            development.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "DELETE"));
            development.setAllowedHeaders(List.of("Content-Type", "X-CSRF-TOKEN"));
            development.setAllowCredentials(true);
            var chat = new CorsConfiguration(development);
            chat.addAllowedHeader("Idempotency-Key");
            chat.addExposedHeader("Location");
            source.registerCorsConfiguration("/focusbuddy/chat", chat);
            source.registerCorsConfiguration("/focusbuddy/chat/**", chat);
            var feedback = new CorsConfiguration(development);
            feedback.addAllowedHeader("Idempotency-Key");
            feedback.addExposedHeader("FocusBuddy-Feedback-Keys");
            source.registerCorsConfiguration("/focusbuddy/tasks/*/feedback", feedback);
            var taskConfirmation = new CorsConfiguration(development);
            taskConfirmation.addAllowedHeader("Idempotency-Key");
            taskConfirmation.addAllowedHeader("FocusBuddy-Task-Confirmation");
            source.registerCorsConfiguration("/focusbuddy/tasks", taskConfirmation);
            source.registerCorsConfiguration("/focusbuddy/**", development);
            source.registerCorsConfiguration("/health", development);
        }
        source.registerCorsConfiguration("/**", new CorsConfiguration());

        // Valid development preflights must reach CORS before session authentication and CSRF.
        var registration = new FilterRegistrationBean<>(new CorsFilter(source));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }
}
