package com.sharkat.aiagent.focusbuddy.service;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.QwenTaskSuggestionModel;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@Profile(TaskSuggestionJobConfiguration.PROFILE)
@ConditionalOnProperty(name = TaskSuggestionJobConfiguration.ENABLED, havingValue = "true")
public class TaskSuggestionJobConfiguration {
    public static final String PROFILE = AiJobConfiguration.PROFILE;
    public static final String ENABLED = "focusbuddy.ai.task-suggestion-jobs.enabled";
    @Bean
    TaskSuggestionJobService taskSuggestionJobService(CurrentUserProvider identity, AppUserRepository users,
            AiJobRepository jobs, PlatformTransactionManager transactionManager,
            AiJobCoordinator coordinator, TaskSuggestionService suggestions, AiJobUsageService usage,
            QwenTaskSuggestionModel model, ObjectMapper json,
            DashScopeConnectionProperties connection, DashScopeChatProperties chat,
            @Value("${server.address:}") String serverAddress,
            @Value("${server.forward-headers-strategy:none}") String forwardedHeaders) {
        String endpoint = StringUtils.hasText(chat.getBaseUrl()) ? chat.getBaseUrl() : connection.getBaseUrl();
        String key = StringUtils.hasText(chat.getApiKey()) ? chat.getApiKey() : connection.getApiKey();
        AiJobConfiguration.requireLoopback(serverAddress, forwardedHeaders);
        if (!AiJobConfiguration.fixtureProvider(endpoint, key)) {
            throw new IllegalArgumentException("Task suggestion jobs require loopback, no forwarded headers and a local Qwen fixture");
        }
        String workspace = StringUtils.hasText(chat.getWorkspaceId()) ? chat.getWorkspaceId() : connection.getWorkspaceId();
        var provider = model.inputConfiguration(json).add(endpoint).add(workspace);
        return new TaskSuggestionJobService(identity, users, jobs, AiJobConfiguration.transactions(transactionManager),
                coordinator, suggestions, usage, provider, json);
    }
}
