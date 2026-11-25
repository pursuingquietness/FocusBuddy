package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter;
import com.sharkat.aiagent.focusbuddy.redis.RedisGlobalModelRateLimiter;
import com.sharkat.aiagent.focusbuddy.redis.RedisMasterClock;
import com.sharkat.aiagent.focusbuddy.redis.RedisReadinessProbe;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisScriptingCommands;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.web.client.RestClientResponseException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.ToxiproxyContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Reason.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Testcontainers
class GlobalModelRateLimitIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Network NETWORK = Network.newNetwork();
    private static final String PASSWORD = java.util.HexFormat.of().formatHex(new java.security.SecureRandom().generateSeed(32));
    private static final String REDIS_IMAGE = System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");
    private static final String SCOPE = "r3b1-" + PASSWORD.substring(0, 8);
    private static final int PROXY_PORT = 8666;
    private static final String SUGGEST = "/task-suggestions/jobs";
    private static final String CHAT = "{\"message\":\"Help me start reading\"}";
    private static final String CANDIDATE = """
            {"title":"Start small","steps":["Open document","Write first line"],"suggestedFirstStep":"Open document",
             "suggestedTimeboxSeconds":120,"reason":"Keep the first step tiny","evidenceRecordIds":[]}
            """;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK).withDatabaseName("focusbuddy_r3b1_it").withUsername("fb_r3b1_it").withPassword(PASSWORD);
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
            .withNetwork(NETWORK).withNetworkAliases("redis").withEnv("REDIS_PASSWORD", PASSWORD)
            .withTmpFs(Map.of("/data", "rw"))
            .withCopyFileToContainer(MountableFile.forHostPath("../deploy/showcase/redis-entrypoint.sh"),
                    "/opt/focusbuddy/redis-entrypoint.sh")
            .withCommand("sh", "/opt/focusbuddy/redis-entrypoint.sh");
    @Container
    static final ToxiproxyContainer TOXIPROXY = loopback(new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0"))
            .withNetwork(NETWORK);

    private static final AtomicInteger HTTP_CALLS = new AtomicInteger();
    private static final AtomicReference<Reply> REPLY = new AtomicReference<>();
    private static JdbcTemplate jdbc;
    private static ConfigurableApplicationContext appA;
    private static ConfigurableApplicationContext appB;
    private static RedisGlobalModelRateLimiter limiterA;
    private static RedisGlobalModelRateLimiter limiterB;
    private static Proxy proxy;
    private static HttpServer qwen;
    private static ExecutorService qwenThreads;
    private static UUID fromV011;
    private static UUID fromV012;

    @BeforeAll
    static void start() throws Exception {
        verifyMapping(POSTGRES, 5432);
        verifyMapping(TOXIPROXY, 8474);
        verifyMapping(TOXIPROXY, PROXY_PORT);
        var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), PASSWORD);
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("focusbuddy_r3b1_it");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class)).isBetween(160000, 169999);
        var migrations = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        Arrays.sort(migrations, Comparator.comparing(Resource::getFilename));
        assertThat(migrations).hasSize(17);
        new ResourceDatabasePopulator(Arrays.copyOfRange(migrations, 0, 11)).execute(dataSource);
        long legacyUser = jdbc.queryForObject("INSERT INTO focusbuddy.app_user (display_name) VALUES ('Legacy owner') RETURNING id",
                Long.class);
        fromV011 = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, error_code, finished_at)
                VALUES (?, ?, 'TASK_SUGGESTION', 'FAILED', 1, 'MODEL_NOT_SENT', clock_timestamp())
                """, fromV011, legacyUser);
        new ResourceDatabasePopulator(migrations[11], migrations[12]).execute(dataSource);
        fromV012 = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, error_code, finished_at, user_admission_required)
                VALUES (?, ?, 'TASK_SUGGESTION', 'REJECTED', 0, 'USER_RATE_LIMITED', clock_timestamp(), TRUE)
                """, fromV012, legacyUser);
        new ResourceDatabasePopulator(migrations[13], migrations[14], migrations[15], migrations[16]).execute(dataSource);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
        if (REDIS_IMAGE.equals("redis:7.4.12-bookworm")) assertThat(redis("INFO", "server")).contains("redis_version:7.4.12");
        proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474))
                .createProxy("global-model", "0.0.0.0:" + PROXY_PORT, "redis:6379");
        qwen = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        qwenThreads = Executors.newVirtualThreadPerTaskExecutor();
        qwen.setExecutor(qwenThreads);
        qwen.createContext("/", exchange -> {
            try (exchange) {
                HTTP_CALLS.incrementAndGet();
                REPLY.get().send(exchange);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        qwen.start();
        appA = app();
        appB = app();
        limiterA = realLimiter(appA);
        limiterB = realLimiter(appB);
    }

    @AfterAll
    static void stop() {
        if (appB != null) appB.close();
        if (appA != null) appA.close();
        if (qwen != null) qwen.stop(0);
        if (qwenThreads != null) qwenThreads.shutdownNow();
    }

    @BeforeEach
    void reset() throws Exception {
        redis("DEL", globalKey());
        HTTP_CALLS.set(0);
        REPLY.set(GlobalModelRateLimitIT::normalReply);
    }

    @Test
    void migrationRetainsV011AndV012RowsAndOtherConstraints() {
        assertThat(jobCode(fromV011)).isEqualTo("MODEL_NOT_SENT");
        assertThat(jobCode(fromV012)).isEqualTo("USER_RATE_LIMITED");
        assertThat(jdbc.queryForObject("select user_admission_required from focusbuddy.ai_job where id = ?", Boolean.class, fromV011))
                .isFalse();
        assertThatThrownBy(() -> jdbc.update("update focusbuddy.ai_job set error_code = 'GLOBAL_RATE_LIMITED' where id = ?", fromV012))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("update focusbuddy.ai_job set provider_outcome = 'NOT_SENT' where id = ?", fromV011))
                .isInstanceOf(DataIntegrityViolationException.class);
        for (var code : GlobalModelRateLimiter.Reason.values()) {
            jdbc.update("update focusbuddy.ai_job set error_code = ? where id = ?", code.name(), fromV011);
            assertThat(jobCode(fromV011)).isEqualTo(code.name());
        }
        jdbc.update("update focusbuddy.ai_job set error_code = 'MODEL_NOT_SENT' where id = ?", fromV011);
    }

    @Test
    void twoInstancesShareThirtyActualHttpCallsAcrossChatSuggestionAndSchedule() throws Exception {
        var a = new Browser(appA);
        var b = new Browser(appB);
        a.task();
        b.task();
        String date = "2035-12-10";
        var scheduleA = a.scheduleWithWindows(date);
        var scheduleB = b.scheduleWithWindows(date);
        ok(a.suggest("Read the notes", UUID.randomUUID()));
        var draft = ok(a.schedule(date, scheduleA, UUID.randomUUID()));
        assertThat(draft.at("/result/draft/source").asText()).isEqualTo("QWEN");
        for (int i = 0; i < 28; i++) ok((i % 2 == 0 ? a : b).post("/chat", CHAT));
        assertThat(HTTP_CALLS).hasValue(30);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("30");

        error(b.post("/chat", CHAT), 429, "GLOBAL_RATE_LIMITED");
        var denied = UUID.randomUUID();
        error(b.suggest("A different task", denied), 429, "GLOBAL_RATE_LIMITED");
        assertSuggestionNotSent(denied, "GLOBAL_RATE_LIMITED");
        assertRulesFallback(ok(b.schedule(date, scheduleB, UUID.randomUUID())), "GLOBAL_RATE_LIMITED");
        assertThat(HTTP_CALLS).hasValue(30);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void agentRoundOneTakesSlotThirtyAndRoundTwoIsRejected(boolean streaming) throws Exception {
        var browser = new Browser(appB);
        fill(limiterA, 29);
        var before = limiterB.counts();
        REPLY.set(exchange -> {
            exchange.getRequestBody().readAllBytes();
            var call = Map.of("id", "read-preference", "type", "function",
                    "function", Map.of("name", "get_user_preferences", "arguments", "{}"));
            var body = completion("tool_calls", Map.of("role", "assistant", "content", "", "tool_calls", List.of(call)));
            if (streaming) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                writeSse(exchange.getResponseBody(), body);
                writeSse(exchange.getResponseBody(), "[DONE]");
            } else sendJson(exchange, 200, body);
        });
        if (streaming) {
            var response = browser.post("/chat/stream", CHAT);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("event: tool", "get_user_preferences", "event: app_error", "GLOBAL_RATE_LIMITED")
                    .doesNotContain("event: done");
        } else error(browser.post("/chat", CHAT), 429, "GLOBAL_RATE_LIMITED");
        assertThat(HTTP_CALLS).hasValue(1);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("30");
        assertThat(limiterB.counts().actualHttpSent() - before.actualHttpSent()).isEqualTo(1);
        assertThat(limiterB.counts().rateLimitedRejected() - before.rateLimitedRejected()).isEqualTo(1);
        assertIdle(appB);
    }

    @Test
    void globalRejectionKeepsUserQuotaAndFeedbackSchedulePersistsRules() throws Exception {
        var user = new Browser(appA);
        long task = user.task();
        String date = "2035-12-12";
        var schedule = user.scheduleWithWindows(date);
        long feedback = ok(user.post("/tasks/" + task + "/feedback", "{\"reportedStarted\":false}")).path("id").asLong();
        fill(limiterB, 30);
        var request = UUID.randomUUID();
        schedule.put("feedbackEventId", feedback);
        var fallback = ok(user.schedule(date, schedule, request));
        assertRulesFallback(fallback, "GLOBAL_RATE_LIMITED");
        assertThat(fallback.at("/result/draft/feedback").isNull()).isFalse();
        for (int i = 0; i < 4; i++) {
            var id = UUID.randomUUID();
            error(user.suggest("Denied task " + i, id), 429, "GLOBAL_RATE_LIMITED");
            assertSuggestionNotSent(id, "GLOBAL_RATE_LIMITED");
        }
        var rejectedBefore = limiterA.counts().rateLimitedRejected();
        error(user.suggest("Sixth new user job", UUID.randomUUID()), 429, "USER_RATE_LIMITED");
        assertThat(limiterA.counts().rateLimitedRejected()).isEqualTo(rejectedBefore);
        assertThat(redis("ZCARD", "fb:rl:user:" + SCOPE + ":" + runId() + ":" + user.id)).isEqualTo("5");
        assertThat(redis("ZCARD", globalKey())).isEqualTo("30");
        assertThat(HTTP_CALLS).hasValue(0);
        assertThat(ok(user.schedule(date, schedule, request))).isEqualTo(fallback);
    }

    @Test
    void concurrentInstancesCannotOverbookTheLastTwoSlots() throws Exception {
        fill(limiterA, 28);
        var ready = new CountDownLatch(6);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 6; i++) {
                var limiter = i % 2 == 0 ? limiterA : limiterB;
                attempts.add(workers.submit(() -> {
                    ready.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    try (var ignored = limiter.acquire(UUID.randomUUID())) {
                        return true;
                    } catch (GlobalModelRateLimiter.Denied rejected) {
                        assertThat(rejected.reason()).isEqualTo(GLOBAL_RATE_LIMITED);
                        return false;
                    }
                }));
            }
            try {
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            int granted = 0;
            for (var attempt : attempts) if (attempt.get(5, TimeUnit.SECONDS)) granted++;
            assertThat(granted).isEqualTo(2);
        }
        assertThat(redis("ZCARD", globalKey())).isEqualTo("30");
    }

    @Test
    void slidingBoundaryRetentionAndDuplicateAttemptAreExact() throws Exception {
        String key = globalKey();
        UUID id = UUID.randomUUID();
        try (var permit = limiterA.acquire(id); var replay = limiterB.acquire(id)) {
            assertThat(replay.remainingNanos()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(2).toNanos());
            assertThat(redis("ZCARD", key)).isEqualTo("1");
            assertThat(Long.parseLong(redis("PTTL", key))).isBetween(59_000L, 62_000L);
            long score = Long.parseLong(redis("ZSCORE", key, id.toString()));
            assertThat(Long.parseLong(redis("PEXPIRETIME", key))).isGreaterThanOrEqualTo(score + 60_000);
        }
        await().atMost(Duration.ofSeconds(4)).until(() -> redisTime() >= Long.parseLong(redis("ZSCORE", key, id.toString())));
        denied(() -> limiterB.acquire(id), GLOBAL_PERMIT_EXPIRED);
        fill(limiterA, 29);
        String expiry = redis("PEXPIRETIME", key);
        denied(() -> limiterB.acquire(UUID.randomUUID()), GLOBAL_RATE_LIMITED);
        assertThat(redis("PEXPIRETIME", key)).isEqualTo(expiry);

        // Pin two scores one millisecond apart relative to the real TIME sampled externally by the test.
        long now = redisTime();
        redis("ZADD", key, Long.toString(now - 60_000), "exact", Long.toString(now - 59_999), "inside");
        try (var script = getClass().getResourceAsStream("/redis/focusbuddy/global-model-rate-limit.lua")) {
            assertThat(script).isNotNull();
            var lua = new String(script.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(redis("EVAL", lua, "1", key, Long.toString(now), "60000", "2000", "30", UUID.randomUUID().toString()))
                    .startsWith("0");
        }
        assertThat(redis("ZSCORE", key, "exact")).isEmpty();
        assertThat(redis("ZSCORE", key, "inside")).isNotEmpty();
    }

    @Test
    void explicitRetryUsesOnePermitPerActualExchangeAndConnectFailureCountsUnsent() throws Exception {
        var transport = appB.getBean(QwenCallTransport.class);
        var client = transport.restClient().defaultStatusHandler(QwenCallTransport.sanitizedHttpErrors()).build();
        REPLY.set(exchange -> sendJson(exchange, HTTP_CALLS.get() == 1 ? 429 : 200, "{\"ok\":true}"));
        var before = limiterB.counts();
        var retry = RetryTemplate.builder().maxAttempts(2).retryOn(RestClientResponseException.class).build();
        String received = retry.execute(ctx -> client.post().uri(providerUrl()).body("{}").retrieve().body(String.class));
        assertThat(received).isEqualTo("{\"ok\":true}");
        assertThat(HTTP_CALLS).hasValue(2);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("2");
        assertThat(limiterB.counts().actualHttpSent() - before.actualHttpSent()).isEqualTo(2);

        int closedPort;
        try (var socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        assertThatThrownBy(() -> client.post().uri("http://127.0.0.1:" + closedPort).body("{}").retrieve().body(String.class))
                .isInstanceOf(org.springframework.web.client.ResourceAccessException.class);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("3");
        assertThat(limiterB.counts().approvedUnsent() - before.approvedUnsent()).isEqualTo(1);
        assertThat(HTTP_CALLS).hasValue(2);
    }

    @Test
    void redisCutRejectsAgentAndRestartInvalidatesPermitFromOtherInstance() throws Exception {
        var browser = new Browser(appA);
        String previousRun = runId();
        var clockA = appA.getBean(RedisMasterClock.class);
        proxy.disable();
        try {
            error(browser.post("/chat", CHAT), 503, "GLOBAL_LIMITER_UNAVAILABLE");
            var sse = browser.post("/chat/stream", CHAT);
            assertThat(sse.body()).contains("event: app_error", "GLOBAL_LIMITER_UNAVAILABLE");
        } finally {
            proxy.enable();
        }
        assertThat(HTTP_CALLS).hasValue(0);
        awaitProxy(appA);
        try (var old = limiterA.acquire(UUID.randomUUID())) {
            REDIS.getDockerClient().restartContainerCmd(REDIS.getContainerId()).exec();
            await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
            assertThat(runId()).isNotEqualTo(previousRun);
            assertThat(redis("ZCARD", globalKey())).isEqualTo("0");
            awaitProxy(appB);
            fill(limiterB, 1);
            assertThat(clockA.isCurrent(previousRun)).isTrue();
            denied(old::startSending, GLOBAL_LIMITER_UNAVAILABLE);
        }
        ok(browser.post("/chat", CHAT));
        assertThat(HTTP_CALLS).hasValue(1);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("2");
    }

    @Test
    void delayedEvalAckIsNeverRetriedAndAnExpiredApprovalNeverReachesQwen() throws Exception {
        var injected = new EvalDelay(appA.getBean(RedisConnectionFactory.class));
        var clock = appA.getBean(RedisMasterClock.class);
        var slow = new RedisGlobalModelRateLimiter(injected.factory(), clock, SCOPE, 30,
                Duration.ofSeconds(60), Duration.ofSeconds(2));
        var id = UUID.randomUUID();
        injected.delayMs = 1200;
        try {
            denied(() -> slow.acquire(id), GLOBAL_LIMITER_UNAVAILABLE);
        } finally {
            injected.clear();
        }
        assertThat(injected.attempts).hasValue(1);
        assertThat(redis("ZSCORE", globalKey(), id.toString())).isNotEmpty();
        assertThat(slow.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 0, 0, 1));

        var shortWindow = new RedisGlobalModelRateLimiter(injected.factory(), clock, SCOPE, 30,
                Duration.ofSeconds(60), Duration.ofMillis(20));
        injected.delayMs = 100;
        try (var transport = new QwenCallTransport(JSON, shortWindow)) {
            var call = transport.restClient().build();
            try {
                denied(() -> call.post().uri(providerUrl()).body("{}").retrieve().body(String.class), GLOBAL_PERMIT_EXPIRED);
            } finally {
                injected.clear();
            }
        }
        assertThat(injected.attempts).hasValue(2);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("2");
        assertThat(shortWindow.counts()).isEqualTo(new RedisGlobalModelRateLimiter.Counts(0, 1, 0, 0));
        assertThat(HTTP_CALLS).hasValue(0);
    }

    @Test
    void cancellingSseClosesProviderAndReleasesWorkerWithoutRefundingSend() throws Exception {
        var browser = new Browser(appB);
        var disconnected = new CountDownLatch(1);
        REPLY.set(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                writeSse(output, completion("null", Map.of("role", "assistant", "content", "{\"reply\":\"preview")));
                byte[] heartbeat = (": " + " ".repeat(4096) + "\n\n").getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 80; i++) {
                    Thread.sleep(75);
                    output.write(heartbeat);
                    output.flush();
                }
            } catch (IOException closed) {
                disconnected.countDown();
            }
        });
        var before = limiterB.counts();
        try (var input = browser.stream(CHAT);
             var lines = new java.io.BufferedReader(new java.io.InputStreamReader(input, StandardCharsets.UTF_8))) {
            assertThat(lines.lines().takeWhile(line -> !line.equals("event: delta")).toList())
                    .noneMatch(line -> line.equals("event: app_error"));
            assertThat(lines.readLine()).contains("preview");
        }
        assertThat(disconnected.await(6, TimeUnit.SECONDS)).isTrue();
        assertIdle(appB);
        assertThat(redis("ZCARD", globalKey())).isEqualTo("1");
        assertThat(limiterB.counts().actualHttpSent() - before.actualHttpSent()).isEqualTo(1);
        assertThat(HTTP_CALLS).hasValue(1);
    }

    private static ConfigurableApplicationContext app() {
        return new SpringApplicationBuilder(FocusBuddyApplication.class).run(
                "--spring.config.location=classpath:/application.yml", "--spring.profiles.active=local",
                "--server.port=0", "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(), "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + PASSWORD, "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false", "--focusbuddy.wechat.enabled=false", "--focusbuddy.redis.enabled=true",
                "--spring.data.redis.host=" + TOXIPROXY.getHost(),
                "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(PROXY_PORT), "--spring.data.redis.password=" + PASSWORD,
                "--spring.data.redis.timeout=350ms",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=" + providerUrl(), "--spring.ai.dashscope.chat.options.multi-model=false",
                "--focusbuddy.schedule.qwen-enabled=true", "--focusbuddy.ai.schedule-jobs.enabled=true",
                "--focusbuddy.ai.task-suggestion-jobs.enabled=true", "--focusbuddy.ai.task-suggestion-jobs.redis-scope=" + SCOPE,
                "--focusbuddy.ai.user-rate-limit.redis-scope=" + SCOPE);
    }

    private static RedisGlobalModelRateLimiter realLimiter(ConfigurableApplicationContext app) {
        assertThat(app.getBeansOfType(SessionRepository.class).values()).singleElement()
                .isInstanceOf(JdbcIndexedSessionRepository.class);
        assertThat(app.getBeansOfType(GlobalModelRateLimiter.class).values()).singleElement()
                .isExactlyInstanceOf(RedisGlobalModelRateLimiter.class);
        return app.getBean(RedisGlobalModelRateLimiter.class);
    }

    private static void assertIdle(ConfigurableApplicationContext app) {
        var workers = app.getBean("focusBuddyAgentWorkers", ThreadPoolExecutor.class);
        await().atMost(Duration.ofSeconds(3)).until(() -> workers.getActiveCount() == 0);
    }

    private static void awaitProxy(ConfigurableApplicationContext app) {
        var probe = app.getBean(RedisReadinessProbe.class);
        await().atMost(Duration.ofSeconds(8)).until(() -> probe.check() == RedisReadinessProbe.Status.UP);
    }

    private static void fill(RedisGlobalModelRateLimiter limiter, int count) {
        for (int i = 0; i < count; i++) limiter.acquire(UUID.randomUUID()).close();
    }

    private static void denied(org.assertj.core.api.ThrowableAssert.ThrowingCallable attempt, GlobalModelRateLimiter.Reason expected) {
        assertThatThrownBy(attempt).satisfies(failure -> {
            var denied = GlobalModelRateLimiter.Denied.find(failure);
            assertThat(denied).isNotNull();
            assertThat(denied.reason()).isEqualTo(expected);
        });
    }

    private static String jobCode(UUID id) {
        return jdbc.queryForObject("select error_code from focusbuddy.ai_job where id = ?", String.class, id);
    }

    private static void assertSuggestionNotSent(UUID request, String code) {
        assertThat(jdbc.queryForMap("""
                SELECT j.status, j.error_code, j.send_intent_generation, u.usage_status, u.provider_outcome
                FROM focusbuddy.ai_job_request r JOIN focusbuddy.ai_job j ON j.id = r.job_id
                JOIN focusbuddy.ai_job_usage_round u ON j.id = u.job_id WHERE r.request_id = ?
                """, request)).containsEntry("status", "FAILED").containsEntry("error_code", code)
                .containsEntry("send_intent_generation", 1L).containsEntry("usage_status", "NOT_SENT")
                .containsEntry("provider_outcome", "NOT_SENT");
    }

    private static void assertRulesFallback(JsonNode job, String reason) {
        assertThat(job.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(job.at("/result/fallbackReason").asText()).isEqualTo(reason);
        assertThat(job.at("/result/draft/source").asText()).isEqualTo("RULES");
        assertThat(jdbc.queryForMap("""
                SELECT provider_outcome, result_source, send_intent_generation, user_admission_approved_at
                FROM focusbuddy.ai_job WHERE id = ?
                """, UUID.fromString(job.path("jobId").asText())))
                .containsEntry("provider_outcome", "NOT_SENT").containsEntry("result_source", "RULES")
                .containsEntry("send_intent_generation", 1L).hasEntrySatisfying("user_admission_approved_at", value ->
                        assertThat(value).isNotNull());
    }

    private static String providerUrl() { return "http://127.0.0.1:" + qwen.getAddress().getPort(); }

    private static void normalReply(HttpExchange exchange) throws IOException {
        var request = JSON.readTree(exchange.getRequestBody());
        var messages = request.path("input").path("messages");
        String input = messages.get(messages.size() - 1).path("content").asText();
        String instructions = messages.get(0).path("content").asText();
        String output = instructions.contains("你只生成待确认的每日排程") ? scheduleReply(input)
                : instructions.contains("suggestedFirstStep") ? CANDIDATE : AgentContextFixtures.output("Open the notes.");
        sendJson(exchange, 200, completion("stop", Map.of("role", "assistant", "content", output)));
    }

    private static String scheduleReply(String input) throws IOException {
        var context = JSON.readTree(input);
        var earliest = Instant.parse(context.path("earliest").asText());
        var cursor = Instant.parse(context.path("windows").get(0).path("startsAt").asText());
        if (cursor.isBefore(earliest)) cursor = earliest;
        var blocks = JSON.createArrayNode();
        for (var item : context.path("order")) {
            var end = cursor.plusSeconds(item.path("minutes").asLong() * 60);
            var block = blocks.addObject().put("startsAt", cursor.toString()).put("endsAt", end.toString());
            block.set("taskId", item.at("/ref/taskId"));
            block.set("stepId", item.at("/ref/stepId"));
            cursor = end;
        }
        return JSON.createObjectNode().set("blocks", blocks).toString();
    }

    private static String completion(String finish, Map<String, ?> message) throws IOException {
        return JSON.writeValueAsString(Map.of("request_id", "fake", "output",
                Map.of("choices", List.of(Map.of("finish_reason", finish, "message", message))),
                "usage", Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void writeSse(OutputStream out, String payload) throws IOException {
        out.write(("data: " + payload + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static JsonNode ok(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void error(HttpResponse<String> response, int status, String code) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).path("code").asText()).isEqualTo(code);
    }

    private static long redisTime() throws Exception {
        String[] time = redis("TIME").split("\\R");
        return Long.parseLong(time[0]) * 1000 + Long.parseLong(time[1]) / 1000;
    }

    private static String runId() throws Exception {
        return redis("INFO", "server").lines().filter(line -> line.startsWith("run_id:")).findFirst().orElseThrow()
                .substring("run_id:".length());
    }

    private static String globalKey() throws Exception { return limiterA.key(runId()); }

    private static String redis(String... args) throws Exception {
        var command = new ArrayList<>(List.of("sh", "-ec", "REDISCLI_AUTH=\"$REDIS_PASSWORD\" exec redis-cli --raw \"$@\"", "sh"));
        command.addAll(List.of(args));
        var result = REDIS.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).as("redis-cli stderr: %s", result.getStderr()).isZero();
        return result.getStdout().stripTrailing();
    }

    private static <T extends GenericContainer<?>> T loopback(T container) {
        container.withCreateContainerCmdModifier(cmd -> {
            var ports = new Ports();
            for (var exposed : cmd.getExposedPorts()) ports.bind(exposed, Ports.Binding.bindIp("127.0.0.1"));
            cmd.getHostConfig().withPortBindings(ports);
        });
        return container;
    }

    private static void verifyMapping(GenericContainer<?> container, int port) {
        assertThat(container.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(container.getMappedPort(port)).isNotIn(5432, 15432, 6379, 16379);
        assertThat(container.getContainerInfo().getNetworkSettings().getPorts().getBindings())
                .anySatisfy((exposed, bindings) -> {
                    assertThat(exposed.getPort()).isEqualTo(port);
                    assertThat(bindings).singleElement().satisfies(binding ->
                            assertThat(binding.getHostIp()).isEqualTo("127.0.0.1"));
                });
    }

    @FunctionalInterface
    private interface Reply { void send(HttpExchange exchange) throws IOException, InterruptedException; }

    private static final class EvalDelay {
        private final RedisConnectionFactory delegate;
        private final AtomicInteger attempts = new AtomicInteger();
        private int delayMs;

        EvalDelay(RedisConnectionFactory delegate) { this.delegate = delegate; }

        RedisConnectionFactory factory() {
            var factory = mock(RedisConnectionFactory.class);
            when(factory.getConnection()).thenAnswer(invocation -> {
                RedisConnection physical = delegate.getConnection();
                var commands = physical.scriptingCommands();
                var scripting = mock(RedisScriptingCommands.class, delegatesTo(commands));
                doAnswer(call -> {
                    assertThat(Schedulers.isInNonBlockingThread()).isFalse();
                    attempts.incrementAndGet();
                    proxy.toxics().latency("eval-ack", ToxicDirection.DOWNSTREAM, delayMs);
                    return commands.eval(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                            (byte[][]) call.getRawArguments()[3]);
                }).when(scripting).eval(any(byte[].class), eq(ReturnType.MULTI), eq(1), any(byte[][].class));
                var decorated = mock(RedisConnection.class, delegatesTo(physical));
                doReturn(scripting).when(decorated).scriptingCommands();
                return decorated;
            });
            return factory;
        }

        void clear() throws IOException { proxy.toxics().get("eval-ack").remove(); }
    }

    private static final class Browser {
        private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        private final String base;
        private final long id;
        private String cookie;
        private String csrf;

        Browser(ConfigurableApplicationContext app) throws Exception {
            int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
            base = "http://127.0.0.1:" + port + "/api/focusbuddy";
            String username = "limit_" + UUID.randomUUID().toString().substring(0, 8);
            var credentials = JSON.createObjectNode().put("username", username).put("password", UUID.randomUUID().toString());
            jdbc.update("DELETE FROM focusbuddy.auth_rate_limit");
            refreshCsrf();
            var registration = post("/auth/register", credentials.toString());
            assertThat(registration.statusCode()).as("Fixture registration %s", registration.body()).isEqualTo(204);
            cookie = null;
            refreshCsrf();
            var login = post("/auth/login", credentials.toString());
            assertThat(login.statusCode()).as("Fixture login %s", login.body()).isEqualTo(204);
            refreshCsrf();
            id = ok(get("/me")).path("id").asLong();
            assertThat(id).isPositive();
        }

        private void refreshCsrf() throws Exception {
            csrf = ok(get("/auth/csrf")).path("token").asText();
            assertThat(csrf).isNotBlank();
        }

        long task() throws Exception {
            return ok(post("/tasks", """
                    {"title":"Read test notes","steps":["Open notes","Write one line"]}
                    """, UUID.randomUUID())).path("id").asLong();
        }

        ObjectNode scheduleWithWindows(String date) throws Exception {
            var current = ok(get("/schedule/" + date + "?zone=UTC"));
            var windows = change(current, "WINDOWS");
            windows.putArray("windows").addObject().put("startsAt", date + "T09:00:00Z").put("endsAt", date + "T18:00:00Z");
            return change(ok(post("/schedule/" + date, windows.toString())), "GENERATE").put("ai", true);
        }

        private ObjectNode change(JsonNode view, String action) {
            return JSON.createObjectNode().put("action", action).put("version", view.path("version").asLong())
                    .put("basis", view.path("basis").asText()).put("zone", "UTC");
        }

        HttpResponse<String> suggest(String description, UUID id) throws Exception {
            return post(SUGGEST, JSON.createObjectNode().put("description", description).toString(), id);
        }

        HttpResponse<String> schedule(String date, ObjectNode input, UUID id) throws Exception {
            return post("/schedule/" + date, input.toString(), id);
        }

        HttpResponse<String> get(String path) throws Exception {
            return send(request(path).GET());
        }

        HttpResponse<String> post(String path, String body, UUID... keys) throws Exception {
            var request = postRequest(path, body);
            for (var key : keys) request.header("Idempotency-Key", key.toString());
            return send(request);
        }

        java.io.InputStream stream(String body) throws Exception {
            var response = client.send(postRequest("/chat/stream", body).build(), HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            return response.body();
        }

        private HttpRequest.Builder postRequest(String path, String body) {
            return request(path).header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        }

        private HttpRequest.Builder request(String path) {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(35));
            if (cookie != null) request.header("Cookie", cookie);
            return request;
        }

        private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Set-Cookie").ifPresent(value -> cookie = value.split(";", 2)[0]);
            return response;
        }
    }
}
