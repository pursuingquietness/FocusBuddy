package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.redis.AiJobInflightStore;
import com.sharkat.aiagent.focusbuddy.redis.RedisMasterClock;
import com.sharkat.aiagent.focusbuddy.redis.RedisUserJobRateLimiter;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@Profile(AiJobConfiguration.PROFILE)
@ConditionalOnExpression("${focusbuddy.ai.task-suggestion-jobs.enabled:false} or ${focusbuddy.ai.schedule-jobs.enabled:false}")
public class AiJobConfiguration {
    public static final String PROFILE = "local & !prod & !focusbuddy-dev";
    private static final String FIXTURE_KEY = "focusbuddy-r2a-local-fixture";

    @Bean
    AiJobRepository aiJobRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        return new AiJobRepository(jdbc, schema);
    }

    @Bean
    AiJobUsageRepository aiJobUsageRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        return new AiJobUsageRepository(jdbc, schema);
    }

    @Bean
    AiJobUsageService aiJobUsageService(AiJobUsageRepository repository, PlatformTransactionManager manager,
            @Value("${focusbuddy.ai.usage.sample-window-days:30}") int sampleWindowDays,
            @Value("${focusbuddy.ai.usage.sample-limit:20}") int sampleLimit) {
        return new AiJobUsageService(repository, transactions(manager), sampleWindowDays, sampleLimit);
    }

    @Bean
    RedisMasterClock redisMasterClock(
            @Value("${focusbuddy.ai.user-rate-limit.max-clock-skew:5s}") Duration maxClockSkew,
            @Value("${spring.data.redis.timeout:1s}") Duration commandTimeout) {
        Duration maxSampleRtt = commandTimeout.compareTo(Duration.ofSeconds(2)) > 0
                ? commandTimeout : Duration.ofSeconds(2);
        return new RedisMasterClock(maxClockSkew, maxSampleRtt);
    }

    @Bean
    RedisUserJobRateLimiter userJobRateLimiter(
            ObjectProvider<RedisConnectionFactory> factory,
            RedisMasterClock clock,
            @Value("${focusbuddy.ai.user-rate-limit.redis-scope:${focusbuddy.ai.task-suggestion-jobs.redis-scope:local}}") String scope,
            @Value("${focusbuddy.ai.user-rate-limit.limit:5}") int limit,
            @Value("${focusbuddy.ai.user-rate-limit.window:60s}") Duration window) {
        return new RedisUserJobRateLimiter(factory.getIfAvailable(), clock, scope, limit, window);
    }

    @Bean
    AiJobInflightStore aiJobInflightStore(ObjectProvider<StringRedisTemplate> redis,
            @Value("${focusbuddy.ai.task-suggestion-jobs.redis-scope:local}") String scope,
            @Value("${focusbuddy.ai.task-suggestion-jobs.redis-marker-ttl:45s}") Duration ttl) {
        return new AiJobInflightStore(redis.getIfAvailable(), scope, ttl);
    }

    @Bean
    AiJobCoordinator aiJobCoordinator(AiJobRepository jobs, AppUserRepository users, AiJobInflightStore inflight,
                                      AiJobAdmission admission, PlatformTransactionManager manager,
                                      @Value("${focusbuddy.ai.user-rate-limit.claim-ttl:15s}") Duration claimTtl) {
        return new AiJobCoordinator(jobs, users, inflight, admission, transactions(manager), claimTtl);
    }

    public static TransactionTemplate transactions(PlatformTransactionManager manager) {
        var tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(5);
        return tx;
    }

    public static void requireLoopback(String address, String forwardedHeaders) {
        if (!"127.0.0.1".equals(address) || !"none".equalsIgnoreCase(forwardedHeaders)) {
            throw new IllegalArgumentException("AI jobs require loopback and no forwarded headers");
        }
    }

    public static boolean fixtureProvider(String endpoint, String key) {
        if (!FIXTURE_KEY.equals(key) || !StringUtils.hasText(endpoint)) return false;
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
