package com.sharkat.aiagent.focusbuddy.service;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.AgentTaskConfirmationRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy & local & !prod & !focusbuddy-dev")
@ConditionalOnProperty(name = "focusbuddy.ai.agent-jobs.enabled", havingValue = "true")
public class FocusBuddyChatJobConfiguration {
    @Bean
    FocusBuddyChatJobService focusBuddyChatJobService(FocusBuddyAgent agent, CurrentUserProvider identity,
            AppUserRepository users, AiJobRepository jobs, AiJobCoordinator coordinator, AiJobUsageService usage,
            EvidenceValidationService evidence, TaskRepository tasks, FocusSessionRepository sessions,
            UserPreferenceService preferences, BusinessDataService business, AgentTaskConfirmationRepository confirmations,
            ObjectMapper json, PlatformTransactionManager transactions,
            DashScopeConnectionProperties connection, DashScopeChatProperties chat,
            @Value("${server.address:}") String serverAddress,
            @Value("${server.forward-headers-strategy:none}") String forwardedHeaders) {
        AiJobConfiguration.requireLoopback(serverAddress, forwardedHeaders);
        String endpoint = StringUtils.hasText(chat.getBaseUrl()) ? chat.getBaseUrl() : connection.getBaseUrl();
        String key = StringUtils.hasText(chat.getApiKey()) ? chat.getApiKey() : connection.getApiKey();
        if (!AiJobConfiguration.fixtureProvider(endpoint, key)) {
            throw new IllegalArgumentException("Agent jobs require a local Qwen fixture");
        }
        return new FocusBuddyChatJobService(agent, identity, users, jobs, coordinator, usage, evidence, tasks,
                sessions, preferences, business, confirmations, json, AiJobConfiguration.transactions(transactions));
    }
}
