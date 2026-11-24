package com.sharkat.aiagent.focusbuddy.schedule;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.sharkat.aiagent.focusbuddy.service.AiJobConfiguration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@Profile(AiJobConfiguration.PROFILE)
@ConditionalOnProperty(name = "focusbuddy.ai.schedule-jobs.enabled", havingValue = "true")
public class ScheduleJobConfiguration {
    @Bean
    Settings scheduleJobSettings(DashScopeConnectionProperties connection, DashScopeChatProperties chat,
            @Value("${server.address:}") String address,
            @Value("${server.forward-headers-strategy:none}") String forwardedHeaders) {
        AiJobConfiguration.requireLoopback(address, forwardedHeaders);
        String endpoint = StringUtils.hasText(chat.getBaseUrl()) ? chat.getBaseUrl() : connection.getBaseUrl();
        String key = StringUtils.hasText(chat.getApiKey()) ? chat.getApiKey() : connection.getApiKey();
        String workspace = StringUtils.hasText(chat.getWorkspaceId()) ? chat.getWorkspaceId() : connection.getWorkspaceId();
        return new Settings(AiJobConfiguration.fixtureProvider(endpoint, key), endpoint, workspace);
    }

    public record Settings(boolean fixtureProvider, String endpoint, String workspace) {}
}
