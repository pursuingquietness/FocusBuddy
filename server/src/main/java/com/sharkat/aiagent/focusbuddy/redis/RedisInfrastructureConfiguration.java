package com.sharkat.aiagent.focusbuddy.redis;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "focusbuddy.redis.enabled", havingValue = "true")
@EnableConfigurationProperties(RedisProperties.class)
@EnableScheduling
class RedisInfrastructureConfiguration {
    @Bean
    LettuceConnectionFactory focusBuddyRedisConnectionFactory(RedisProperties properties) {
        Assert.hasText(properties.getPassword(), "FOCUSBUDDY_REDIS_PASSWORD is required when Redis is enabled");
        var server = new RedisStandaloneConfiguration(properties.getHost(), properties.getPort());
        server.setPassword(RedisPassword.of(properties.getPassword()));

        var options = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(properties.getConnectTimeout()).build())
                .timeoutOptions(TimeoutOptions.enabled(properties.getTimeout()))
                .requestQueueSize(64)
                .autoReconnect(false)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .build();
        var client = LettuceClientConfiguration.builder()
                .commandTimeout(properties.getTimeout())
                .clientOptions(options)
                .build();
        var factory = new LettuceConnectionFactory(server, client);
        // A later operation can open a fresh connection without replaying commands from a dead one.
        factory.setShareNativeConnection(false);
        return factory;
    }

    @Bean
    StringRedisTemplate focusBuddyRedisTemplate(LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }
}
