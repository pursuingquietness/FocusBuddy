package com.sharkat.aiagent.focusbuddy.redis;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.connection.ReturnType;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Reason.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisGlobalModelRateLimiterTest {
    private static final String RUN_A = "a".repeat(40);
    private static final String RUN_B = "b".repeat(40);
    private static final long TIME = 1_700_000_000_000L;

    @Test
    void disabledRedisIsFailClosed() {
        var limiter = limiter(null, clock());
        assertDenied(limiter, GLOBAL_LIMITER_UNAVAILABLE);
        assertThat(limiter.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 0, 0, 1));
    }

    @Test
    void refusesBlockingAcquireFromAReactorNonBlockingThread() throws Exception {
        var fixture = new Fixture(RUN_A, List.of(1L, 2000L));
        var limiter = limiter(fixture.factory, clock());
        var result = new java.util.concurrent.CompletableFuture<Void>();
        reactor.core.scheduler.Schedulers.parallel().schedule(() -> {
            try {
                assertDenied(limiter, GLOBAL_LIMITER_UNAVAILABLE);
                result.complete(null);
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        result.get(3, TimeUnit.SECONDS);
        verifyNoInteractions(fixture.factory);
    }

    @Test
    void samplesSameConnectionAndUsesNativeEvalExactlyOnceOnMissingAck() {
        var fixture = new Fixture(RUN_A, List.of(1L, 2000L));
        when(fixture.script.eval(any(byte[].class), eq(ReturnType.MULTI), eq(1), any(byte[][].class)))
                .thenThrow(new QueryTimeoutException("test ACK lost"));
        var limiter = limiter(fixture.factory, clock());
        assertDenied(limiter, GLOBAL_LIMITER_UNAVAILABLE);
        var order = inOrder(fixture.server, fixture.script, fixture.connection);
        order.verify(fixture.server).info("server");
        order.verify(fixture.server).info("replication");
        order.verify(fixture.server).time(TimeUnit.MILLISECONDS);
        order.verify(fixture.script).eval(any(byte[].class), eq(ReturnType.MULTI), eq(1), any(byte[][].class));
        order.verify(fixture.connection).close();
        verify(fixture.script, times(1)).eval(any(byte[].class), eq(ReturnType.MULTI), eq(1), any(byte[][].class));
        assertThat(limiter.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 0, 0, 1));
    }

    @Test
    void checksKeyArgumentsAndClassifiesRejectionWithoutCreatingAPermit() {
        var fixture = new Fixture(RUN_A, List.of(0L, 0L));
        var limiter = limiter(fixture.factory, clock());
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> limiter.acquire(id)).isInstanceOfSatisfying(GlobalModelRateLimiter.Denied.class,
                failure -> assertThat(failure.reason()).isEqualTo(GLOBAL_RATE_LIMITED));
        verify(fixture.script).eval(any(byte[].class), eq(ReturnType.MULTI), eq(1),
                eq(bytes("fb:rl:qwen:test:" + RUN_A + ":attempts")), eq(bytes(TIME)),
                eq(bytes(60_000L)), eq(bytes(2000)), eq(bytes(30)), eq(bytes(id)));
        assertThat(limiter.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 0, 1, 0));
    }

    @Test
    void oneAtomicTerminalTransitionWinsAcrossSendAndCancellation() throws Exception {
        var fixture = new Fixture(RUN_A, List.of(1L, 2000L));
        var limiter = limiter(fixture.factory, clock());
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                try (var permit = limiter.acquire(UUID.randomUUID())) {
                    var write = workers.submit(() -> {
                        try {
                            permit.startSending();
                        } catch (GlobalModelRateLimiter.Denied denied) {
                            assertThat(denied.reason()).isEqualTo(GLOBAL_PERMIT_EXPIRED);
                        }
                    });
                    var cancel = workers.submit(permit::close);
                    write.get(2, TimeUnit.SECONDS);
                    cancel.get(2, TimeUnit.SECONDS);
                }
            }
        }
        var totals = limiter.counts();
        assertThat(totals.actualHttpSent() + totals.approvedUnsent()).isEqualTo(20);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> verify(fixture.connection, times(20)).close());
    }

    @Test
    void losingTheDedicatedConnectionDiscardsTheApprovalAndCountsItOnce() {
        var fixture = new Fixture(RUN_A, List.of(1L, 2000L));
        var limiter = limiter(fixture.factory, clock());
        try (var permit = limiter.acquire(UUID.randomUUID())) {
            fixture.open.set(false);
            assertThatThrownBy(permit::startSending).isInstanceOfSatisfying(GlobalModelRateLimiter.Denied.class,
                    failure -> assertThat(failure.reason()).isEqualTo(GLOBAL_LIMITER_UNAVAILABLE));
        }
        assertThat(limiter.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 1, 0, 0));
    }

    @Test
    void expiredApprovalAndExpiredReplayCannotDoubleCountAnAttempt() {
        var fixture = new Fixture(RUN_A, List.of(1L, 1L));
        long stale = System.nanoTime() - Duration.ofSeconds(1).toNanos();
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2), () -> stale);
        var limiter = limiter(fixture.factory, clock);
        assertDenied(limiter, GLOBAL_PERMIT_EXPIRED);
        when(fixture.script.eval(any(byte[].class), eq(ReturnType.MULTI), eq(1), any(byte[][].class)))
                .thenReturn(List.of(2L, 0L));
        assertDenied(limiter, GLOBAL_PERMIT_EXPIRED);
        assertThat(limiter.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 1, 0, 0));
    }

    @Test
    void lateOldRunIdCannotOverwriteNewAnchorEvenWithLaterMonotonicTimestamp() throws Exception {
        var millis = new AtomicLong(1000);
        var clock = new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2),
                () -> TimeUnit.MILLISECONDS.toNanos(millis.get()));
        var old = new Fixture(RUN_A, List.of(1L, 2000L));
        var restarted = new Fixture(RUN_B, List.of(1L, 2000L));
        assertThat(clock.sample(old.connection).valid()).isTrue();
        var began = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(old.server.time(TimeUnit.MILLISECONDS)).thenAnswer(call -> {
            began.countDown();
            assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            return TIME;
        });
        var stale = new AtomicReference<RedisMasterClock.Outcome>();
        var thread = Thread.ofVirtual().start(() -> stale.set(clock.sample(old.connection)));
        try {
            assertThat(began.await(3, TimeUnit.SECONDS)).isTrue();
            millis.set(1100);
            assertThat(clock.sample(restarted.connection).valid()).isTrue();
            millis.set(1200);
        } finally {
            release.countDown();
            thread.join(Duration.ofSeconds(3));
        }
        assertThat(stale.get().failure()).isEqualTo(RedisMasterClock.Failure.STALE_RUN_ID);
        assertThat(clock.sample(old.connection).failure()).isEqualTo(RedisMasterClock.Failure.STALE_RUN_ID);
        assertThat(clock.isCurrent(RUN_B)).isTrue();
    }

    private static void assertDenied(GlobalModelRateLimiter limiter, GlobalModelRateLimiter.Reason reason) {
        assertThatThrownBy(() -> limiter.acquire(UUID.randomUUID())).isInstanceOfSatisfying(GlobalModelRateLimiter.Denied.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

    private static RedisMasterClock clock() {
        return new RedisMasterClock(Duration.ofSeconds(5), Duration.ofSeconds(2));
    }

    private static RedisGlobalModelRateLimiter limiter(RedisConnectionFactory factory, RedisMasterClock clock) {
        return new RedisGlobalModelRateLimiter(factory, clock, "test", 30, Duration.ofSeconds(60), Duration.ofSeconds(2));
    }

    private static byte[] bytes(Object value) {
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static final class Fixture {
        final RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        final RedisConnection connection = mock(RedisConnection.class);
        final RedisServerCommands server = mock(RedisServerCommands.class);
        final RedisScriptingCommands script = mock(RedisScriptingCommands.class);
        final AtomicBoolean open = new AtomicBoolean(true);

        @SuppressWarnings("unchecked")
        Fixture(String runId, List<Long> reply) {
            when(factory.getConnection()).thenReturn(connection);
            when(connection.serverCommands()).thenReturn(server);
            when(connection.scriptingCommands()).thenReturn(script);
            var commands = (RedisAsyncCommands<byte[], byte[]>) mock(RedisAsyncCommands.class);
            var nativeConnection = (StatefulRedisConnection<byte[], byte[]>) mock(StatefulRedisConnection.class);
            when(connection.getNativeConnection()).thenReturn(commands);
            when(commands.getStatefulConnection()).thenReturn(nativeConnection);
            when(nativeConnection.isOpen()).thenAnswer(call -> open.get());
            when(nativeConnection.getOptions()).thenReturn(ClientOptions.builder().autoReconnect(false).build());
            var identity = new Properties();
            identity.setProperty("run_id", runId);
            var replication = new Properties();
            replication.setProperty("role", "master");
            when(server.info("server")).thenReturn(identity);
            when(server.info("replication")).thenReturn(replication);
            when(server.time(TimeUnit.MILLISECONDS)).thenReturn(TIME);
            when(script.eval(any(byte[].class), eq(ReturnType.MULTI), eq(1), any(byte[][].class))).thenReturn(reply);
        }
    }
}
