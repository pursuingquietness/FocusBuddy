package com.sharkat.aiagent.focusbuddy.redis;

import com.sharkat.aiagent.focusbuddy.service.AiJobAdmission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.ReturnType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Enforces the per-user sliding window for new AI jobs on a single dedicated Redis connection.
 * Fails closed when Redis is disabled, disconnected, timed out, non-master, or exhibits clock anomalies.
 */
public class RedisUserJobRateLimiter implements AiJobAdmission {
    private static final Logger LOG = LoggerFactory.getLogger(RedisUserJobRateLimiter.class);
    private static final byte[] SCRIPT_BYTES = loadScript("redis/focusbuddy/user-job-rate-limit.lua");

    private final RedisConnectionFactory factory;
    private final RedisMasterClock clock;
    private final String scope;
    private final int limit;
    private final Duration window;

    public RedisUserJobRateLimiter(RedisConnectionFactory factory, RedisMasterClock clock,
                                   String scope, int limit, Duration window) {
        if (clock == null) throw new IllegalArgumentException("RedisMasterClock is required");
        if (scope == null || !scope.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
            throw new IllegalArgumentException("Invalid rate limit Redis scope");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid user rate limit: must be between 1 and 100");
        }
        if (window == null || window.toMillis() < 1000 || window.compareTo(Duration.ofSeconds(300)) > 0) {
            throw new IllegalArgumentException("Invalid user rate limit window: must be between 1s and 300s");
        }
        this.factory = factory;
        this.clock = clock;
        this.scope = scope;
        this.limit = limit;
        this.window = Duration.ofMillis(window.toMillis());
    }

    @Override
    public Decision authorize(long userId, UUID jobId) {
        return evaluate(userId, jobId).decision();
    }

    @Override
    public Result evaluate(long userId, UUID jobId) {
        if (userId <= 0 || jobId == null) {
            throw new IllegalArgumentException("Positive userId and non-null jobId are required");
        }
        long startedNanos = System.nanoTime();
        if (factory == null) {
            logUnavailable(jobId, "REDIS_DISABLED", startedNanos);
            return Result.unavailable();
        }
        try (RedisConnection connection = factory.getConnection()) {
            var sampled = clock.sample(connection);
            if (!sampled.valid()) {
                logUnavailable(jobId, sampled.failure().name(), startedNanos);
                return Result.unavailable();
            }
            var sample = sampled.sample();
            beforeQuotaScript(userId, jobId, sample);
            if (connection.isClosed()) {
                logUnavailable(jobId, "CONNECTION_CLOSED", startedNanos);
                return Result.unavailable();
            }
            String key = key(sample.runId(), userId);
            List<Object> reply = connection.scriptingCommands().eval(
                    SCRIPT_BYTES, ReturnType.MULTI, 1,
                    utf8(key),
                    utf8(Long.toString(sample.redisTimeMs())),
                    utf8(Long.toString(window.toMillis())),
                    utf8(Integer.toString(limit)),
                    utf8(jobId.toString()));
            if (reply == null || reply.size() != 2
                    || !(reply.get(0) instanceof Long code)
                    || !(reply.get(1) instanceof Long count)) {
                logUnavailable(jobId, "INVALID_REPLY", startedNanos);
                return Result.unavailable();
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            if (code == 1L) {
                LOG.info("event=focusbuddy_user_job_admission jobId={} decision=ALLOW windowCount={} redisRunId={} elapsedMs={}",
                        jobId, count, sample.runId(), elapsedMs);
                return Result.allow(sample.runId());
            }
            if (code == 0L) {
                LOG.info("event=focusbuddy_user_job_admission jobId={} decision=RATE_LIMITED windowCount={} redisRunId={} elapsedMs={}",
                        jobId, count, sample.runId(), elapsedMs);
                return Result.rateLimited();
            }
            logUnavailable(jobId, "SCRIPT_INVALID_ARGUMENT", startedNanos);
            return Result.unavailable();
        } catch (DataAccessException failure) {
            logUnavailable(jobId, RedisReadinessProbe.classify(failure).name(), startedNanos);
            return Result.unavailable();
        } catch (RuntimeException failure) {
            logUnavailable(jobId, "UNEXPECTED_ERROR", startedNanos);
            return Result.unavailable();
        }
    }

    /** Hook for deterministic fault injection between external TIME and Lua EVAL on the same connection. */
    protected void beforeQuotaScript(long userId, UUID jobId, RedisMasterClock.Sample sample) {}

    public String key(String redisRunId, long userId) {
        return "fb:rl:user:" + scope + ":" + redisRunId + ":" + userId;
    }

    private static void logUnavailable(UUID jobId, String category, long startedNanos) {
        LOG.warn("event=focusbuddy_user_job_admission jobId={} decision=UNAVAILABLE failureCategory={} elapsedMs={}",
                jobId, category, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] loadScript(String path) {
        try (var input = new ClassPathResource(path).getInputStream()) {
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot load Redis Lua script: " + path, failure);
        }
    }
}
