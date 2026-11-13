package com.sharkat.aiagent.focusbuddy.service;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatModel;
import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.QwenTaskSuggestionModel;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.*;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class TaskSuggestionConfiguration {
    @Bean
    public TaskSuggestionModel taskSuggestionModel(DashScopeConnectionProperties connection, DashScopeChatProperties chat) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(20));
        var api = DashScopeApi.builder().apiKey(prefer(chat.getApiKey(), connection.getApiKey()))
                .restClientBuilder(RestClient.builder().requestFactory(factory));
        String baseUrl = prefer(chat.getBaseUrl(), connection.getBaseUrl());
        if (StringUtils.hasText(baseUrl)) api.baseUrl(baseUrl);
        String workspace = prefer(chat.getWorkspaceId(), connection.getWorkspaceId());
        if (StringUtils.hasText(workspace)) api.workSpaceId(workspace);
        var configured = chat.getOptions();
        // 1.0.0.2 has no public max-token setter. Build independent options with the configured
        // model/interface rather than mutating defaults or inheriting tools/search/format controls.
        var options = DashScopeChatOptions.builder().withModel(configured.getModel())
                .withMultiModel(configured.getMultiModel()).withEnableThinking(configured.getEnableThinking())
                .withTemperature(configured.getTemperature()).withTopP(configured.getTopP())
                .withTopK(configured.getTopK()).withSeed(configured.getSeed())
                .withRepetitionPenalty(configured.getRepetitionPenalty()).withMaxToken(1536)
                .withEnableSearch(false).withInternalToolExecutionEnabled(false).build();
        var model = DashScopeChatModel.builder().dashScopeApi(api.build()).defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
        return new QwenTaskSuggestionModel(model);
    }

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService taskSuggestionWorkers() {
        return new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon(true).name("focusbuddy-suggestion-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean
    public TaskSuggestionService taskSuggestionService(CurrentUserProvider identity, TaskSuggestionModel model,
            ObjectMapper json, @Qualifier("taskSuggestionWorkers") ExecutorService workers) {
        return new TaskSuggestionService(identity, model, json, workers, Duration.ofSeconds(25));
    }

    private static String prefer(String specific, String common) {
        return StringUtils.hasText(specific) ? specific : common;
    }
}
