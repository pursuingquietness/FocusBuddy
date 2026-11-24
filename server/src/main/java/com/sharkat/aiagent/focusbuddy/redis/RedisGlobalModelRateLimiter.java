package com.sharkat.aiagent.focusbuddy.redis;

import io.lettuce.core.api.async.RedisAsyncCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.ReturnType;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import static com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Reason.*;

public final class RedisGlobalModelRateLimiter implements GlobalModelRateLimiter {
    private static final Logger LOG = LoggerFactory.getLogger(RedisGlobalModelRateLimiter.class);
    private static final byte[] SCRIPT = loadScript();

    private final RedisConnectionFactory factory;
    private final RedisMasterClock clock;
    private final String scope;
    private final int limit;
    private final long windowMs;
    private final long sendWindowMs;
    private final LongAdder actualHttpSent = new LongAdder();
    private final LongAdder approvedUnsent = new LongAdder();
    private final LongAdder rateLimitedRejected = new LongAdder();
    private final LongAdder limiterUnavailableRejected = new LongAdder();

    public RedisGlobalModelRateLimiter(RedisConnectionFactory factory, RedisMasterClock clock, String scope,
                                       int limit, Duration window, Duration sendWindow) {
        this.factory = factory;
        this.clock = Objects.requireNonNull(clock);
        if (scope == null || !scope.matches("[a-z0-9][a-z0-9_-]{0,31}")) {
            throw new IllegalArgumentException("Invalid rate limit Redis scope");
        }
        if (limit < 1 || limit > 30 || window.compareTo(Duration.ofSeconds(60)) < 0
                || window.compareTo(Duration.ofMinutes(5)) > 0 || sendWindow.toMillis() < 1
                || sendWindow.compareTo(Duration.ofSeconds(2)) > 0) {
            throw new IllegalArgumentException("Invalid global rate limit bounds");
        }
        this.scope = scope;
        this.limit = limit;
        windowMs = window.toMillis();
        sendWindowMs = sendWindow.toMillis();
    }

    @Override
    public Permit acquire(UUID attemptId) {
        Objects.requireNonNull(attemptId);
        if (factory == null) throw unavailable(attemptId, "REDIS_DISABLED");
        if (Schedulers.isInNonBlockingThread()) throw unavailable(attemptId, "NON_BLOCKING_THREAD");
        RedisConnection connection = null;
        boolean bound = false;
        try {
            connection = factory.getConnection();
            var sampled = clock.sample(connection);
            if (!sampled.valid()) throw unavailable(attemptId, sampled.failure().name());
            var sample = sampled.sample();
            if (connection.isClosed() || !clock.isCurrent(sample.runId())) {
                throw unavailable(attemptId, "STALE_CONNECTION");
            }
            if (!(connection.getNativeConnection() instanceof RedisAsyncCommands<?, ?> commands)) {
                throw unavailable(attemptId, "NOT_STANDALONE_LETTUCE");
            }
            var physical = commands.getStatefulConnection();
            if (physical == null || !physical.isOpen() || physical.getOptions().isAutoReconnect()) {
                throw unavailable(attemptId, "UNSAFE_CONNECTION");
            }
            List<Object> reply = connection.scriptingCommands().eval(SCRIPT, ReturnType.MULTI, 1,
                    utf8(key(sample.runId())), utf8(sample.redisTimeMs()), utf8(windowMs),
                    utf8(sendWindowMs), utf8(limit), utf8(attemptId));
            if (reply == null || reply.size() != 2
                    || !(reply.get(0) instanceof Long code) || !(reply.get(1) instanceof Long remaining)) {
                throw unavailable(attemptId, "INVALID_REPLY");
            }
            if (code == 0L) {
                rateLimitedRejected.increment();
                LOG.info("event=focusbuddy_global_model_rate_limit attemptId={} outcome=rateLimitedRejected", attemptId);
                throw new Denied(GLOBAL_RATE_LIMITED);
            }
            if (code == 2L) throw new Denied(GLOBAL_PERMIT_EXPIRED);
            if ((code != 1L && code != 3L) || remaining <= 0 || remaining > sendWindowMs) {
                throw unavailable(attemptId, "INVALID_REPLY");
            }
            // TIME was sampled between these monotonic readings. Starting at the earlier reading
            // keeps the client deadline conservative, even when the Redis replies are delayed.
            long deadline = sample.startedNanos() + TimeUnit.MILLISECONDS.toNanos(remaining);
            RedisConnection held = connection;
            var permit = new Permit(deadline, code == 3L, () -> physical.isOpen() && clock.isCurrent(sample.runId()),
                    state -> finish(attemptId, held, state));
            // Keep the approved connection alive until the write boundary. Its local Lettuce state
            // detects a disconnected generation even when a different application observed the restart.
            bound = code == 1L;
            if (permit.remainingNanos() == 0) {
                permit.close();
                throw new Denied(GLOBAL_PERMIT_EXPIRED);
            }
            return permit;
        } catch (Denied failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw unavailable(attemptId, failure instanceof DataAccessException dataFailure
                    ? RedisReadinessProbe.classify(dataFailure).name() : "UNEXPECTED_ERROR");
        } finally {
            if (connection != null && !bound) connection.close();
        }
    }

    public String key(String runId) { return "fb:rl:qwen:" + scope + ":" + runId + ":attempts"; }

    public Counts counts() {
        return new Counts(actualHttpSent.sum(), approvedUnsent.sum(), rateLimitedRejected.sum(),
                limiterUnavailableRejected.sum());
    }

    public record Counts(long actualHttpSent, long approvedUnsent, long rateLimitedRejected,
                         long limiterUnavailableRejected) {}

    private void finish(UUID attemptId, RedisConnection connection, Permit.State state) {
        if (state == Permit.State.ACTUAL_HTTP_SENT) actualHttpSent.increment();
        else approvedUnsent.increment();
        // Spring's connection close may block. This callback also runs on the Qwen I/O loop.
        Schedulers.boundedElastic().schedule(() -> {
            connection.close();
            LOG.info("event=focusbuddy_global_model_rate_limit attemptId={} outcome={}", attemptId,
                    state == Permit.State.ACTUAL_HTTP_SENT ? "actualHttpSent" : "approvedUnsent");
        });
    }

    private Denied unavailable(UUID attemptId, String category) {
        limiterUnavailableRejected.increment();
        LOG.warn("event=focusbuddy_global_model_rate_limit attemptId={} outcome=limiterUnavailableRejected failureCategory={}",
                attemptId, category);
        return new Denied(GLOBAL_LIMITER_UNAVAILABLE);
    }

    private static byte[] utf8(Object value) {
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] loadScript() {
        try (var input = new ClassPathResource("redis/focusbuddy/global-model-rate-limit.lua").getInputStream()) {
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot load global model rate limit Lua script", failure);
        }
    }
}
