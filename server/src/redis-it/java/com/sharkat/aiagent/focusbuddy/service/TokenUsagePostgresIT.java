package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.CallSummary;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.Failure;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.SummaryStatus;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TokenUsagePostgresIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDIS_IMAGE = System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");
    private static final String REDIS_PASSWORD = randomHex64();
    private static final String USER_PASSWORD = UUID.randomUUID().toString();
    private static final String SCOPE = "r3a2-" + UUID.randomUUID().toString().substring(0, 8);
    private static final int PROXY_PORT = 8666;
    private static final String SUGGEST_PATH = "/task-suggestions/jobs";
    private static final String CANDIDATE = """
            {"title":"Start small","steps":["Open notes","Write first line"],"suggestedFirstStep":"Open notes",
             "suggestedTimeboxSeconds":120,"reason":"Keep the first step tiny","evidenceRecordIds":[]}
            """;
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicReference<ProviderBehavior> PROVIDER_BEHAVIOR = new AtomicReference<>();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK)
            .withDatabaseName("focusbuddy_r3a2_it")
            .withUsername("fb_r3a2_it")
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
    private static AiJobUsageService usageService;

    @BeforeAll
    static void startFixtures() throws Exception {
        verifyMapping(POSTGRES, 5432);
        verifyMapping(TOXIPROXY, 8474);
        verifyMapping(TOXIPROXY, PROXY_PORT);
        var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), REDIS_PASSWORD);
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("focusbuddy_r3a2_it");
        assertThat(jdbc.queryForObject("SHOW server_version_num", Integer.class)).isBetween(160000, 169999);

        var migrations = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        assertThat(migrations).hasSize(15);
        Arrays.sort(migrations, Comparator.comparing(org.springframework.core.io.Resource::getFilename));
        new ResourceDatabasePopulator(migrations).execute(dataSource);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
        assertThat(redis("INFO", "server")).contains(
                REDIS_IMAGE.equals("redis:7.4.12-bookworm") ? "redis_version:7.4.12" : "redis_version:7.4.");
        proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474))
                .createProxy("r3a2-redis", "0.0.0.0:" + PROXY_PORT, "redis:6379");
        assertThat(proxy).isNotNull();

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerThreads = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(providerThreads);
        provider.createContext("/", exchange -> {
            try (exchange) {
                PROVIDER_BEHAVIOR.get().handle(exchange);
            }
        });
        provider.start();

        app = startApp(provider.getAddress().getPort());
        assertThat(app.getBeansOfType(SessionRepository.class).values()).singleElement()
                .isInstanceOf(JdbcIndexedSessionRepository.class);
        usageService = app.getBean(AiJobUsageService.class);
    }

    @AfterAll
    static void stopFixtures() {
        if (app != null) app.close();
        if (provider != null) provider.stop(0);
        if (providerThreads != null) providerThreads.shutdownNow();
    }

    @BeforeEach
    void resetProvider() {
        PROVIDER_BEHAVIOR.set(usageReply(120, 80, 200));
    }

    @Test
    void recordsActualUsageForSuggestionAndScheduleWithoutStoringSensitiveContent() throws Exception {
        var user = newUser(app);
        createTask(user);
        String date = "2035-12-10";
        var ready = configureWindows(user, date);

        UUID suggestionReq = UUID.randomUUID();
        String secretPromptSentinel = "PRIVATE_USER_SECRET_TEXT_9981";
        PROVIDER_BEHAVIOR.set(usageReply(120, 80, 200));
        ok(user.submitSuggestion(secretPromptSentinel, suggestionReq));

        UUID suggestionJob = jobId(suggestionReq);
        var suggestionSummary = usageService.findSummary(user.userId(), suggestionJob).orElseThrow();
        assertThat(suggestionSummary.usageStatus()).isEqualTo(SummaryStatus.ACTUAL);
        assertThat(suggestionSummary.actualPromptTokens()).isEqualTo(120);
        assertThat(suggestionSummary.actualCompletionTokens()).isEqualTo(80);
        assertThat(suggestionSummary.actualTotalTokens()).isEqualTo(200);
        assertThat(suggestionSummary.estimatedTotalTokens()).isZero();
        assertThat(suggestionSummary.totalRounds()).isEqualTo(1);
        assertThat(suggestionSummary.actualRounds()).isEqualTo(1);
        assertThat(suggestionSummary.missingRounds()).isZero();

        UUID scheduleReq = UUID.randomUUID();
        PROVIDER_BEHAVIOR.set(usageReply(300, 150, 450));
        var sched = json(ok(user.submitSchedule(date, scheduleCommand(ready, "GENERATE").put("ai", true), scheduleReq)));
        assertThat(sched.path("result").path("draft").path("source").asText()).isEqualTo("QWEN");

        var scheduleSummary = usageService.findSummary(user.userId(), jobId(scheduleReq)).orElseThrow();
        assertThat(scheduleSummary.usageStatus()).isEqualTo(SummaryStatus.ACTUAL);
        assertThat(scheduleSummary.actualPromptTokens()).isEqualTo(300);
        assertThat(scheduleSummary.actualCompletionTokens()).isEqualTo(150);
        assertThat(scheduleSummary.actualTotalTokens()).isEqualTo(450);
        assertThat(scheduleSummary.estimatedTotalTokens()).isZero();

        // Confirm no column in usage tables stores user prompt/output text.
        List<String> roundCols = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'focusbuddy' AND table_name IN ('ai_job_usage_round', 'ai_job_usage_summary')
                """, String.class);
        assertThat(roundCols).doesNotContain("prompt", "content", "reply", "output", "message", "arguments");
    }

    @Test
    void disconnectAndReadTimeoutWithNoRealHistoryRecordUnknownSynchronously() throws Exception {
        var user = newUser(app);

        // Upstream disconnect with no real history -> UNKNOWN immediately on HTTP return (zero sleep).
        PROVIDER_BEHAVIOR.set(HttpExchange::close);
        UUID disconnectedReq = UUID.randomUUID();
        error(user.submitSuggestion("Disconnect without history", disconnectedReq), 502, "PROVIDER_OUTCOME_UNKNOWN");
        var disconnectedSummary = usageService.findSummary(user.userId(), jobId(disconnectedReq)).orElseThrow();
        assertThat(disconnectedSummary.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(disconnectedSummary.actualTotalTokens()).isZero();
        assertThat(disconnectedSummary.estimatedTotalTokens()).isZero();
        assertThat(disconnectedSummary.estimateSampleCount()).isZero();
        assertThat(disconnectedSummary.missingRounds()).isEqualTo(1);

        // Read timeout with no real history -> UNKNOWN immediately on HTTP return (zero sleep).
        var releaseHang = new CountDownLatch(1);
        PROVIDER_BEHAVIOR.set(exchange -> {
            exchange.getRequestBody().readAllBytes();
            try { releaseHang.await(30, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        UUID timedOutReq = UUID.randomUUID();
        try {
            error(user.submitSuggestion("Read timeout without history", timedOutReq), 502, "PROVIDER_OUTCOME_UNKNOWN");
        } finally {
            releaseHang.countDown();
        }
        var timeoutSummary = usageService.findSummary(user.userId(), jobId(timedOutReq)).orElseThrow();
        assertThat(timeoutSummary.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(timeoutSummary.estimatedTotalTokens()).isZero();
        assertThat(timeoutSummary.missingRounds()).isEqualTo(1);
    }

    @Test
    void estimatesOnceFromSameUserSameOperationCompleteActualsExcludingEstimatesAndHalfFinishedJobs() throws Exception {
        var user = newUser(app);
        createTask(user);
        String date = "2035-12-11";
        var ready = configureWindows(user, date);

        // 2 complete actual TASK_SUGGESTION jobs: 400 and 600 -> avg = 500
        PROVIDER_BEHAVIOR.set(usageReply(250, 150, 400));
        ok(user.submitSuggestion("Actual history 1", UUID.randomUUID()));
        PROVIDER_BEHAVIOR.set(usageReply(350, 250, 600));
        ok(user.submitSuggestion("Actual history 2", UUID.randomUUID()));

        // Seed a half-finished job (Round 1 ACTUAL 100 + Round 2 NOT_SENT -> total_rounds=2, actual_rounds=1).
        // Must NOT pollute the historical average!
        UUID halfJob = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "MODEL_NOT_SENT");
        usageService.recordRound(user.userId(), halfJob, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 60, 40, 100, "reported"));
        usageService.recordRound(user.userId(), halfJob, Operation.TASK_SUGGESTION,
                new CallSummary(2, "qwen3.8-flash", ProviderOutcome.NOT_SENT, Failure.CONNECT_FAILED, null, null, null, "unknown"));
        var halfSummary = usageService.finalizeJob(user.userId(), halfJob, Operation.TASK_SUGGESTION).orElseThrow();
        assertThat(halfSummary.usageStatus()).isEqualTo(SummaryStatus.ACTUAL);
        assertThat(halfSummary.totalRounds()).isEqualTo(2);
        assertThat(halfSummary.actualRounds()).isEqualTo(1);

        // 3rd suggestion disconnects -> ESTIMATED = 500 (samples=2, excluding halfJob 100)
        PROVIDER_BEHAVIOR.set(HttpExchange::close);
        UUID estReq1 = UUID.randomUUID();
        error(user.submitSuggestion("Disconnected suggestion 1", estReq1), 502, "PROVIDER_OUTCOME_UNKNOWN");
        var est1 = usageService.findSummary(user.userId(), jobId(estReq1)).orElseThrow();
        assertThat(est1.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(est1.actualTotalTokens()).isZero();
        assertThat(est1.estimatedTotalTokens()).isEqualTo(500);
        assertThat(est1.estimateBaselineTokens()).isEqualTo(500);
        assertThat(est1.estimateSampleCount()).isEqualTo(2);

        // 4th suggestion succeeds with 800 tokens -> complete actual avg = (400 + 600 + 800) / 3 = 600
        PROVIDER_BEHAVIOR.set(usageReply(500, 300, 800));
        ok(user.submitSuggestion("Actual history 3", UUID.randomUUID()));

        // 5th suggestion disconnects -> ESTIMATED = 600 (samples=3; previous ESTIMATED 500 did NOT enter average!)
        PROVIDER_BEHAVIOR.set(HttpExchange::close);
        UUID estReq2 = UUID.randomUUID();
        error(user.submitSuggestion("Disconnected suggestion 2", estReq2), 502, "PROVIDER_OUTCOME_UNKNOWN");
        var est2 = usageService.findSummary(user.userId(), jobId(estReq2)).orElseThrow();
        assertThat(est2.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(est2.estimatedTotalTokens()).isEqualTo(600);
        assertThat(est2.estimateBaselineTokens()).isEqualTo(600);
        assertThat(est2.estimateSampleCount()).isEqualTo(3);

        // Same user's SCHEDULE_GENERATE disconnect (zero schedule history) -> UNKNOWN (operation isolation).
        UUID schedDisconnectJob = seedJob(user.userId(), Operation.SCHEDULE_GENERATE, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        var schedUnknown = usageService.recordRoundAndFinalize(user.userId(), schedDisconnectJob, Operation.SCHEDULE_GENERATE,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, null, "unknown"))
                .orElseThrow();
        assertThat(schedUnknown.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(schedUnknown.estimatedTotalTokens()).isZero();
        assertThat(ready).isNotNull();
    }

    @Test
    void isolatesHistoricalAveragesAndUsageAccessAcrossUsers() throws Exception {
        var userA = newUser(app);
        var userB = newUser(app);

        UUID jobA = seedJob(userA.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
        usageService.recordRoundAndFinalize(userA.userId(), jobA, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 300, 200, 500, "reported"));

        // User B disconnects -> must NOT see User A's 500-token average.
        PROVIDER_BEHAVIOR.set(HttpExchange::close);
        UUID reqB = UUID.randomUUID();
        error(userB.submitSuggestion("User B isolated disconnect", reqB), 502, "PROVIDER_OUTCOME_UNKNOWN");
        var summaryB = usageService.findSummary(userB.userId(), jobId(reqB)).orElseThrow();
        assertThat(summaryB.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(summaryB.estimatedTotalTokens()).isZero();

        // Cross-user read & late-receipt update are denied / no-op, and DB FK blocks cross-user insert.
        assertThat(usageService.findSummary(userB.userId(), jobA)).isEmpty();
        assertThat(usageService.recordLateActualUsage(userB.userId(), jobA, Operation.TASK_SUGGESTION, 1, 10, 10, 20))
                .isEmpty();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO focusbuddy.ai_job_usage_round (job_id, round, user_id, operation, provider_outcome, usage_status)
                VALUES (?, 2, ?, 'TASK_SUGGESTION', 'NOT_SENT', 'NOT_SENT')
                """, jobA, userB.userId())).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void multiRoundPriorActualWithMissingRoundsAndZeroFloorClampAndPartialReplacement() throws Exception {
        var user = newUser(app);
        UUID hist = seedJob(user.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
        usageService.recordRoundAndFinalize(user.userId(), hist, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 600, 400, 1000, "reported"));

        // Multi-round: Round 1 actual 300 + Round 2 disconnect + Round 3 timeout -> estimated = max(0, 1000 - 300) = 700
        UUID multiJob = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        usageService.recordRound(user.userId(), multiJob, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 100, 200, 300, "reported"));
        usageService.recordRound(user.userId(), multiJob, Operation.TASK_SUGGESTION,
                new CallSummary(2, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, null, "unknown"));
        usageService.recordRound(user.userId(), multiJob, Operation.TASK_SUGGESTION,
                new CallSummary(3, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.READ_IDLE_TIMEOUT, null, null, null, "unknown"));
        var multiSummary = usageService.finalizeJob(user.userId(), multiJob, Operation.TASK_SUGGESTION).orElseThrow();
        assertThat(multiSummary.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(multiSummary.actualTotalTokens()).isEqualTo(300);
        assertThat(multiSummary.estimatedTotalTokens()).isEqualTo(700);
        assertThat(multiSummary.estimateBaselineTokens()).isEqualTo(1000);
        assertThat(multiSummary.actualRounds()).isEqualTo(1);
        assertThat(multiSummary.missingRounds()).isEqualTo(2);

        // Prior actual (1200) > historical avg (1000) -> estimated clamps cleanly at 0.
        UUID clampJob = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        usageService.recordRound(user.userId(), clampJob, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 500, 700, 1200, "reported"));
        usageService.recordRound(user.userId(), clampJob, Operation.TASK_SUGGESTION,
                new CallSummary(2, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, null, "unknown"));
        var clampSummary = usageService.finalizeJob(user.userId(), clampJob, Operation.TASK_SUGGESTION).orElseThrow();
        assertThat(clampSummary.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(clampSummary.actualTotalTokens()).isEqualTo(1200);
        assertThat(clampSummary.estimatedTotalTokens()).isZero();

        // PARTIAL round (only prompt_tokens=100) then late actual (100, 80, 180) -> never double-counted.
        UUID partialPromptJob = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        var partialPromptEst = usageService.recordRoundAndFinalize(user.userId(), partialPromptJob, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, 100, null, null, "partial"))
                .orElseThrow();
        assertThat(partialPromptEst.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(partialPromptEst.actualTotalTokens()).isEqualTo(100);
        assertThat(partialPromptEst.estimatedTotalTokens()).isEqualTo(900);
        assertThat(partialPromptEst.missingRounds()).isEqualTo(1);

        var replacedPartialPrompt = usageService.recordLateActualUsage(
                user.userId(), partialPromptJob, Operation.TASK_SUGGESTION, 1, 100, 80, 180).orElseThrow();
        assertThat(replacedPartialPrompt.usageStatus()).isEqualTo(SummaryStatus.ACTUAL);
        assertThat(replacedPartialPrompt.actualTotalTokens()).isEqualTo(180);
        assertThat(replacedPartialPrompt.estimatedTotalTokens()).isZero();
        assertThat(replacedPartialPrompt.missingRounds()).isZero();
        assertThat(replacedPartialPrompt.estimateReplaced()).isTrue();

        // PARTIAL round (only total_tokens=150): user now has 2 complete actuals (1000 and late-completed 180 -> avg=590).
        UUID partialTotalJob = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        var partialTotalEst = usageService.recordRoundAndFinalize(user.userId(), partialTotalJob, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, 150, "partial"))
                .orElseThrow();
        assertThat(partialTotalEst.actualTotalTokens()).isEqualTo(150);
        assertThat(partialTotalEst.estimateBaselineTokens()).isEqualTo(590);
        assertThat(partialTotalEst.estimateSampleCount()).isEqualTo(2);
        assertThat(partialTotalEst.estimatedTotalTokens()).isEqualTo(440);

        var replacedPartialTotal = usageService.recordLateActualUsage(
                user.userId(), partialTotalJob, Operation.TASK_SUGGESTION, 1, 100, 50, 150).orElseThrow();
        assertThat(replacedPartialTotal.usageStatus()).isEqualTo(SummaryStatus.ACTUAL);
        assertThat(replacedPartialTotal.actualPromptTokens()).isEqualTo(100);
        assertThat(replacedPartialTotal.actualCompletionTokens()).isEqualTo(50);
        assertThat(replacedPartialTotal.actualTotalTokens()).isEqualTo(150);
        assertThat(replacedPartialTotal.estimatedTotalTokens()).isZero();
        assertThat(replacedPartialTotal.estimateReplaced()).isTrue();
    }

    @Test
    void confirmedNotSentAndHttp429WithoutUsageNeverEstimate() throws Exception {
        var user = newUser(app);
        UUID hist = seedJob(user.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
        usageService.recordRoundAndFinalize(user.userId(), hist, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 300, 200, 500, "reported"));

        // 1) Saturated worker -> MODEL_BUSY (NOT_SENT) -> NOT_SENT, estimated=0
        var workers = app.getBean("taskSuggestionWorkers", ExecutorService.class);
        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var held = List.of(
                workers.submit(() -> { occupied.countDown(); return release.await(15, TimeUnit.SECONDS); }),
                workers.submit(() -> { occupied.countDown(); return release.await(15, TimeUnit.SECONDS); }));
        UUID busyReq = UUID.randomUUID();
        try {
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            error(user.submitSuggestion("Worker busy not sent", busyReq), 503, "MODEL_BUSY");
        } finally {
            release.countDown();
            for (var task : held) assertThat(task.get(5, TimeUnit.SECONDS)).isTrue();
        }
        var busySummary = usageService.findSummary(user.userId(), jobId(busyReq)).orElseThrow();
        assertThat(busySummary.usageStatus()).isEqualTo(SummaryStatus.NOT_SENT);
        assertThat(busySummary.estimatedTotalTokens()).isZero();

        // 2) HTTP 429 error response without usage -> RESPONSE_OBSERVED + HTTP_RATE_LIMITED -> UNKNOWN (not estimated)
        PROVIDER_BEHAVIOR.set(exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"code\":\"Throttling\",\"message\":\"Too many requests\"}".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(429, body.length);
            exchange.getResponseBody().write(body);
        });
        UUID rateLimited429Req = UUID.randomUUID();
        error(user.submitSuggestion("Upstream HTTP 429", rateLimited429Req), 502, "MODEL_UNAVAILABLE");
        var summary429 = usageService.findSummary(user.userId(), jobId(rateLimited429Req)).orElseThrow();
        assertThat(summary429.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(summary429.estimatedTotalTokens()).isZero();

        // 3) Connection refused -> MODEL_NOT_SENT -> NOT_SENT, estimated=0
        var closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int closedPort = closed.getAddress().getPort();
        closed.start();
        closed.stop(0);
        try (var refusedApp = startApp(closedPort)) {
            var refusedUser = newUser(refusedApp);
            UUID hist2 = seedJob(refusedUser.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
            refusedApp.getBean(AiJobUsageService.class).recordRoundAndFinalize(refusedUser.userId(), hist2,
                    Operation.TASK_SUGGESTION, new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED,
                            Failure.NONE, 300, 200, 500, "reported"));
            UUID refusedReq = UUID.randomUUID();
            error(refusedUser.submitSuggestion("Connection refused", refusedReq), 502, "MODEL_NOT_SENT");
            var refusedSummary = usageService.findSummary(refusedUser.userId(), jobId(refusedReq)).orElseThrow();
            assertThat(refusedSummary.usageStatus()).isEqualTo(SummaryStatus.NOT_SENT);
            assertThat(refusedSummary.estimatedTotalTokens()).isZero();
        }
    }

    @Test
    void lateActualReceiptsReplaceOrShrinkEstimatesAndTransitionEstimatedToUnknownIdempotently() throws Exception {
        var user = newUser(app);
        UUID hist = seedJob(user.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
        usageService.recordRoundAndFinalize(user.userId(), hist, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 600, 400, 1000, "reported"));

        // Job 1: 1 actual + 2 disconnect missing -> ESTIMATED(700) -> partial late actual -> full late actual -> duplicate
        UUID job1 = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        usageService.recordRound(user.userId(), job1, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 100, 200, 300, "reported"));
        usageService.recordRound(user.userId(), job1, Operation.TASK_SUGGESTION,
                new CallSummary(2, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, null, "unknown"));
        usageService.recordRound(user.userId(), job1, Operation.TASK_SUGGESTION,
                new CallSummary(3, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.READ_IDLE_TIMEOUT, null, null, null, "unknown"));
        var initial = usageService.finalizeJob(user.userId(), job1, Operation.TASK_SUGGESTION).orElseThrow();
        assertThat(initial.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(initial.estimatedTotalTokens()).isEqualTo(700);

        // Repeat finalize is strictly idempotent (single estimation per job).
        var repeated = usageService.finalizeJob(user.userId(), job1, Operation.TASK_SUGGESTION).orElseThrow();
        assertThat(repeated).isEqualTo(initial);

        // Late actual for Round 2 shrinks estimate from 700 to max(0, 1000 - 700) = 300.
        var afterRound2 = usageService.recordLateActualUsage(
                user.userId(), job1, Operation.TASK_SUGGESTION, 2, 150, 250, 400).orElseThrow();
        assertThat(afterRound2.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(afterRound2.actualTotalTokens()).isEqualTo(700);
        assertThat(afterRound2.estimatedTotalTokens()).isEqualTo(300);
        assertThat(afterRound2.missingRounds()).isEqualTo(1);
        assertThat(afterRound2.estimateReplaced()).isFalse();

        // Late actual for Round 3 completes all rounds -> ACTUAL(950), estimated=0, estimate_replaced=true.
        var afterRound3 = usageService.recordLateActualUsage(
                user.userId(), job1, Operation.TASK_SUGGESTION, 3, 100, 150, 250).orElseThrow();
        assertThat(afterRound3.usageStatus()).isEqualTo(SummaryStatus.ACTUAL);
        assertThat(afterRound3.actualTotalTokens()).isEqualTo(950);
        assertThat(afterRound3.estimatedTotalTokens()).isZero();
        assertThat(afterRound3.missingRounds()).isZero();
        assertThat(afterRound3.estimateReplaced()).isTrue();

        // Duplicate late actual receipt for Round 3 is strictly idempotent (never double-counted).
        var duplicate = usageService.recordLateActualUsage(
                user.userId(), job1, Operation.TASK_SUGGESTION, 3, 100, 150, 250).orElseThrow();
        assertThat(duplicate.actualTotalTokens()).isEqualTo(950);
        assertThat(duplicate.estimatedTotalTokens()).isZero();

        // Invalid late actual payload is rejected before DB mutation.
        assertThatIllegalArgumentException().isThrownBy(() ->
                usageService.recordLateActualUsage(user.userId(), job1, Operation.TASK_SUGGESTION, 3, 100, 100, 250));

        // Job 2: Mixed multi-round ESTIMATED -> UNKNOWN transition when estimable round gets late actual
        // while a non-estimable HTTP_RATE_LIMITED round still remains missing (verifies V013 CHECK constraint!).
        // Complete actuals are now hist(1000) + late-completed job1(950) -> avg = 975; baseline - 200 = 775.
        UUID job2 = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        usageService.recordRound(user.userId(), job2, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 100, 100, 200, "reported"));
        usageService.recordRound(user.userId(), job2, Operation.TASK_SUGGESTION,
                new CallSummary(2, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.HTTP_RATE_LIMITED, null, null, null, "unknown"));
        usageService.recordRound(user.userId(), job2, Operation.TASK_SUGGESTION,
                new CallSummary(3, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, null, "unknown"));
        var job2Est = usageService.finalizeJob(user.userId(), job2, Operation.TASK_SUGGESTION).orElseThrow();
        assertThat(job2Est.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(job2Est.estimateBaselineTokens()).isEqualTo(975);
        assertThat(job2Est.estimateSampleCount()).isEqualTo(2);
        assertThat(job2Est.estimatedTotalTokens()).isEqualTo(775);

        var job2Unknown = usageService.recordLateActualUsage(
                user.userId(), job2, Operation.TASK_SUGGESTION, 3, 200, 300, 500).orElseThrow();
        assertThat(job2Unknown.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(job2Unknown.actualTotalTokens()).isEqualTo(700);
        assertThat(job2Unknown.estimatedTotalTokens()).isZero();
        assertThat(job2Unknown.missingRounds()).isEqualTo(1);
        assertThat(job2Unknown.estimatedBefore()).isTrue();
        assertThat(job2Unknown.estimateReplaced()).isTrue();
    }

    @Test
    void respectsThirtyDayWindowAndTwentySampleLimit() throws Exception {
        var user = newUser(app);

        // 1 job older than 30 days (99,999 tokens) -> excluded by 30-day window.
        UUID oldJob = seedJob(user.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
        usageService.recordRoundAndFinalize(user.userId(), oldJob, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 50000, 49999, 99999, "reported"));
        jdbc.update("UPDATE focusbuddy.ai_job_usage_summary SET finalized_at = clock_timestamp() - INTERVAL '31 days' WHERE job_id = ?", oldJob);

        // 21st most recent job (88,888 tokens) -> excluded by 20-sample cap.
        UUID twentyFirst = seedJob(user.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
        usageService.recordRoundAndFinalize(user.userId(), twentyFirst, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 44444, 44444, 88888, "reported"));
        jdbc.update("UPDATE focusbuddy.ai_job_usage_summary SET finalized_at = clock_timestamp() - INTERVAL '2 days' WHERE job_id = ?", twentyFirst);

        // 20 most recent jobs (400 tokens each) -> exact window average = 400.
        for (int i = 0; i < 20; i++) {
            UUID recent = seedJob(user.userId(), Operation.TASK_SUGGESTION, "SUCCEEDED", null);
            usageService.recordRoundAndFinalize(user.userId(), recent, Operation.TASK_SUGGESTION,
                    new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 200, 200, 400, "reported"));
        }

        UUID target = seedJob(user.userId(), Operation.TASK_SUGGESTION, "FAILED", "PROVIDER_OUTCOME_UNKNOWN");
        var est = usageService.recordRoundAndFinalize(user.userId(), target, Operation.TASK_SUGGESTION,
                new CallSummary(1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, null, "unknown"))
                .orElseThrow();
        assertThat(est.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(est.estimatedTotalTokens()).isEqualTo(400);
        assertThat(est.estimateSampleCount()).isEqualTo(20);
    }

    @Test
    void usageStorageFailureNeverBreaksBusinessCommitsOrRateLimitAdmission() throws Exception {
        var user = newUser(app);
        createTask(user);
        String date = "2035-12-12";
        var ready = configureWindows(user, date);

        jdbc.execute("""
                CREATE FUNCTION focusbuddy.r3a2_fail_usage() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture usage storage failure'; END; $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER r3a2_fail_usage_summary BEFORE INSERT OR UPDATE ON focusbuddy.ai_job_usage_summary
                    FOR EACH ROW EXECUTE FUNCTION focusbuddy.r3a2_fail_usage()
                    """);

            // Both suggestion and AI schedule MUST still commit SUCCEEDED and return 200 OK!
            UUID sugReq = UUID.randomUUID();
            PROVIDER_BEHAVIOR.set(usageReply(50000, 50000, 100000));
            ok(user.submitSuggestion("Suggestion survives usage DB failure", sugReq));
            assertThat(jdbc.queryForObject("SELECT status FROM focusbuddy.ai_job WHERE id = ?", String.class, jobId(sugReq)))
                    .isEqualTo("SUCCEEDED");
            assertThat(usageService.findSummary(user.userId(), jobId(sugReq))).isEmpty();

            UUID schedReq = UUID.randomUUID();
            var schedBody = json(ok(user.submitSchedule(date, scheduleCommand(ready, "GENERATE").put("ai", true), schedReq)));
            assertThat(schedBody.path("result").path("draft").path("source").asText()).isEqualTo("QWEN");
            assertThat(currentSchedule(user, date).path("draft").path("source").asText()).isEqualTo("QWEN");
            assertThat(usageService.findSummary(user.userId(), jobId(schedReq))).isEmpty();
        } finally {
            jdbc.execute("DROP FUNCTION IF EXISTS focusbuddy.r3a2_fail_usage() CASCADE");
        }

        // Huge actual token count (100,000) never blocks subsequent admission in RedisUserJobRateLimiter.
        UUID hugeReq = UUID.randomUUID();
        PROVIDER_BEHAVIOR.set(usageReply(50000, 50000, 100000));
        ok(user.submitSuggestion("Huge token usage still observational only", hugeReq));
        assertThat(usageService.findSummary(user.userId(), jobId(hugeReq)).orElseThrow().actualTotalTokens())
                .isEqualTo(100000);
        ok(user.submitSuggestion("Follow-up request not blocked by token count", UUID.randomUUID()));
    }

    private static UUID seedJob(long userId, Operation op, String status, String errorCode) {
        UUID id = UUID.randomUUID();
        if ("SUCCEEDED".equals(status)) {
            jdbc.update("""
                    INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, input_digest,
                        send_intent_generation, send_intent_at, result, finished_at, result_expires_at,
                        schedule_date, schedule_result_version, result_source, provider_outcome)
                    VALUES (?, ?, ?, 'SUCCEEDED', 1, ?, 1, clock_timestamp(), CAST(? AS jsonb),
                        clock_timestamp(), clock_timestamp() + INTERVAL '7 days',
                        ?, ?, ?, ?)
                    """, id, userId, op.name(), new byte[32], CANDIDATE,
                    op == Operation.SCHEDULE_GENERATE ? java.time.LocalDate.of(2035, 12, 10) : null,
                    op == Operation.SCHEDULE_GENERATE ? 1L : null,
                    op == Operation.SCHEDULE_GENERATE ? "QWEN" : null,
                    op == Operation.SCHEDULE_GENERATE ? "RESPONSE_OBSERVED" : null);
        } else {
            jdbc.update("""
                    INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, input_digest,
                        send_intent_generation, send_intent_at, error_code, finished_at, schedule_date)
                    VALUES (?, ?, ?, 'FAILED', 1, ?, 1, clock_timestamp(), ?, clock_timestamp(), ?)
                    """, id, userId, op.name(), new byte[32], errorCode,
                    op == Operation.SCHEDULE_GENERATE ? java.time.LocalDate.of(2035, 12, 10) : null);
        }
        return id;
    }

    private static ProviderBehavior usageReply(int input, int output, int total) {
        return exchange -> {
            JsonNode req = JSON.readTree(exchange.getRequestBody());
            var messages = req.path("input").path("messages");
            String last = messages.size() > 0 ? messages.get(messages.size() - 1).path("content").asText() : "";
            String text = isSchedulePrompt(last) ? buildScheduleOutput(last) : CANDIDATE;
            byte[] body = JSON.writeValueAsBytes(Map.of(
                    "request_id", "fixture",
                    "output", Map.of("choices", List.of(Map.of(
                            "finish_reason", "stop",
                            "message", Map.of("role", "assistant", "content", text)))),
                    "usage", Map.of("input_tokens", input, "output_tokens", output, "total_tokens", total)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        };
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

    private static ConfigurableApplicationContext startApp(int qwenPort) {
        return new SpringApplicationBuilder(FocusBuddyApplication.class).run(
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
                "--focusbuddy.redis.enabled=true",
                "--spring.data.redis.host=" + TOXIPROXY.getHost(),
                "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(PROXY_PORT),
                "--spring.data.redis.password=" + REDIS_PASSWORD,
                "--spring.data.redis.connect-timeout=500ms",
                "--spring.data.redis.timeout=500ms",
                "--focusbuddy.schedule.qwen-enabled=true",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + qwenPort,
                "--spring.ai.dashscope.chat.options.multi-model=false",
                "--focusbuddy.ai.task-suggestion-jobs.enabled=true",
                "--focusbuddy.ai.schedule-jobs.enabled=true",
                "--focusbuddy.ai.task-suggestion-jobs.redis-scope=" + SCOPE,
                "--focusbuddy.ai.user-rate-limit.redis-scope=" + SCOPE);
    }

    private static Browser newUser(ConfigurableApplicationContext targetApp) throws Exception {
        String username = "r3a2_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Browser.register(targetApp, username);
        return Browser.signIn(targetApp, username);
    }

    private static long createTask(Browser user) throws Exception {
        var created = ok(user.write("POST", "/tasks", """
                {"title":"Read notes","steps":["Open notes","Write one line"]}
                """, UUID.randomUUID().toString()));
        return json(created).path("id").asLong();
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

    private static UUID jobId(UUID requestId) {
        return jdbc.queryForObject("SELECT job_id FROM focusbuddy.ai_job_request WHERE request_id = ?", UUID.class, requestId);
    }

    private static String redis(String... args) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("sh", "-ec", "REDISCLI_AUTH=\"$REDIS_PASSWORD\" exec redis-cli --raw \"$@\"", "sh"));
        command.addAll(List.of(args));
        var result = REDIS.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).isZero();
        return result.getStdout().stripTrailing();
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
    }

    private static String randomHex64() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    @FunctionalInterface
    private interface ProviderBehavior {
        void handle(HttpExchange exchange) throws IOException;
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
            return write("POST", SUGGEST_PATH, JSON.createObjectNode().put("description", description).toString(),
                    requestId.toString());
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
