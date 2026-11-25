package com.sharkat.aiagent.focusbuddy.redis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.ToxiproxyContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

@Testcontainers
class UserJobRateLimitIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDIS_IMAGE = System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");
    private static final String REDIS_PASSWORD = randomHex64();
    private static final String USER_PASSWORD = UUID.randomUUID().toString();
    private static final String SCOPE = "r3a1-" + UUID.randomUUID().toString().substring(0, 8);
    private static final int PROXY_PORT = 8666;
    private static final String SUGGEST_PATH = "/task-suggestions/jobs";
    private static final String CANDIDATE = """
            {"title":"Start small","steps":["Open document","Write first line"],"suggestedFirstStep":"Open document",
             "suggestedTimeboxSeconds":120,"reason":"Keep the first step tiny","evidenceRecordIds":[]}
            """;
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicInteger MODEL_REQUESTS = new AtomicInteger();
    private static final AtomicReference<Gate> PROVIDER_GATE = new AtomicReference<>();
    private static final AtomicReference<Runnable> BEFORE_SCRIPT = new AtomicReference<>();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK)
            .withDatabaseName("focusbuddy_r3a1_it")
            .withUsername("fb_r3a1_it")
            .withPassword(REDIS_PASSWORD);

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
            .withNetwork(NETWORK)
            .withNetworkAliases("redis")
            .withEnv("REDIS_PASSWORD", REDIS_PASSWORD)
            .withTmpFs(Map.of("/data", "rw"))
            .withCopyFileToContainer(MountableFile.forHostPath("../deploy/showcase/redis-entrypoint.sh"),
                    "/opt/focusbuddy/redis-entrypoint.sh")
            .withCommand("sh", "/opt/focusbuddy/redis-entrypoint.sh");

    @Container
    static final ToxiproxyContainer TOXIPROXY = loopback(new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0"))
            .withNetwork(NETWORK);

    private static JdbcTemplate jdbc;
    private static Proxy proxy;
    private static HttpServer provider;
    private static ExecutorService providerThreads;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void startFixtures() throws Exception {
        verifyMapping(POSTGRES, 5432);
        verifyMapping(TOXIPROXY, 8474);
        verifyMapping(TOXIPROXY, PROXY_PORT);
        var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), REDIS_PASSWORD);
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("focusbuddy_r3a1_it");
        assertThat(jdbc.queryForObject("SHOW server_version_num", Integer.class)).isBetween(160000, 169999);

        var v1To11 = Arrays.stream(new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql"))
                .filter(r -> r.getFilename().matches("V0(0[1-9]|1[01])__.*\\.sql"))
                .sorted(Comparator.comparing(org.springframework.core.io.Resource::getFilename))
                .toArray(org.springframework.core.io.Resource[]::new);
        assertThat(v1To11).hasSize(11);
        new ResourceDatabasePopulator(v1To11).execute(dataSource);

        // Seed a preexisting V011 job row to prove V012 preserves backwards compatibility.
        long legacyUser = jdbc.queryForObject(
                "INSERT INTO focusbuddy.app_user (display_name) VALUES ('V011 legacy owner') RETURNING id", Long.class);
        UUID legacyJob = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, input_digest,
                    send_intent_generation, send_intent_at, result, finished_at, result_expires_at)
                VALUES (?, ?, 'TASK_SUGGESTION', 'SUCCEEDED', 1, ?, 1, clock_timestamp(), CAST(? AS jsonb),
                    clock_timestamp(), clock_timestamp() + INTERVAL '7 days')
                """, legacyJob, legacyUser, new byte[32], CANDIDATE);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V012__ai_job_user_admission.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V013__ai_job_token_usage.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V014__ai_job_global_rate_limit.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V015__agent_chat_jobs.sql"),
                new ClassPathResource("db/focusbuddy/V016__agent_candidate_slots.sql"),
                new ClassPathResource("db/focusbuddy/V017__agent_task_confirmation_ledger.sql")).execute(dataSource);
        assertThat(jdbc.queryForObject(
                "SELECT user_admission_required FROM focusbuddy.ai_job WHERE id = ?", Boolean.class, legacyJob))
                .isFalse();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
        assertThat(redis("INFO", "server")).contains(
                REDIS_IMAGE.equals("redis:7.4.12-bookworm") ? "redis_version:7.4.12" : "redis_version:7.4.");
        proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474))
                .createProxy("r3a1-redis", "0.0.0.0:" + PROXY_PORT, "redis:6379");

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerThreads = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(providerThreads);
        provider.createContext("/", UserJobRateLimitIT::respondProvider);
        provider.start();

        app = startApp(true, "60s", "15s", false);
        assertThat(app.getBeansOfType(SessionRepository.class).values()).singleElement()
                .isInstanceOf(JdbcIndexedSessionRepository.class);
    }

    @AfterAll
    static void stopFixtures() {
        if (app != null) app.close();
        if (provider != null) provider.stop(0);
        if (providerThreads != null) providerThreads.shutdownNow();
    }

    @BeforeEach
    void resetState() throws Exception {
        var global = app.getBean(RedisGlobalModelRateLimiter.class);
        assertThat(app.getBean(GlobalModelRateLimiter.class)).isSameAs(global);
        redis("DEL", global.key(redisRunId()));
        MODEL_REQUESTS.set(0);
        PROVIDER_GATE.set(null);
        BEFORE_SCRIPT.set(null);
    }

    @Test
    void enforcesFiveNewJobsPerMinuteAcrossSuggestionAndScheduleWithUserIsolation() throws Exception {
        var userA = newUser(app);
        var userB = newUser(app);
        long taskA = createTask(userA);
        String dateA = "2035-12-01";
        var readyA = configureWindows(userA, dateA);
        String runId = redisRunId();

        // 3 task suggestions + 1 standard AI schedule + 1 feedback AI schedule = 5 jobs in window
        for (int i = 1; i <= 3; i++) {
            ok(userA.submitSuggestion("Suggestion quota item " + i, UUID.randomUUID()));
        }
        var standardSchedule = ok(userA.submitSchedule(dateA, scheduleCommand(readyA, "GENERATE").put("ai", true), UUID.randomUUID()));
        assertThat(json(standardSchedule).path("result").path("draft").path("source").asText()).isEqualTo("QWEN");
        var discarded = json(ok(userA.postSchedule(dateA, scheduleCommand(currentSchedule(userA, dateA), "DISCARD"))));
        long feedbackId = createNotStartedFeedback(userA, taskA);
        var feedbackSchedule = ok(userA.submitSchedule(dateA,
                scheduleCommand(discarded, "GENERATE").put("ai", true).put("feedbackEventId", feedbackId), UUID.randomUUID()));
        assertThat(json(feedbackSchedule).path("result").path("draft").path("source").asText()).isEqualTo("QWEN");
        var snapshotBeforeLimit = currentSchedule(userA, dateA);

        String keyA = rateKey(runId, userA.userId());
        assertThat(Long.parseLong(redis("ZCARD", keyA))).isEqualTo(5L);
        assertThat(Long.parseLong(redis("PTTL", keyA))).isBetween(1L, 60_000L);
        assertThat(MODEL_REQUESTS).hasValue(5);

        // 6th suggestion -> 429 USER_RATE_LIMITED
        UUID sixthSuggestion = UUID.randomUUID();
        error(userA.submitSuggestion("Sixth suggestion must fail", sixthSuggestion), 429, "USER_RATE_LIMITED");
        assertRejectedJob(userA, SUGGEST_PATH + "/" + sixthSuggestion, sixthSuggestion, "USER_RATE_LIMITED");
        assertThat(admissionRow(sixthSuggestion)).containsEntry("status", "REJECTED")
                .containsEntry("error_code", "USER_RATE_LIMITED");

        // 6th AI schedule -> 429 USER_RATE_LIMITED, zero model calls, NO rules fallback or draft overwrite
        UUID sixthSchedule = UUID.randomUUID();
        error(userA.submitSchedule(dateA,
                scheduleCommand(snapshotBeforeLimit, "GENERATE").put("ai", true).put("forceNew", true), sixthSchedule),
                429, "USER_RATE_LIMITED");
        assertRejectedJob(userA, "/schedule/jobs/" + sixthSchedule, sixthSchedule, "USER_RATE_LIMITED");
        assertThat(currentSchedule(userA, dateA)).isEqualTo(snapshotBeforeLimit);
        assertThat(Long.parseLong(redis("ZCARD", keyA))).isEqualTo(5L);
        assertThat(MODEL_REQUESTS).hasValue(5);

        // Different user B is completely unaffected
        ok(userB.submitSuggestion("User B independent quota", UUID.randomUUID()));
        assertThat(Long.parseLong(redis("ZCARD", rateKey(runId, userB.userId())))).isEqualTo(1L);
        assertThat(MODEL_REQUESTS).hasValue(6);

        // Rate-limited user A can still perform manual task CRUD, focus timer, rules schedule, and job reads
        long manualTask = createTask(userA);
        var started = ok(userA.write("POST", "/tasks/" + manualTask + "/sessions",
                "{\"durationSeconds\":300}", UUID.randomUUID().toString()));
        long sessionId = json(started).path("id").asLong();
        ok(userA.write("POST", "/sessions/" + sessionId + "/end", null));
        var rulesDraft = json(ok(userA.postSchedule(dateA,
                scheduleCommand(currentSchedule(userA, dateA), "GENERATE").put("ai", false))));
        assertThat(rulesDraft.path("draft").path("source").asText()).isEqualTo("RULES");
        assertThat(Long.parseLong(redis("ZCARD", keyA))).isEqualTo(5L);
        assertThat(MODEL_REQUESTS).hasValue(6);
    }

    @Test
    void concurrentBurstOfTenDistinctJobsAllowsExactlyFiveAndRejectsFive() throws Exception {
        try (var burstApp = startApp(true, "60s", "15s", true)) {
            var burstUser = newUser(burstApp);
            createTask(burstUser);
            List<String> dates = List.of("2035-12-11", "2035-12-12", "2035-12-13", "2035-12-14", "2035-12-15");
            Map<String, JsonNode> views = new HashMap<>();
            for (String d : dates) {
                views.put(d, configureWindows(burstUser, d));
            }

            var luaBarrier = new CyclicBarrier(10);
            BEFORE_SCRIPT.set(() -> {
                try {
                    luaBarrier.await(15, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });

            var clientBarrier = new CyclicBarrier(10);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<HttpResponse<String>>> futures = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    int index = i;
                    futures.add(pool.submit(() -> {
                        clientBarrier.await(10, TimeUnit.SECONDS);
                        return burstUser.submitSuggestion("Burst suggestion #" + index, UUID.randomUUID());
                    }));
                }
                for (int i = 0; i < 5; i++) {
                    String date = dates.get(i);
                    var cmd = scheduleCommand(views.get(date), "GENERATE").put("ai", true);
                    futures.add(pool.submit(() -> {
                        clientBarrier.await(10, TimeUnit.SECONDS);
                        return burstUser.submitSchedule(date, cmd, UUID.randomUUID());
                    }));
                }

                int okCount = 0;
                int rateLimitedCount = 0;
                for (var future : futures) {
                    var response = future.get(25, TimeUnit.SECONDS);
                    if (response.statusCode() == 200) {
                        okCount++;
                    } else {
                        error(response, 429, "USER_RATE_LIMITED");
                        rateLimitedCount++;
                    }
                }
                assertThat(okCount).isEqualTo(5);
                assertThat(rateLimitedCount).isEqualTo(5);
            } finally {
                BEFORE_SCRIPT.set(null);
            }

            assertThat(MODEL_REQUESTS).hasValue(5);
            String key = rateKey(redisRunId(), burstUser.userId());
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(5L);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM focusbuddy.ai_job WHERE user_id = ? AND status = 'SUCCEEDED'",
                    Integer.class, burstUser.userId())).isEqualTo(5);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM focusbuddy.ai_job WHERE user_id = ? AND status = 'REJECTED' AND error_code = 'USER_RATE_LIMITED' AND generation = 0",
                    Integer.class, burstUser.userId())).isEqualTo(5);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM focusbuddy.ai_job_user_admission WHERE user_id = ? AND status = 'APPROVED'",
                    Integer.class, burstUser.userId())).isEqualTo(5);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM focusbuddy.ai_job_user_admission WHERE user_id = ? AND status = 'REJECTED' AND error_code = 'USER_RATE_LIMITED'",
                    Integer.class, burstUser.userId())).isEqualTo(5);
        }
    }

    @Test
    void sixtySecondSlidingWindowBoundaryAndShortWindowRealExpiry() throws Exception {
        var user = newUser(app);
        String runId = redisRunId();
        String key = rateKey(runId, user.userId());
        List<UUID> jobIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID req = UUID.randomUUID();
            ok(user.submitSuggestion("Window item " + i, req));
            jobIds.add(jobId(req));
        }

        // Tighten TTL to 30s and confirm a rejected 6th call does NOT extend the valid TTL back to 60s.
        assertThat(redis("PEXPIRE", key, "30000")).isEqualTo("1");
        error(user.submitSuggestion("Rejected must not extend TTL", UUID.randomUUID()), 429, "USER_RATE_LIMITED");
        assertThat(Long.parseLong(redis("PTTL", key))).isBetween(1L, 30_000L);

        // Shift oldest entry to now - 59_000ms (still inside 60s window) -> still rejected
        long nowMs = redisTimeMs();
        redis("ZADD", key, Long.toString(nowMs - 59_000L), jobIds.getFirst().toString());
        error(user.submitSuggestion("Still inside 60s window", UUID.randomUUID()), 429, "USER_RATE_LIMITED");
        assertThat(MODEL_REQUESTS).hasValue(5);

        // Shift oldest entry to exact closed boundary (now - 60_000ms) -> slides out immediately
        long nowAtBoundary = redisTimeMs();
        redis("ZADD", key, Long.toString(nowAtBoundary - 60_000L), jobIds.getFirst().toString());
        UUID admitted = UUID.randomUUID();
        ok(user.submitSuggestion("Admitted at 60s boundary", admitted));
        assertThat(MODEL_REQUESTS).hasValue(6);
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(5L);
        assertThat(redis("ZSCORE", key, jobIds.getFirst().toString())).isEmpty();
        assertThat(redis("ZSCORE", key, jobId(admitted).toString())).isNotEmpty();

        // Real wall-clock Redis TIME sliding window & automatic key expiration with a 2s window
        try (var shortWindowApp = startApp(true, "2s", "15s", false)) {
            var shortUser = newUser(shortWindowApp);
            String shortKey = rateKey(runId, shortUser.userId());
            for (int i = 0; i < 5; i++) {
                ok(shortUser.submitSuggestion("Short window item " + i, UUID.randomUUID()));
            }
            error(shortUser.submitSuggestion("Short window 6th rejected", UUID.randomUUID()), 429, "USER_RATE_LIMITED");
            await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                    assertThat(shortUser.submitSuggestion("Short window recovered", UUID.randomUUID()).statusCode())
                            .isEqualTo(200));
            await().atMost(Duration.ofSeconds(6)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                    assertThat(redis("EXISTS", shortKey)).isEqualTo("0"));
        }
    }

    @Test
    void twentyConcurrentSameKeyRequestsAliasCoalescingAndQueriesConsumeQuotaOnce() throws Exception {
        var user = newUser(app);
        String key = rateKey(redisRunId(), user.userId());
        String input = "Coalesced rate-limit input";
        UUID original = UUID.randomUUID();
        UUID alias = UUID.randomUUID();

        var gate = holdProvider();
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            var barrier = new CyclicBarrier(20);
            var posts = IntStream.range(0, 20).mapToObj(i -> clients.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return user.submitSuggestion(input, original);
            })).toList();

            gate.awaitEntry();
            UUID activeJob = jobId(original);
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);

            // Different requestId with identical input coalesces without consuming another quota slot
            var aliasResponse = user.submitSuggestion(input, alias);
            assertThat(aliasResponse.statusCode()).isEqualTo(202);
            assertThat(json(aliasResponse).path("jobId").asText()).isEqualTo(activeJob.toString());
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);

            gate.release();
            int okResponses = 0;
            int acceptedResponses = 0;
            for (var post : posts) {
                int status = post.get(20, TimeUnit.SECONDS).statusCode();
                if (status == 200) okResponses++;
                else if (status == 202) acceptedResponses++;
                else throw new AssertionError("Unexpected HTTP status " + status);
            }
            assertThat(okResponses).isEqualTo(1);
            assertThat(acceptedResponses).isEqualTo(19);
        } finally {
            gate.release();
        }

        // Queries & same-key / alias replays never charge user quota
        ok(user.get(SUGGEST_PATH + "/" + original));
        ok(user.get(SUGGEST_PATH + "/" + alias));
        ok(user.submitSuggestion(input, original));
        ok(user.submitSuggestion(input, alias));
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
        assertThat(MODEL_REQUESTS).hasValue(1);

        // Explicit forceNew with a new key consumes a second slot
        UUID forced = UUID.randomUUID();
        ok(user.submitSuggestionJson(JSON.createObjectNode().put("description", input).put("forceNew", true).toString(), forced));
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(2L);
        assertThat(MODEL_REQUESTS).hasValue(2);
    }

    @Test
    void redisDisconnectRejectsNewPaidJobsWithoutScheduleFallbackWhileManualCrudFocusRulesAndReplayContinue() throws Exception {
        var user = newUser(app);
        createTask(user);
        String date = "2035-12-03";
        var rulesView = json(ok(user.postSchedule(date, scheduleCommand(configureWindows(user, date), "GENERATE").put("ai", false))));
        UUID completedSuggestion = UUID.randomUUID();
        ok(user.submitSuggestion("Completed before disconnect", completedSuggestion));
        String key = rateKey(redisRunId(), user.userId());
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
        assertThat(MODEL_REQUESTS).hasValue(1);

        UUID blockedSuggestion = UUID.randomUUID();
        UUID blockedSchedule = UUID.randomUUID();
        proxy.disable();
        try {
            error(user.submitSuggestion("Blocked while Redis down", blockedSuggestion), 503, "ADMISSION_UNAVAILABLE");
            assertRejectedJob(user, SUGGEST_PATH + "/" + blockedSuggestion, blockedSuggestion, "ADMISSION_UNAVAILABLE");

            error(user.submitSchedule(date, scheduleCommand(rulesView, "GENERATE").put("ai", true), blockedSchedule),
                    503, "ADMISSION_UNAVAILABLE");
            assertRejectedJob(user, "/schedule/jobs/" + blockedSchedule, blockedSchedule, "ADMISSION_UNAVAILABLE");
            assertThat(currentSchedule(user, date)).isEqualTo(rulesView);
            assertThat(MODEL_REQUESTS).hasValue(1);

            // Replays, manual CRUD, focus timer, and rules schedule continue working while Redis is cut
            ok(user.submitSuggestion("Completed before disconnect", completedSuggestion));
            ok(user.get(SUGGEST_PATH + "/" + completedSuggestion));
            long taskId = createTask(user);
            var session = ok(user.write("POST", "/tasks/" + taskId + "/sessions",
                    "{\"durationSeconds\":300}", UUID.randomUUID().toString()));
            ok(user.write("POST", "/sessions/" + json(session).path("id").asLong() + "/end", null));
            var rulesDuringOutage = json(ok(user.postSchedule(date,
                    scheduleCommand(currentSchedule(user, date), "GENERATE").put("ai", false))));
            assertThat(rulesDuringOutage.path("draft").path("source").asText()).isEqualTo("RULES");
            assertThat(MODEL_REQUESTS).hasValue(1);
        } finally {
            proxy.enable();
        }

        // After recovery, replaying rejected keys stays REJECTED without charging Redis; fresh key succeeds
        error(user.submitSuggestion("Blocked while Redis down", blockedSuggestion), 503, "ADMISSION_UNAVAILABLE");
        error(user.submitSchedule(date, scheduleCommand(rulesView, "GENERATE").put("ai", true), blockedSchedule),
                503, "ADMISSION_UNAVAILABLE");
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
        ok(user.submitSuggestion("Recovered fresh job", UUID.randomUUID()));
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(2L);
        assertThat(MODEL_REQUESTS).hasValue(2);
    }

    @Test
    void downstreamLatencyAfterTimeCausesAckLossLimitedQuotaLossZeroModelCallsAndNoDoubleCount() throws Exception {
        var user = newUser(app);
        String runId = redisRunId();
        String key = rateKey(runId, user.userId());
        var toxicRef = new AtomicReference<eu.rekawek.toxiproxy.model.toxic.Latency>();

        BEFORE_SCRIPT.set(() -> {
            try {
                toxicRef.set(proxy.toxics().latency("ack-loss", ToxicDirection.DOWNSTREAM, 1200));
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        });

        UUID lostAck = UUID.randomUUID();
        try {
            error(user.submitSuggestion("ACK lost after Lua write", lostAck), 503, "ADMISSION_UNAVAILABLE");
        } finally {
            BEFORE_SCRIPT.set(null);
            if (toxicRef.get() != null) toxicRef.get().remove();
        }

        UUID job = jobId(lostAck);
        assertRejectedJob(user, SUGGEST_PATH + "/" + lostAck, lostAck, "ADMISSION_UNAVAILABLE");
        assertThat(admissionRow(lostAck)).containsEntry("status", "REJECTED")
                .containsEntry("error_code", "ADMISSION_UNAVAILABLE");
        assertThat(MODEL_REQUESTS).hasValue(0);

        // Bypass Toxiproxy directly via container redis-cli: Lua DID commit the slot (Decision A finite loss).
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
        assertThat(redis("ZSCORE", key, job.toString())).isNotEmpty();

        // Replaying the same request key never double-counts Redis or triggers the model.
        error(user.submitSuggestion("ACK lost after Lua write", lostAck), 503, "ADMISSION_UNAVAILABLE");
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
        assertThat(MODEL_REQUESTS).hasValue(0);

        // A new key succeeds cleanly once latency toxic is removed.
        ok(user.submitSuggestion("Fresh job after ACK recovery", UUID.randomUUID()));
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(2L);
        assertThat(MODEL_REQUESTS).hasValue(1);
    }

    @Test
    void approvedButWorkerBusyStillCountsInUserWindowAndDbBlocksUnapprovedRunningAndExpiredApproval() throws Exception {
        var user = newUser(app);
        String key = rateKey(redisRunId(), user.userId());
        var workers = app.getBean("taskSuggestionWorkers", ExecutorService.class);
        var occupied = new CountDownLatch(2);
        var releaseWorkers = new CountDownLatch(1);
        var held = List.of(
                workers.submit(() -> { occupied.countDown(); return releaseWorkers.await(15, TimeUnit.SECONDS); }),
                workers.submit(() -> { occupied.countDown(); return releaseWorkers.await(15, TimeUnit.SECONDS); }));
        UUID busyReq = UUID.randomUUID();
        try {
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            error(user.submitSuggestion("Worker saturated after approval", busyReq), 503, "MODEL_BUSY");
        } finally {
            releaseWorkers.countDown();
            for (var task : held) assertThat(task.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertRejectedJob(user, SUGGEST_PATH + "/" + busyReq, busyReq, "MODEL_BUSY");
        assertThat(admissionRow(busyReq)).containsEntry("status", "APPROVED");
        assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
        assertThat(MODEL_REQUESTS).hasValue(0);

        // Direct DB guard: unapproved user_admission_required=true row cannot transition PENDING -> RUNNING.
        UUID unapproved = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, input_digest, coalescible, user_admission_required)
                VALUES (?, ?, 'TASK_SUGGESTION', 'PENDING', ?, false, true)
                """, unapproved, user.userId(), new byte[32]);
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE focusbuddy.ai_job SET status = 'RUNNING', generation = 1,
                    lease_until = clock_timestamp() + INTERVAL '60 seconds'
                WHERE id = ?
                """, unapproved)).isInstanceOf(DataIntegrityViolationException.class);

        // Stalled thread whose claim expired before approveUserAdmission cannot proceed to RUNNING or call model.
        UUID expiredDuringRedis = UUID.randomUUID();
        BEFORE_SCRIPT.set(() -> jdbc.update("""
                UPDATE focusbuddy.ai_job_user_admission SET expires_at = clock_timestamp() - INTERVAL '1 second'
                WHERE user_id = ? AND status = 'CLAIMED'
                """, user.userId()));
        try {
            error(user.submitSuggestion("Claim expired before PG approval", expiredDuringRedis), 503, "ADMISSION_EXPIRED");
        } finally {
            BEFORE_SCRIPT.set(null);
        }
        assertRejectedJob(user, SUGGEST_PATH + "/" + expiredDuringRedis, expiredDuringRedis, "ADMISSION_EXPIRED");
        assertThat(admissionRow(expiredDuringRedis)).containsEntry("status", "REJECTED")
                .containsEntry("error_code", "ADMISSION_EXPIRED");
        assertThat(MODEL_REQUESTS).hasValue(0);
    }

    @Test
    void postgresFailureAfterApprovalAndAfterRejectionPreventModelCallsAndSettleExpiredClaims() throws Exception {
        var user = newUser(app);
        String key = rateKey(redisRunId(), user.userId());

        jdbc.execute("""
                CREATE FUNCTION focusbuddy.r3a1_fail_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture PG failure'; END; $$
                """);
        try {
            // Case A: Redis approves (ZCARD=1), but PG fails persisting APPROVED.
            jdbc.execute("""
                    CREATE TRIGGER r3a1_fail_approve BEFORE UPDATE ON focusbuddy.ai_job_user_admission
                    FOR EACH ROW WHEN (NEW.status = 'APPROVED')
                    EXECUTE FUNCTION focusbuddy.r3a1_fail_write()
                    """);
            UUID failedApprove = UUID.randomUUID();
            error(user.submitSuggestion("PG fails on approve", failedApprove), 503, "STORAGE_UNAVAILABLE");
            assertThat(MODEL_REQUESTS).hasValue(0);
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
            assertThat(jobStatus(failedApprove)).isEqualTo("PENDING");
            assertThat(admissionRow(failedApprove)).containsEntry("status", "CLAIMED");

            // Drop trigger: before claim expires, replay returns 202 PENDING without charging Redis again.
            jdbc.execute("DROP TRIGGER r3a1_fail_approve ON focusbuddy.ai_job_user_admission");
            var stillPending = user.submitSuggestion("PG fails on approve", failedApprove);
            assertThat(stillPending.statusCode()).isEqualTo(202);
            assertThat(json(stillPending).path("status").asText()).isEqualTo("PENDING");
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
            assertThat(MODEL_REQUESTS).hasValue(0);

            // Once claim expires, read/replay settles both ai_job and ai_job_user_admission to REJECTED / ADMISSION_EXPIRED.
            jdbc.update("UPDATE focusbuddy.ai_job_user_admission SET expires_at = clock_timestamp() - INTERVAL '1 second' WHERE job_id = ?",
                    jobId(failedApprove));
            error(user.submitSuggestion("PG fails on approve", failedApprove), 503, "ADMISSION_EXPIRED");
            assertRejectedJob(user, SUGGEST_PATH + "/" + failedApprove, failedApprove, "ADMISSION_EXPIRED");
            assertThat(admissionRow(failedApprove)).containsEntry("status", "REJECTED")
                    .containsEntry("error_code", "ADMISSION_EXPIRED");
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(1L);
            assertThat(MODEL_REQUESTS).hasValue(0);

            // Case B: Fill remaining 4 slots to 5/5, then fail PG while persisting REJECTED for 6th job.
            for (int i = 0; i < 4; i++) {
                ok(user.submitSuggestion("Fill slot " + i, UUID.randomUUID()));
            }
            assertThat(Long.parseLong(redis("ZCARD", key))).isEqualTo(5L);
            assertThat(MODEL_REQUESTS).hasValue(4);

            jdbc.execute("""
                    CREATE TRIGGER r3a1_fail_reject BEFORE UPDATE ON focusbuddy.ai_job
                    FOR EACH ROW WHEN (NEW.status = 'REJECTED')
                    EXECUTE FUNCTION focusbuddy.r3a1_fail_write()
                    """);
            UUID failedReject = UUID.randomUUID();
            error(user.submitSuggestion("PG fails on reject", failedReject), 503, "STORAGE_UNAVAILABLE");
            assertThat(MODEL_REQUESTS).hasValue(4);
            assertThat(jobStatus(failedReject)).isEqualTo("PENDING");
            assertThat(admissionRow(failedReject)).containsEntry("status", "CLAIMED");

            jdbc.execute("DROP TRIGGER r3a1_fail_reject ON focusbuddy.ai_job");
            jdbc.update("UPDATE focusbuddy.ai_job_user_admission SET expires_at = clock_timestamp() - INTERVAL '1 second' WHERE job_id = ?",
                    jobId(failedReject));
            error(user.submitSuggestion("PG fails on reject", failedReject), 503, "ADMISSION_EXPIRED");
            assertRejectedJob(user, SUGGEST_PATH + "/" + failedReject, failedReject, "ADMISSION_EXPIRED");
            assertThat(admissionRow(failedReject)).containsEntry("status", "REJECTED")
                    .containsEntry("error_code", "ADMISSION_EXPIRED");
            assertThat(MODEL_REQUESTS).hasValue(4);
        } finally {
            jdbc.execute("DROP FUNCTION IF EXISTS focusbuddy.r3a1_fail_write() CASCADE");
        }
    }

    @Test
    void redisRestartResetsWindowFromZeroWhilePostgresReplaysDoNotConsumeQuota() throws Exception {
        var user = newUser(app);
        String oldRunId = redisRunId();
        UUID firstCompleted = UUID.randomUUID();
        ok(user.submitSuggestion("Pre-restart job 0", firstCompleted));
        for (int i = 1; i < 5; i++) {
            ok(user.submitSuggestion("Pre-restart job " + i, UUID.randomUUID()));
        }
        error(user.submitSuggestion("Pre-restart 6th blocked", UUID.randomUUID()), 429, "USER_RATE_LIMITED");
        assertThat(MODEL_REQUESTS).hasValue(5);

        REDIS.getDockerClient().restartContainerCmd(REDIS.getContainerId()).exec();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
        String newRunId = redisRunId();
        assertThat(newRunId).isNotEqualTo(oldRunId);
        String newKey = rateKey(newRunId, user.userId());

        // Replaying old succeeded PG job returns 200 OK and does NOT count against the fresh Redis window.
        ok(user.submitSuggestion("Pre-restart job 0", firstCompleted));
        ok(user.get(SUGGEST_PATH + "/" + firstCompleted));
        assertThat(redis("EXISTS", newKey)).isEqualTo("0");
        assertThat(MODEL_REQUESTS).hasValue(5);

        // Fresh empty window allows 5 new jobs and rejects the 6th.
        for (int i = 0; i < 5; i++) {
            ok(user.submitSuggestion("Post-restart job " + i, UUID.randomUUID()));
        }
        assertThat(Long.parseLong(redis("ZCARD", newKey))).isEqualTo(5L);
        assertThat(MODEL_REQUESTS).hasValue(10);
        error(user.submitSuggestion("Post-restart 6th blocked", UUID.randomUUID()), 429, "USER_RATE_LIMITED");
        assertThat(MODEL_REQUESTS).hasValue(10);
    }

    @Test
    void redisDisabledFailsClosedForNewPaidJobsWhileManualPathsAndReplaysWork() throws Exception {
        // Seed one succeeded job using the Redis-enabled app first.
        String username = "r3a1_noredis_" + UUID.randomUUID().toString().substring(0, 8);
        Browser.register(app, username);
        var withRedis = Browser.signIn(app, username);
        UUID existingReq = UUID.randomUUID();
        ok(withRedis.submitSuggestion("Seeded before disabling Redis", existingReq));
        assertThat(MODEL_REQUESTS).hasValue(1);

        try (var noRedisApp = startApp(false, "60s", "15s", false)) {
            assertThat(noRedisApp.getBeansOfType(SessionRepository.class).values()).singleElement()
                    .isInstanceOf(JdbcIndexedSessionRepository.class);
            var user = Browser.signIn(noRedisApp, username);
            createTask(user);
            String date = "2035-12-09";
            var ready = configureWindows(user, date);

            // New paid AI jobs fail closed with 503 ADMISSION_UNAVAILABLE and zero model calls.
            UUID blockedSuggestion = UUID.randomUUID();
            error(user.submitSuggestion("Blocked when Redis disabled", blockedSuggestion), 503, "ADMISSION_UNAVAILABLE");
            assertRejectedJob(user, SUGGEST_PATH + "/" + blockedSuggestion, blockedSuggestion, "ADMISSION_UNAVAILABLE");

            UUID blockedSchedule = UUID.randomUUID();
            error(user.submitSchedule(date, scheduleCommand(ready, "GENERATE").put("ai", true), blockedSchedule),
                    503, "ADMISSION_UNAVAILABLE");
            assertRejectedJob(user, "/schedule/jobs/" + blockedSchedule, blockedSchedule, "ADMISSION_UNAVAILABLE");
            assertThat(MODEL_REQUESTS).hasValue(1);

            // PG replay, GET, manual CRUD, and rules schedule continue working.
            ok(user.submitSuggestion("Seeded before disabling Redis", existingReq));
            ok(user.get(SUGGEST_PATH + "/" + existingReq));
            createTask(user);
            var latestReady = currentSchedule(user, date);
            var rules = json(ok(user.postSchedule(date, scheduleCommand(latestReady, "GENERATE").put("ai", false))));
            assertThat(rules.path("draft").path("source").asText()).isEqualTo("RULES");
            assertThat(MODEL_REQUESTS).hasValue(1);
        }
    }

    private static ConfigurableApplicationContext startApp(boolean redisEnabled, String window, String claimTtl,
                                                           boolean burstWorkers) {
        List<Class<?>> sources = new ArrayList<>();
        sources.add(FocusBuddyApplication.class);
        sources.add(LimiterHookConfiguration.class);
        if (burstWorkers) sources.add(BurstWorkerPoolConfiguration.class);
        List<String> args = new ArrayList<>(List.of(
                "--spring.config.location=classpath:/application.yml",
                "--spring.profiles.active=local",
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + REDIS_PASSWORD,
                "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false",
                "--focusbuddy.wechat.enabled=false",
                "--focusbuddy.redis.enabled=" + redisEnabled,
                "--spring.data.redis.host=" + TOXIPROXY.getHost(),
                "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(PROXY_PORT),
                "--spring.data.redis.password=" + REDIS_PASSWORD,
                "--spring.data.redis.connect-timeout=500ms",
                "--spring.data.redis.timeout=300ms",
                "--focusbuddy.schedule.qwen-enabled=true",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + provider.getAddress().getPort(),
                "--spring.ai.dashscope.chat.options.multi-model=false",
                "--focusbuddy.ai.task-suggestion-jobs.enabled=true",
                "--focusbuddy.ai.schedule-jobs.enabled=true",
                "--focusbuddy.ai.task-suggestion-jobs.redis-scope=" + SCOPE,
                "--focusbuddy.ai.user-rate-limit.redis-scope=" + SCOPE,
                "--focusbuddy.ai.user-rate-limit.window=" + window,
                "--focusbuddy.ai.user-rate-limit.claim-ttl=" + claimTtl));
        if (burstWorkers) args.add("--spring.main.allow-bean-definition-overriding=true");
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).run(args.toArray(String[]::new));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LimiterHookConfiguration {
        @Bean
        static BeanPostProcessor userRateLimiterScriptHook() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (!(bean instanceof RedisUserJobRateLimiter limiter)) return bean;
                    var spied = spy(limiter);
                    doAnswer(invocation -> {
                        Runnable hook = BEFORE_SCRIPT.get();
                        if (hook != null) hook.run();
                        return invocation.callRealMethod();
                    }).when(spied).beforeQuotaScript(anyLong(), any(), any());
                    return spied;
                }
            };
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BurstWorkerPoolConfiguration {
        // Only scales local worker concurrency for the 10-way burst test so 5 admitted jobs finish 200 OK without MODEL_BUSY.
        // RedisUserJobRateLimiter remains completely real and unmodified.
        @Primary
        @Bean(name = "taskSuggestionWorkers", destroyMethod = "shutdownNow")
        ExecutorService burstWorkers() {
            return Executors.newFixedThreadPool(6);
        }
    }

    private static void respondProvider(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode req = JSON.readTree(exchange.getRequestBody());
            MODEL_REQUESTS.incrementAndGet();
            Gate gate = PROVIDER_GATE.getAndSet(null);
            if (gate != null) gate.hold();
            var messages = req.path("input").path("messages");
            String lastContent = messages.size() > 0 ? messages.get(messages.size() - 1).path("content").asText() : "";
            String output = isSchedulePrompt(lastContent) ? buildScheduleOutput(lastContent) : CANDIDATE;
            byte[] body = JSON.writeValueAsBytes(Map.of(
                    "request_id", "fixture",
                    "output", Map.of("choices", List.of(Map.of(
                            "finish_reason", "stop",
                            "message", Map.of("role", "assistant", "content", output)))),
                    "usage", Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static boolean isSchedulePrompt(String content) {
        return content.startsWith("{") && content.contains("\"windows\"") && content.contains("\"order\"");
    }

    private static String buildScheduleOutput(String content) throws IOException {
        JsonNode input = JSON.readTree(content);
        var blocks = JSON.createArrayNode();
        var cursor = Instant.parse(input.path("windows").get(0).path("startsAt").asText());
        var earliest = Instant.parse(input.path("earliest").asText());
        if (earliest.isAfter(cursor)) cursor = earliest;
        for (var item : input.path("order")) {
            var ref = item.path("ref");
            boolean fixed = false;
            for (var block : input.path("fixed")) {
                if (ref.equals(block.path("ref"))) fixed = true;
            }
            if (fixed) continue;
            var end = cursor.plusSeconds(item.path("minutes").asLong() * 60);
            var block = blocks.addObject();
            block.set("taskId", ref.path("taskId"));
            block.set("stepId", ref.path("stepId"));
            block.put("startsAt", cursor.toString()).put("endsAt", end.toString());
            cursor = end;
        }
        return JSON.createObjectNode().set("blocks", blocks).toString();
    }

    private static Browser newUser(ConfigurableApplicationContext targetApp) throws Exception {
        String username = "r3a1_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Browser.register(targetApp, username);
        return Browser.signIn(targetApp, username);
    }

    private static long createTask(Browser user) throws Exception {
        var created = ok(user.write("POST", "/tasks", """
                {"title":"Read test notes","steps":["Open notes","Write one line"]}
                """, UUID.randomUUID().toString()));
        return json(created).path("id").asLong();
    }

    private static long createNotStartedFeedback(Browser user, long taskId) throws Exception {
        return json(ok(user.write("POST", "/tasks/" + taskId + "/feedback", "{\"reportedStarted\":false}")))
                .path("id").asLong();
    }

    private static JsonNode currentSchedule(Browser user, String date) throws Exception {
        return json(ok(user.get("/schedule/" + date + "?zone=UTC")));
    }

    private static JsonNode configureWindows(Browser user, String date) throws Exception {
        var cmd = scheduleCommand(currentSchedule(user, date), "WINDOWS");
        cmd.set("windows", JSON.readTree("[{\"startsAt\":\"" + date + "T09:00:00Z\",\"endsAt\":\"" + date + "T18:00:00Z\"}]"));
        return json(ok(user.postSchedule(date, cmd)));
    }

    private static ObjectNode scheduleCommand(JsonNode view, String action) {
        return JSON.createObjectNode()
                .put("action", action)
                .put("version", view.path("version").asLong())
                .put("basis", view.path("basis").asText())
                .put("zone", "UTC");
    }

    private static void assertRejectedJob(Browser user, String jobPath, UUID requestId, String errorCode) throws Exception {
        var body = json(ok(user.get(jobPath)));
        assertThat(body.path("status").asText()).isEqualTo("REJECTED");
        assertThat(body.path("errorCode").asText()).isEqualTo(errorCode);
        assertThat(body.path("result").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT generation FROM focusbuddy.ai_job WHERE id = ?", Long.class, jobId(requestId)))
                .isZero();
    }

    private static UUID jobId(UUID requestId) {
        return jdbc.queryForObject("SELECT job_id FROM focusbuddy.ai_job_request WHERE request_id = ?", UUID.class, requestId);
    }

    private static String jobStatus(UUID requestId) {
        return jdbc.queryForObject("SELECT status FROM focusbuddy.ai_job WHERE id = ?", String.class, jobId(requestId));
    }

    private static Map<String, Object> admissionRow(UUID requestId) {
        return jdbc.queryForMap("""
                SELECT a.status, a.error_code, a.redis_run_id, a.approved_at, a.expires_at
                FROM focusbuddy.ai_job_user_admission a
                JOIN focusbuddy.ai_job_request r ON r.job_id = a.job_id
                WHERE r.request_id = ?
                """, requestId);
    }

    private static String rateKey(String runId, long userId) {
        return "fb:rl:user:" + SCOPE + ":" + runId + ":" + userId;
    }

    private static String redisRunId() throws Exception {
        for (String line : redis("INFO", "server").split("\r?\n")) {
            if (line.startsWith("run_id:")) return line.substring("run_id:".length()).trim();
        }
        throw new AssertionError("Missing run_id from INFO server");
    }

    private static long redisTimeMs() throws Exception {
        String[] parts = redis("TIME").split("\r?\n");
        return Long.parseLong(parts[0].trim()) * 1000L + Long.parseLong(parts[1].trim()) / 1000L;
    }

    private static String redis(String... args) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("sh", "-ec", "REDISCLI_AUTH=\"$REDIS_PASSWORD\" exec redis-cli --raw \"$@\"", "sh"));
        command.addAll(List.of(args));
        var result = REDIS.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).as("redis-cli stderr: %s", result.getStderr()).isZero();
        return result.getStdout().stripTrailing();
    }

    private static Gate holdProvider() {
        var gate = new Gate();
        PROVIDER_GATE.set(gate);
        return gate;
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(200);
        return response;
    }

    private static void error(HttpResponse<String> response, int expectedStatus, String expectedCode) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(expectedStatus);
        assertThat(json(response).path("code").asText()).isEqualTo(expectedCode);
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

    private static String randomHex64() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void awaitEntry() throws InterruptedException {
            assertThat(entered.await(15, TimeUnit.SECONDS)).as("provider entered").isTrue();
        }

        void hold() throws IOException {
            entered.countDown();
            try {
                if (!released.await(20, TimeUnit.SECONDS)) throw new IOException("Gate timed out");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Gate interrupted", failure);
            }
        }

        void release() {
            released.countDown();
        }
    }

    private static final class Browser {
        private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        private final String base;
        private String cookie;
        private String csrf;
        private long id;

        private Browser(ConfigurableApplicationContext app) {
            int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
            this.base = "http://127.0.0.1:" + port + "/api/focusbuddy";
        }

        static void register(ConfigurableApplicationContext app, String username) throws Exception {
            jdbc.update("DELETE FROM focusbuddy.auth_rate_limit");
            var browser = new Browser(app);
            browser.refreshCsrf();
            assertThat(browser.send("POST", "/auth/register", credentials(username), browser.csrf).statusCode()).isEqualTo(204);
        }

        static Browser signIn(ConfigurableApplicationContext app, String username) throws Exception {
            var browser = new Browser(app);
            browser.refreshCsrf();
            assertThat(browser.send("POST", "/auth/login", credentials(username), browser.csrf).statusCode()).isEqualTo(204);
            browser.refreshCsrf();
            browser.id = json(browser.get("/me")).path("id").asLong();
            assertThat(browser.id).isPositive();
            return browser;
        }

        long userId() { return id; }

        HttpResponse<String> get(String path) throws Exception {
            return send("GET", path, null, null);
        }

        HttpResponse<String> write(String method, String path, String body, String... keys) throws Exception {
            return send(method, path, body, csrf, keys);
        }

        HttpResponse<String> submitSuggestion(String description, UUID requestId) throws Exception {
            return submitSuggestionJson(JSON.createObjectNode().put("description", description).toString(), requestId);
        }

        HttpResponse<String> submitSuggestionJson(String body, UUID requestId) throws Exception {
            return write("POST", SUGGEST_PATH, body, requestId.toString());
        }

        HttpResponse<String> postSchedule(String date, ObjectNode change) throws Exception {
            return write("POST", "/schedule/" + date, change.toString());
        }

        HttpResponse<String> submitSchedule(String date, ObjectNode change, UUID requestId) throws Exception {
            return write("POST", "/schedule/" + date, change.toString(), requestId.toString());
        }

        private void refreshCsrf() throws Exception {
            csrf = json(get("/auth/csrf")).path("token").asText();
            assertThat(csrf).isNotBlank();
        }

        private static String credentials(String username) {
            return JSON.createObjectNode().put("username", username).put("password", USER_PASSWORD).toString();
        }

        private HttpResponse<String> send(String method, String path, String body, String token, String... keys) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(35));
            if (cookie != null) builder.header("Cookie", cookie);
            if (token != null) builder.header("X-CSRF-TOKEN", token);
            if (body != null) builder.header("Content-Type", "application/json");
            for (String key : keys) builder.header("Idempotency-Key", key);
            var response = client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Set-Cookie").ifPresent(value -> cookie = value.split(";", 2)[0]);
            return response;
        }
    }
}
