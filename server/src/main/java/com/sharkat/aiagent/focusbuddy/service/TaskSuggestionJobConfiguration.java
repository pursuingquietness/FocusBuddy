package com.sharkat.aiagent.focusbuddy.service;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskSuggestionJobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.net.URI;

@Configuration(proxyBeanMethods = false)
@Profile(TaskSuggestionJobConfiguration.PROFILE)
@ConditionalOnProperty(name = TaskSuggestionJobConfiguration.ENABLED, havingValue = "true")
public class TaskSuggestionJobConfiguration {
    public static final String PROFILE = "local & !prod & !focusbuddy-dev";
    public static final String ENABLED = "focusbuddy.ai.task-suggestion-jobs.enabled";
    private static final String FIXTURE_KEY = "focusbuddy-r2a-local-fixture";

    @Bean
    TaskSuggestionJobRepository taskSuggestionJobRepository(JdbcTemplate jdbc,
            @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        return new TaskSuggestionJobRepository(jdbc, schema);
    }

    @Bean
    TaskSuggestionAdmission isolatedTaskSuggestionAdmission() {
        return (userId, jobId) -> TaskSuggestionAdmission.Decision.ALLOW;
    }

    @Bean
    TaskSuggestionJobService taskSuggestionJobService(CurrentUserProvider identity, AppUserRepository users,
            TaskSuggestionJobRepository jobs, PlatformTransactionManager transactionManager,
            TaskSuggestionAdmission admission, TaskSuggestionService suggestions, ObjectMapper json,
            DashScopeConnectionProperties connection, DashScopeChatProperties chat,
            @Value("${server.address:}") String serverAddress,
            @Value("${server.forward-headers-strategy:none}") String forwardedHeaders) {
        String endpoint = StringUtils.hasText(chat.getBaseUrl()) ? chat.getBaseUrl() : connection.getBaseUrl();
        String key = StringUtils.hasText(chat.getApiKey()) ? chat.getApiKey() : connection.getApiKey();
        if (!"127.0.0.1".equals(serverAddress) || !"none".equalsIgnoreCase(forwardedHeaders)
                || !FIXTURE_KEY.equals(key) || !fixtureEndpoint(endpoint)) {
            throw new IllegalArgumentException("Task suggestion jobs require loopback, no forwarded headers and a local Qwen fixture");
        }
        var transactions = new TransactionTemplate(transactionManager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transactions.setTimeout(5);
        return new TaskSuggestionJobService(identity, users, jobs, transactions, admission, suggestions, json);
    }

    private static boolean fixtureEndpoint(String endpoint) {
        if (!StringUtils.hasText(endpoint)) return false;
        try {
            URI uri = URI.create(endpoint);
            return "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost())
                    && uri.getPort() > 0 && uri.getPort() <= 65535 && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
