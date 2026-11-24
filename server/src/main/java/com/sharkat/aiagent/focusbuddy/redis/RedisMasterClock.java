package com.sharkat.aiagent.focusbuddy.redis;

import org.springframework.data.redis.connection.RedisConnection;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Validates Redis master identity (run_id, role) and external TIME samples on a single connection.
 * Anchors advance monotonically per run_id so concurrent threads cannot regress timestamps.
 */
public final class RedisMasterClock {
    private static final String RUN_ID_PATTERN = "[0-9a-f]{40}";
    private static final int RETIRED_RUN_IDS = 32;

    private final long maxClockSkewMs;
    private final long maxSampleRttNanos;
    private final LongSupplier nanoClock;
    private final LinkedHashSet<String> retired = new LinkedHashSet<>();
    private volatile Anchor anchor;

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
        long identityStartedNanos = nanoClock.getAsLong();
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
        return recordAndValidate(new Sample(runId, redisTimeMs, beforeNanos, afterNanos), identityStartedNanos);
    }

    public boolean isCurrent(String runId) {
        Anchor current = anchor;
        return current != null && current.sample().runId().equals(runId);
    }

    private synchronized Outcome recordAndValidate(Sample sample, long identityStartedNanos) {
        if (anchor == null) {
            anchor = new Anchor(sample, identityStartedNanos);
            return Outcome.ok(sample);
        }
        var previous = anchor.sample();
        if (!previous.runId().equals(sample.runId())) {
            if (retired.contains(sample.runId()) || identityStartedNanos - anchor.generationObservedNanos() < 0) {
                return Outcome.failed(Failure.STALE_RUN_ID);
            }
            retired.add(previous.runId());
            if (retired.size() > RETIRED_RUN_IDS) retired.removeFirst();
            anchor = new Anchor(sample, identityStartedNanos);
            return Outcome.ok(sample);
        }
        long monoDiffNanos = sample.sampledNanos() - previous.sampledNanos();
        long timeDiffMs = sample.redisTimeMs() - previous.redisTimeMs();
        // An earlier sample is still validated in chronological order.
        long chronologicalDiffMs = monoDiffNanos < 0 ? -timeDiffMs : timeDiffMs;
        if (chronologicalDiffMs < -maxClockSkewMs) return Outcome.failed(Failure.CLOCK_JUMP_BACKWARD);
        if (chronologicalDiffMs > TimeUnit.NANOSECONDS.toMillis(Math.abs(monoDiffNanos)) + maxClockSkewMs) {
            return Outcome.failed(Failure.CLOCK_JUMP_FORWARD);
        }
        if (monoDiffNanos >= 0 && timeDiffMs >= 0) {
            anchor = new Anchor(sample, anchor.generationObservedNanos());
        }
        return Outcome.ok(sample);
    }

    public enum Failure {
        CONNECTION_CLOSED, INVALID_RUN_ID, NOT_MASTER, INVALID_TIME,
        SAMPLE_RTT_EXCEEDED, STALE_RUN_ID, CLOCK_JUMP_BACKWARD, CLOCK_JUMP_FORWARD
    }

    public record Sample(String runId, long redisTimeMs, long startedNanos, long sampledNanos) {}

    public record Outcome(Sample sample, Failure failure) {
        public boolean valid() { return sample != null && failure == null; }
        static Outcome ok(Sample sample) { return new Outcome(sample, null); }
        static Outcome failed(Failure failure) { return new Outcome(null, failure); }
    }

    private record Anchor(Sample sample, long generationObservedNanos) {}
}
