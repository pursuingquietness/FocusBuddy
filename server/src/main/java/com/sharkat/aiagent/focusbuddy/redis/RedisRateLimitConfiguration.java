package com.sharkat.aiagent.focusbuddy.redis;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
public class RedisRateLimitConfiguration {
    @Bean
    RedisMasterClock redisMasterClock(
            @Value("${focusbuddy.ai.user-rate-limit.max-clock-skew:5s}") Duration maxClockSkew,
            @Value("${spring.data.redis.timeout:1s}") Duration commandTimeout) {
        Duration maxSampleRtt = commandTimeout.compareTo(Duration.ofSeconds(2)) > 0
                ? commandTimeout : Duration.ofSeconds(2);
        return new RedisMasterClock(maxClockSkew, maxSampleRtt);
    }

    @Bean
    RedisGlobalModelRateLimiter globalModelRateLimiter(
            ObjectProvider<RedisConnectionFactory> factory, RedisMasterClock clock,
            @Value("${focusbuddy.ai.global-rate-limit.redis-scope:${focusbuddy.ai.user-rate-limit.redis-scope:${focusbuddy.ai.task-suggestion-jobs.redis-scope:local}}}") String scope,
            @Value("${focusbuddy.ai.global-rate-limit.limit:30}") int limit,
            @Value("${focusbuddy.ai.global-rate-limit.window:60s}") Duration window,
            @Value("${focusbuddy.ai.global-rate-limit.send-window:2s}") Duration sendWindow) {
        return new RedisGlobalModelRateLimiter(factory.getIfAvailable(), clock, scope, limit, window, sendWindow);
    }
}
