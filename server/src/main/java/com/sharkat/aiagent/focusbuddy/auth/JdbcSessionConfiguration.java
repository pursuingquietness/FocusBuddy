package com.sharkat.aiagent.focusbuddy.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.session.JdbcSessionProperties;
import org.springframework.boot.autoconfigure.session.SessionProperties;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableJdbcHttpSession
@EnableConfigurationProperties(JdbcSessionProperties.class)
class JdbcSessionConfiguration {
    // Explicit JDBC selection leaves Boot in charge of the session cookie, and migrations own the tables.
    @Bean
    SessionRepositoryCustomizer<JdbcIndexedSessionRepository> focusBuddyJdbcSession(
            JdbcSessionProperties jdbc, SessionProperties session, ServerProperties server) {
        return repository -> {
            repository.setTableName(jdbc.getTableName());
            repository.setDefaultMaxInactiveInterval(
                    session.determineTimeout(() -> server.getServlet().getSession().getTimeout()));
            repository.setCleanupCron(jdbc.getCleanupCron());
            repository.setFlushMode(jdbc.getFlushMode());
            repository.setSaveMode(jdbc.getSaveMode());
        };
    }
}
