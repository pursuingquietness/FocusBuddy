package com.sharkat.aiagent.focusbuddy.redis;

import org.springframework.data.redis.connection.RedisConnection;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Validates Redis master identity (run_id, role) and external TIME samples on a single connection.
 * Anchors advance monotonically per run_id so concurrent threads cannot regress timestamps.
 */
public final class RedisMasterClock {
    private static final String RUN_ID_PATTERN = "[0-9a-f]{40}";

    private final long maxClockSkewMs;
    private final long maxSampleRttNanos;
    private final LongSupplier nanoClock;
    private final AtomicReference<Anchor> anchor = new AtomicReference<>();

    public RedisMasterClock(Duration maxClockSkew, Duration maxSampleRtt) {
        this(maxClockSkew, maxSampleRtt, System::nanoTime);
    }

    RedisMasterClock(Duration maxClockSkew, Duration maxSampleRtt, LongSupplier nanoClock) {
        if (maxClockSkew == null || maxClockSkew.toMillis() < 100 || maxClockSkew.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Invalid maxClockSkew: must be between 100ms and 30s");
        }
        if (maxSampleRtt == null || maxSampleRtt.toMillis() < 50 || maxSampleRtt.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Invalid maxSampleRtt: must be between 50ms and 30s");
        }
        this.maxClockSkewMs = maxClockSkew.toMillis();
        this.maxSampleRttNanos = maxSampleRtt.toNanos();
        this.nanoClock = nanoClock;
    }

    public Outcome sample(RedisConnection connection) {
        if (connection == null || connection.isClosed()) {
            return Outcome.failed(Failure.CONNECTION_CLOSED);
        }
        Properties server = connection.serverCommands().info("server");
        String runId = server == null ? null : server.getProperty("run_id");
        if (runId == null || !runId.matches(RUN_ID_PATTERN)) {
            return Outcome.failed(Failure.INVALID_RUN_ID);
        }
        Properties replication = connection.serverCommands().info("replication");
        String role = replication == null ? null : replication.getProperty("role");
        if (!"master".equals(role)) {
            return Outcome.failed(Failure.NOT_MASTER);
        }
        long beforeNanos = nanoClock.getAsLong();
        Long redisTimeMs = connection.serverCommands().time(TimeUnit.MILLISECONDS);
        long afterNanos = nanoClock.getAsLong();
        if (redisTimeMs == null || redisTimeMs <= 0) {
            return Outcome.failed(Failure.INVALID_TIME);
        }
        long rttNanos = afterNanos - beforeNanos;
        if (rttNanos < 0 || rttNanos > maxSampleRttNanos) {
            return Outcome.failed(Failure.SAMPLE_RTT_EXCEEDED);
        }
        return recordAndValidate(runId, redisTimeMs, afterNanos);
    }

    private Outcome recordAndValidate(String runId, long redisTimeMs, long sampledNanos) {
        var candidate = new Anchor(runId, redisTimeMs, sampledNanos);
        while (true) {
            Anchor prev = anchor.get();
            if (prev == null) {
                if (anchor.compareAndSet(null, candidate)) {
                    return Outcome.ok(new Sample(runId, redisTimeMs, sampledNanos));
                }
                continue;
            }
            long monoDiffNanos = sampledNanos - prev.sampledNanos();
            if (!prev.runId().equals(runId)) {
                if (monoDiffNanos < 0) {
                    return Outcome.failed(Failure.STALE_RUN_ID);
                }
                if (anchor.compareAndSet(prev, candidate)) {
                    return Outcome.ok(new Sample(runId, redisTimeMs, sampledNanos));
                }
                continue;
            }
            if (monoDiffNanos >= 0) {
                long monoDeltaMs = TimeUnit.NANOSECONDS.toMillis(monoDiffNanos);
                if (redisTimeMs < prev.redisTimeMs() - maxClockSkewMs) {
                    return Outcome.failed(Failure.CLOCK_JUMP_BACKWARD);
                }
                if (redisTimeMs - prev.redisTimeMs() > monoDeltaMs + maxClockSkewMs) {
                    return Outcome.failed(Failure.CLOCK_JUMP_FORWARD);
                }
                if (redisTimeMs > prev.redisTimeMs()
                        || (redisTimeMs == prev.redisTimeMs() && monoDiffNanos > 0)) {
                    if (!anchor.compareAndSet(prev, candidate)) {
                        continue;
                    }
                }
                return Outcome.ok(new Sample(runId, redisTimeMs, sampledNanos));
            }
            // This thread sampled earlier than the current anchor; validate chronologically without regressing anchor.
            long monoGapMs = TimeUnit.NANOSECONDS.toMillis(-monoDiffNanos);
            if (prev.redisTimeMs() < redisTimeMs - maxClockSkewMs) {
                return Outcome.failed(Failure.CLOCK_JUMP_BACKWARD);
            }
            if (prev.redisTimeMs() - redisTimeMs > monoGapMs + maxClockSkewMs) {
                return Outcome.failed(Failure.CLOCK_JUMP_FORWARD);
            }
            return Outcome.ok(new Sample(runId, redisTimeMs, sampledNanos));
        }
    }

    public enum Failure {
        CONNECTION_CLOSED, INVALID_RUN_ID, NOT_MASTER, INVALID_TIME,
        SAMPLE_RTT_EXCEEDED, STALE_RUN_ID, CLOCK_JUMP_BACKWARD, CLOCK_JUMP_FORWARD
    }

    public record Sample(String runId, long redisTimeMs, long sampledNanos) {}

    public record Outcome(Sample sample, Failure failure) {
        public boolean valid() { return sample != null && failure == null; }
        static Outcome ok(Sample sample) { return new Outcome(sample, null); }
        static Outcome failed(Failure failure) { return new Outcome(null, failure); }
    }

    private record Anchor(String runId, long redisTimeMs, long sampledNanos) {}
}
