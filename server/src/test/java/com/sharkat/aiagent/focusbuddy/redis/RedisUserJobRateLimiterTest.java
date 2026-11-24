package com.sharkat.aiagent.focusbuddy.redis;

import com.sharkat.aiagent.focusbuddy.service.AiJobAdmission;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.connection.ReturnType;

import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisUserJobRateLimiterTest {
    private static final String RUN_A = "0123456789abcdef0123456789abcdef01234567";
    private static final String RUN_B = "fedcba9876543210fedcba9876543210fedcba98";

    @Test
    void returnsUnavailableWhenRedisFactoryIsAbsent() {
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2));
        var limiter = new RedisUserJobRateLimiter(null, clock, "local", 5, Duration.ofSeconds(60));
        var result = limiter.evaluate(1L, UUID.randomUUID());
        assertThat(result.decision()).isEqualTo(AiJobAdmission.Decision.UNAVAILABLE);
        assertThat(result.redisRunId()).isNull();
    }

    @Test
    void validatesMasterInfoExternalTimeAndMapsLuaDecisionsOnSameConnection() {
        var mono = new AtomicLong(1_000_000_000L);
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2), mono::get);
        var fixture = mockConnection(RUN_A, "master", 1_700_000_000_000L);
        when(fixture.scripting().eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class)))
                .thenReturn(List.of(1L, 1L))
                .thenReturn(List.of(0L, 5L));

        var limiter = new RedisUserJobRateLimiter(fixture.factory(), clock, "local", 5, Duration.ofSeconds(60));
        UUID job1 = UUID.randomUUID();
        var allowed = limiter.evaluate(42L, job1);
        assertThat(allowed.decision()).isEqualTo(AiJobAdmission.Decision.ALLOW);
        assertThat(allowed.redisRunId()).isEqualTo(RUN_A);

        mono.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        when(fixture.server().time(TimeUnit.MILLISECONDS)).thenReturn(1_700_000_000_100L);
        var denied = limiter.evaluate(42L, UUID.randomUUID());
        assertThat(denied.decision()).isEqualTo(AiJobAdmission.Decision.RATE_LIMITED);
        assertThat(denied.redisRunId()).isNull();
        verify(fixture.connection(), times(2)).close();
    }

    @Test
    void rejectsNonMasterOrMalformedRunIdWithoutRunningLua() {
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2));
        for (var bad : List.of(
                mockConnection(RUN_A, "slave", 1_700_000_000_000L),
                mockConnection("not-a-valid-run-id", "master", 1_700_000_000_000L),
                mockConnection(null, "master", 1_700_000_000_000L))) {
            var limiter = new RedisUserJobRateLimiter(bad.factory(), clock, "local", 5, Duration.ofSeconds(60));
            assertThat(limiter.evaluate(1L, UUID.randomUUID()).decision())
                    .isEqualTo(AiJobAdmission.Decision.UNAVAILABLE);
            verifyNoInteractions(bad.scripting());
            verify(bad.connection()).close();
        }
    }

    @Test
    void rejectsSignificantBackwardAndForwardClockJumpsWithinSameRunIdAndResetsOnNewRunId() {
        var mono = new AtomicLong(10_000_000_000L);
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2), mono::get);
        var fixture = mockConnection(RUN_A, "master", 1_700_000_010_000L);
        when(fixture.scripting().eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class)))
                .thenReturn(List.of(1L, 1L));
        var limiter = new RedisUserJobRateLimiter(fixture.factory(), clock, "local", 5, Duration.ofSeconds(60));

        assertThat(limiter.evaluate(7L, UUID.randomUUID()).decision()).isEqualTo(AiJobAdmission.Decision.ALLOW);

        // Backward jump by 6s (> 5s skew) within same run_id must fail closed before Lua.
        mono.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        when(fixture.server().time(TimeUnit.MILLISECONDS)).thenReturn(1_700_000_003_900L);
        assertThat(limiter.evaluate(7L, UUID.randomUUID()).decision()).isEqualTo(AiJobAdmission.Decision.UNAVAILABLE);

        // Forward jump by 10s in 100ms monotonic (> 5s skew) must fail closed before Lua.
        mono.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        when(fixture.server().time(TimeUnit.MILLISECONDS)).thenReturn(1_700_000_020_200L);
        assertThat(limiter.evaluate(7L, UUID.randomUUID()).decision()).isEqualTo(AiJobAdmission.Decision.UNAVAILABLE);
        verify(fixture.scripting(), times(1)).eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class));

        // Restarting Redis gives a new run_id and resets anchor cleanly.
        mono.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        var restarted = mockConnection(RUN_B, "master", 1_700_000_000_000L);
        when(restarted.scripting().eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class)))
                .thenReturn(List.of(1L, 1L));
        var limiterAfterRestart = new RedisUserJobRateLimiter(restarted.factory(), clock, "local", 5, Duration.ofSeconds(60));
        var afterRestart = limiterAfterRestart.evaluate(7L, UUID.randomUUID());
        assertThat(afterRestart.decision()).isEqualTo(AiJobAdmission.Decision.ALLOW);
        assertThat(afterRestart.redisRunId()).isEqualTo(RUN_B);
    }

    @Test
    void concurrentOlderSampleDoesNotRegressAnchorOrTriggerFalseClockJump() throws Exception {
        // Thread 1 samples at t=1000ms (mono=1s) and pauses; Thread 2 samples at t=1050ms (mono=1.05s) and advances anchor.
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2), new AtomicLong(1_000_000_000L)::get);
        var olderMono = new AtomicLong(1_000_000_000L);
        var newerMono = new AtomicLong(1_050_000_000L);
        var sharedClock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2), () -> {
            if ("older".equals(Thread.currentThread().getName())) return olderMono.get();
            return newerMono.get();
        });
        assertThat(clock).isNotNull();

        var olderEntered = new CountDownLatch(1);
        var releaseOlder = new CountDownLatch(1);
        var olderConn = mockConnection(RUN_A, "master", 1_700_000_001_000L);
        when(olderConn.server().time(TimeUnit.MILLISECONDS)).thenAnswer(invocation -> {
            olderEntered.countDown();
            assertThat(releaseOlder.await(5, TimeUnit.SECONDS)).isTrue();
            return 1_700_000_001_000L;
        });
        var newerConn = mockConnection(RUN_A, "master", 1_700_000_001_050L);

        var olderOutcome = new java.util.concurrent.atomic.AtomicReference<RedisMasterClock.Outcome>();
        Thread t1 = new Thread(() -> olderOutcome.set(sharedClock.sample(olderConn.connection())), "older");
        t1.start();
        assertThat(olderEntered.await(5, TimeUnit.SECONDS)).isTrue();

        var newerOutcome = sharedClock.sample(newerConn.connection());
        assertThat(newerOutcome.valid()).isTrue();
        releaseOlder.countDown();
        t1.join(5000);
        assertThat(olderOutcome.get().valid()).isTrue();

        // Next sample at 1_700_000_001_060ms (mono=1.06s) sees monotonic anchor at 1_700_000_001_050ms, not regressed.
        newerMono.set(1_060_000_000L);
        when(newerConn.server().time(TimeUnit.MILLISECONDS)).thenReturn(1_700_000_001_060L);
        assertThat(sharedClock.sample(newerConn.connection()).valid()).isTrue();
    }

    @Test
    void commandTimeoutDoesNotRetryLuaWriteAndClosesConnection() {
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2));
        var fixture = mockConnection(RUN_A, "master", 1_700_000_000_000L);
        when(fixture.scripting().eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class)))
                .thenThrow(new QueryTimeoutException("simulated command timeout"));

        var limiter = new RedisUserJobRateLimiter(fixture.factory(), clock, "local", 5, Duration.ofSeconds(60));
        assertThat(limiter.evaluate(9L, UUID.randomUUID()).decision()).isEqualTo(AiJobAdmission.Decision.UNAVAILABLE);
        verify(fixture.scripting(), times(1)).eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class));
        verify(fixture.connection(), times(1)).close();
    }

    @Test
    void rejectsInvalidConstructorBoundsAndMalformedLuaReply() {
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2));
        assertThatIllegalArgumentException().isThrownBy(() -> new RedisUserJobRateLimiter(null, clock, "BAD SCOPE", 5, Duration.ofSeconds(60)));
        assertThatIllegalArgumentException().isThrownBy(() -> new RedisUserJobRateLimiter(null, clock, "local", 0, Duration.ofSeconds(60)));
        assertThatIllegalArgumentException().isThrownBy(() -> new RedisUserJobRateLimiter(null, clock, "local", 5, Duration.ofMillis(500)));

        var fixture = mockConnection(RUN_A, "master", 1_700_000_000_000L);
        when(fixture.scripting().eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class), any(byte[].class)))
                .thenReturn(List.of(-1L, 0L));
        var limiter = new RedisUserJobRateLimiter(fixture.factory(), clock, "local", 5, Duration.ofSeconds(60));
        assertThat(limiter.evaluate(1L, UUID.randomUUID()).decision()).isEqualTo(AiJobAdmission.Decision.UNAVAILABLE);
    }

    private static MockFixture mockConnection(String runId, String role, long timeMs) {
        var factory = mock(RedisConnectionFactory.class);
        var connection = mock(RedisConnection.class);
        var server = mock(RedisServerCommands.class);
        var scripting = mock(RedisScriptingCommands.class);
        when(factory.getConnection()).thenReturn(connection);
        when(connection.isClosed()).thenReturn(false);
        when(connection.serverCommands()).thenReturn(server);
        when(connection.scriptingCommands()).thenReturn(scripting);
        var serverProps = new Properties();
        if (runId != null) serverProps.setProperty("run_id", runId);
        var replProps = new Properties();
        if (role != null) replProps.setProperty("role", role);
        when(server.info("server")).thenReturn(serverProps);
        when(server.info("replication")).thenReturn(replProps);
        when(server.time(TimeUnit.MILLISECONDS)).thenReturn(timeMs);
        return new MockFixture(factory, connection, server, scripting);
    }

    private record MockFixture(RedisConnectionFactory factory, RedisConnection connection,
                               RedisServerCommands server, RedisScriptingCommands scripting) {}
}
