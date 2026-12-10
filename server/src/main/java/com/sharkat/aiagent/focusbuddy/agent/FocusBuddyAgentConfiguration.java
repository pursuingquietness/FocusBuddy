package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.concurrent.*;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class FocusBuddyAgentConfiguration {
    @Bean
    AgentOutputGuard.OutputGuardPolicy focusBuddyOutputGuardPolicy(
            @Value("${focusbuddy.agent.output-guard.clean-markdown-fence:false}") boolean cleanMarkdownFence,
            @Value("${focusbuddy.agent.output-guard.max-repairs:0}") int maxRepairs) {
        return AgentOutputGuard.OutputGuardPolicy.resolve(cleanMarkdownFence, maxRepairs);
    }

    @Bean
    FocusBuddyPromptContext focusBuddyPromptContext(UserPreferenceService preferences, TaskHistoryService history,
            ObjectMapper json, @Value("${focusbuddy.agent.context.max-messages:6}") int maxMessages,
            @Value("${focusbuddy.agent.context.history-limit:3}") int historyLimit,
            @Value("${focusbuddy.agent.context.max-conversations:64}") int maxConversations) {
        return new FocusBuddyPromptContext(preferences, history, json, maxMessages, historyLimit, maxConversations);
    }

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService focusBuddyAgentWorkers() {
        return new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon(true).name("focusbuddy-agent-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean(destroyMethod = "close")
    QwenCallTransport focusBuddyQwenTransport(ObjectMapper json, GlobalModelRateLimiter limiter,
            @Value("${focusbuddy.agent.read-idle-timeout-seconds:45}") int readIdleTimeoutSeconds) {
        if (readIdleTimeoutSeconds < 1 || readIdleTimeoutSeconds > 180)
            throw new IllegalArgumentException("readIdleTimeoutSeconds must be between 1 and 180");
        return new QwenCallTransport(json, limiter, Duration.ofSeconds(5), Duration.ofSeconds(readIdleTimeoutSeconds));
    }

    @Bean
    FocusBuddyAgent focusBuddyAgent(DashScopeConnectionProperties connection, DashScopeChatProperties chat,
            @Qualifier("focusBuddyTools") ToolCallback[] tools, CurrentUserProvider identity, ObjectMapper json,
            @Qualifier("focusBuddyAgentWorkers") ExecutorService workers, FocusBuddyPromptContext context,
            EvidenceValidationService evidence, QwenCallTransport transport, AgentOutputGuard.OutputGuardPolicy outputGuardPolicy,
            @Value("${focusbuddy.agent.max-tokens:3072}") int maxTokens,
            @Value("${focusbuddy.agent.timeout-seconds:60}") int timeoutSeconds) {
        if (timeoutSeconds < 1 || timeoutSeconds > 180)
            throw new IllegalArgumentException("timeoutSeconds must be between 1 and 180");
        return new FocusBuddyAgent(createModel(connection, chat, transport, maxTokens), tools, identity, json, workers,
                Duration.ofSeconds(timeoutSeconds), 3, 4, context, evidence, outputGuardPolicy);
    }

    // Keep this model private to the agent: no additional global ChatModel bean or mutation of shared defaults.
    public static ChatModel createModel(DashScopeConnectionProperties connection, DashScopeChatProperties chat,
                                        QwenCallTransport transport) {
        return createModel(connection, chat, transport, 1536);
    }

    public static ChatModel createModel(DashScopeConnectionProperties connection, DashScopeChatProperties chat,
                                        QwenCallTransport transport, int maxTokens) {
        if (maxTokens < 512 || maxTokens > 4096) {
            throw new IllegalArgumentException("maxTokens must be between 512 and 4096");
        }
        var api = DashScopeApi.builder().apiKey(prefer(chat.getApiKey(), connection.getApiKey()))
                .restClientBuilder(transport.restClient())
                .webClientBuilder(transport.webClient())
                .responseErrorHandler(QwenCallTransport.sanitizedHttpErrors());
        String baseUrl = prefer(chat.getBaseUrl(), connection.getBaseUrl());
        if (StringUtils.hasText(baseUrl)) api.baseUrl(baseUrl);
        String workspace = prefer(chat.getWorkspaceId(), connection.getWorkspaceId());
        if (StringUtils.hasText(workspace)) api.workSpaceId(workspace);
        var configured = chat.getOptions();
        var options = DashScopeChatOptions.builder().withModel(configured.getModel())
                .withMultiModel(configured.getMultiModel()).withEnableThinking(configured.getEnableThinking())
                .withTemperature(configured.getTemperature()).withTopP(configured.getTopP())
                .withTopK(configured.getTopK()).withSeed(configured.getSeed())
                .withRepetitionPenalty(configured.getRepetitionPenalty()).withMaxToken(maxTokens)
                .withEnableSearch(false).withInternalToolExecutionEnabled(false).build();
        return DashScopeChatModel.builder().dashScopeApi(api.build()).defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
    }

    private static String prefer(String specific, String common) {
        return StringUtils.hasText(specific) ? specific : common;
    }
}
