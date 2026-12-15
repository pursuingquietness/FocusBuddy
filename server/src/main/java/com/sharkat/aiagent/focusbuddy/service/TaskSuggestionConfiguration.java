package com.sharkat.aiagent.focusbuddy.service;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentConfiguration;
import com.sharkat.aiagent.focusbuddy.agent.QwenCallTransport;
import com.sharkat.aiagent.focusbuddy.agent.QwenTaskSuggestionModel;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.time.Duration;
import java.util.concurrent.*;

@Configuration(proxyBeanMethods = false)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class TaskSuggestionConfiguration {
    @Bean
    public QwenTaskSuggestionModel taskSuggestionModel(DashScopeConnectionProperties connection, DashScopeChatProperties chat,
                                                   QwenCallTransport transport) {
        return new QwenTaskSuggestionModel(FocusBuddyAgentConfiguration.createModel(connection, chat, transport));
    }

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService taskSuggestionWorkers() {
        return new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon(true).name("focusbuddy-suggestion-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean
    public TaskSuggestionService taskSuggestionService(CurrentUserProvider identity, TaskSuggestionModel model,
            ObjectMapper json, @Qualifier("taskSuggestionWorkers") ExecutorService workers,
            AgentOutputGuard.OutputGuardPolicy outputGuardPolicy) {
        return new TaskSuggestionService(identity, model, json, workers, Duration.ofSeconds(25), outputGuardPolicy);
    }

}
