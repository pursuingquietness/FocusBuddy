package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.service.AiJobAdmission;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import com.sharkat.aiagent.focusbuddy.support.LoopbackModelRateLimitFixture;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.service.AiJobAdmission.Decision.ALLOW;
import static com.sharkat.aiagent.focusbuddy.service.AiJobAdmission.Decision.DENY;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TaskSuggestionJobPostgresIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "/task-suggestions/jobs";
    private static final String INPUT = "Prepare the meeting";
    private static final String OWNER = "r2a_owner";
    private static final String OTHER = "r2a_other";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String CANDIDATE = """
            {"title":"Prepare meeting","steps":["Open notes","Write a point"],"suggestedFirstStep":"Open notes",
             "suggestedTimeboxSeconds":120,"reason":"Start with notes","evidenceRecordIds":[]}
            """;
    private static final AtomicReference<AiJobAdmission> ADMISSION = new AtomicReference<>();
    private static final AtomicReference<FixtureReply> REPLY = new AtomicReference<>();
    private static final AtomicInteger MODEL_REQUESTS = new AtomicInteger();
    private static HttpServer provider;
    private static ExecutorService providerWorkers;
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private Browser owner;

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("focusbuddy_jobs_it").withUsername("fb_jobs_it").withPassword(UUID.randomUUID().toString())
            .withCreateContainerCmdModifier(cmd -> {
                var ports = new Ports();
                for (var exposed : cmd.getExposedPorts()) ports.bind(exposed, Ports.Binding.bindIp("127.0.0.1"));
                cmd.getHostConfig().withPortBindings(ports);
            });

    @BeforeAll
    static void startFixture() throws Exception {
        assertThat(postgres.getHost()).isIn("localhost", "127.0.0.1");
        int port = postgres.getMappedPort(5432);
        assertThat(port).isNotIn(5432, 15432, 6379, 16379);
        assertThat(postgres.getContainerInfo().getNetworkSettings().getPorts().getBindings())
                .anySatisfy((exposed, bindings) -> {
                    assertThat(exposed.getPort()).isEqualTo(5432);
                    assertThat(bindings).singleElement().satisfies(binding -> {
                        assertThat(binding.getHostIp()).isEqualTo("127.0.0.1");
                        assertThat(binding.getHostPortSpec()).isEqualTo(Integer.toString(port));
                    });
                });
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("focusbuddy_jobs_it");
        assertThat(jdbc.queryForObject("SHOW server_version_num", Integer.class)).isBetween(160000, 169999);
        var previous = Arrays.stream(new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql"))
                .filter(resource -> resource.getFilename().matches("V00[1-8]__.*\\.sql"))
                .sorted(Comparator.comparing(resource -> resource.getFilename()))
                .toArray(org.springframework.core.io.Resource[]::new);
        assertThat(previous).hasSize(8);
        new ResourceDatabasePopulator(previous).execute(dataSource);
        long oldUser = jdbc.queryForObject("""
                INSERT INTO focusbuddy.app_user (display_name) VALUES ('Preexisting user') RETURNING id
                """, Long.class);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V009__ai_suggestion_jobs.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V010__ai_job_execution_fencing.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V011__schedule_generation_jobs.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V012__ai_job_user_admission.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V013__ai_job_token_usage.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V014__ai_job_global_rate_limit.sql")).execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V015__agent_chat_jobs.sql"),
                new ClassPathResource("db/focusbuddy/V016__agent_candidate_slots.sql"),
                new ClassPathResource("db/focusbuddy/V017__agent_task_confirmation_ledger.sql")).execute(dataSource);
        assertThat(jdbc.queryForObject("SELECT display_name FROM focusbuddy.app_user WHERE id = ?", String.class, oldUser))
                .isEqualTo("Preexisting user");

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerWorkers = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(providerWorkers);
        provider.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                MODEL_REQUESTS.incrementAndGet();
                REPLY.get().respond(exchange);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        });
        provider.start();
        app = startApplication("local", provider.getAddress().getPort(), true);
        Browser.register(app, OWNER);
        Browser.register(app, OTHER);
    }

    @AfterAll
    static void closeFixture() {
        if (app != null) app.close();
        if (provider != null) provider.stop(0);
        if (providerWorkers != null) providerWorkers.shutdownNow();
    }

    @BeforeEach
    void resetFixture() throws Exception {
        ADMISSION.set((userId, jobId) -> ALLOW);
        REPLY.set(exchange -> respond(exchange, CANDIDATE));
        MODEL_REQUESTS.set(0);
        owner = Browser.signIn(app, OWNER);
    }

    @Test
    void twentyConcurrentPostsSeeCommittedPendingAndReplayOneCandidate() throws Exception {
        var gateEntered = new CountDownLatch(1);
        var approve = new CountDownLatch(1);
        var modelEntered = new CountDownLatch(1);
        var releaseModel = new CountDownLatch(1);
        var admissionCalls = new AtomicInteger();
        UUID request = UUID.randomUUID();
        int tasksBefore = count("task");
        int jobsBefore = ownerCount("ai_job");
        int mappingsBefore = ownerCount("ai_job_request");
        ADMISSION.set((userId, jobId) -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(status(request)).isEqualTo("PENDING");
            admissionCalls.incrementAndGet();
            gateEntered.countDown();
            waitFor(approve);
            return ALLOW;
        });
        REPLY.set(exchange -> {
            modelEntered.countDown();
            waitFor(releaseModel);
            respond(exchange, CANDIDATE);
        });

        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CyclicBarrier(20);
            try {
                var posts = java.util.stream.IntStream.range(0, 20).mapToObj(i -> clients.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return owner.submit(INPUT, request.toString());
                })).toList();
                assertThat(gateEntered.await(10, TimeUnit.SECONDS)).isTrue();
                await().atMost(Duration.ofSeconds(10)).until(() -> posts.stream().filter(Future::isDone).count() == 19);
                for (var post : posts) {
                    if (!post.isDone()) continue;
                    var pending = post.get();
                    assertThat(pending.statusCode()).isEqualTo(202);
                    assertThat(pending.headers().firstValue("Location")).contains("/api/focusbuddy" + PATH + "/" + request);
                    assertThat(json(pending).path("status").asText()).isEqualTo("PENDING");
                }
                assertThat(MODEL_REQUESTS).hasValue(0);
                approve.countDown();
                assertThat(modelEntered.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(json(owner.find(request)).path("status").asText()).isEqualTo("RUNNING");
                releaseModel.countDown();
                for (var post : posts) {
                    var response = post.get(20, TimeUnit.SECONDS);
                    if (response.statusCode() == 200) assertThat(json(response)).isEqualTo(JSON.readTree(CANDIDATE));
                    else assertThat(response.statusCode()).isEqualTo(202);
                }
                assertThat(posts.stream().map(Future::resultNow).filter(response -> response.statusCode() == 200)).hasSize(1);
            } finally {
                approve.countDown();
                releaseModel.countDown();
            }
        }
        assertThat(admissionCalls).hasValue(1);
        assertThat(MODEL_REQUESTS).hasValue(1);
        assertThat(ownerCount("ai_job")).isEqualTo(jobsBefore + 1);
        assertThat(ownerCount("ai_job_request")).isEqualTo(mappingsBefore + 1);
        assertThat(count("task")).isEqualTo(tasksBefore);
        assertThat(json(owner.submit("  " + INPUT + "  ", request.toString()))).isEqualTo(JSON.readTree(CANDIDATE));
        assertThat(json(owner.find(request)).path("result")).isEqualTo(JSON.readTree(CANDIDATE));
        assertError(owner.submit("Different", request.toString()), 409, "IDEMPOTENCY_KEY_REUSED");
        assertError(Browser.signIn(app, OTHER).find(request), 404, "NOT_FOUND");
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO focusbuddy.ai_job_request (user_id, request_id, operation, request_digest, job_id)
                SELECT (SELECT min(id) FROM focusbuddy.app_user), ?, operation, request_digest, job_id
                FROM focusbuddy.ai_job_request WHERE request_id = ?
                """, UUID.randomUUID(), request)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(MODEL_REQUESTS).hasValue(1);
        ADMISSION.set((userId, jobId) -> ALLOW);
        assertThat(owner.submit(INPUT, UUID.randomUUID().toString()).statusCode()).isEqualTo(200);
        assertThat(MODEL_REQUESTS).hasValue(2);
    }

    @Test
    void rejectsMissingMalformedOrRepeatedKeysAndUntrustedIdentity() throws Exception {
        UUID request = UUID.randomUUID();
        assertError(owner.submit(INPUT), 400, "INVALID_REQUEST");
        assertError(owner.submit(INPUT, "1-1-1-1-1"), 400, "INVALID_REQUEST");
        assertError(owner.submit(INPUT, request.toString(), request.toString()), 400, "INVALID_REQUEST");
        assertError(owner.submit(INPUT, request + "," + request), 400, "INVALID_REQUEST");
        assertError(owner.send("POST", PATH, "{\"description\":\"test\",\"userId\":1}", owner.csrf, request.toString()),
                400, "INVALID_REQUEST");
        assertThat(owner.send("POST", PATH, "{\"description\":\"test\"}", null, request.toString()).statusCode()).isEqualTo(403);
        assertThat(new Browser(app).find(request).statusCode()).isEqualTo(401);
        assertThat(MODEL_REQUESTS).hasValue(0);
        assertError(owner.find(request), 404, "NOT_FOUND");
    }

    @Test
    void admissionDenyAndExceptionImmediatelyRejectCommittedPending() throws Exception {
        var calls = new AtomicInteger();
        for (boolean throwsFailure : new boolean[]{false, true}) {
            UUID request = UUID.randomUUID();
            ADMISSION.set((user, job) -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(status(request)).isEqualTo("PENDING");
                calls.incrementAndGet();
                if (throwsFailure) throw new IllegalStateException("fixture admission unavailable");
                return DENY;
            });
            String error = throwsFailure ? "ADMISSION_UNAVAILABLE" : "ADMISSION_DENIED";
            int http = throwsFailure ? 503 : 403;
            assertError(owner.submit(INPUT, request.toString()), http, error);
            assertRejected(request, error);
            assertError(owner.submit(INPUT, request.toString()), http, error);
        }
        assertThat(calls).hasValue(2);
        assertThat(MODEL_REQUESTS).hasValue(0);
    }

    @Test
    void saturatedWorkerRejectsPendingWithoutTransmission() throws Exception {
        var workers = app.getBean("taskSuggestionWorkers", ExecutorService.class);
        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var tasks = List.of(workers.submit(() -> { occupied.countDown(); waitFor(release); }),
                workers.submit(() -> { occupied.countDown(); waitFor(release); }));
        try {
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            UUID request = UUID.randomUUID();
            assertError(owner.submit(INPUT, request.toString()), 503, "MODEL_BUSY");
            assertRejected(request, "MODEL_BUSY");
            assertThat(MODEL_REQUESTS).hasValue(0);
        } finally {
            release.countDown();
            for (var task : tasks) task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void purgeBatchPreservesSuccessAndRejectsBothKindsOfReplayCorrectly() throws Exception {
        UUID request = UUID.randomUUID();
        assertThat(owner.submit(INPUT, request.toString()).statusCode()).isEqualTo(200);
        UUID job = jobId(request);
        assertThatThrownBy(() -> jdbc.update("UPDATE focusbuddy.ai_job SET result = NULL WHERE id = ?", job))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update("""
                UPDATE focusbuddy.ai_job SET finished_at = clock_timestamp() - INTERVAL '8 days',
                    result_expires_at = clock_timestamp() - INTERVAL '1 day' WHERE id = ?
                """, job)).isEqualTo(1);
        var repo = app.getBean(AiJobRepository.class);
        assertError(owner.find(request), 410, "RESULT_EXPIRED");
        assertThat(repo.purgeExpiredResults(1)).isEqualTo(1);
        assertThat(repo.purgeExpiredResults(1)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT result IS NULL AND result_purged_at >= result_expires_at FROM focusbuddy.ai_job WHERE id = ?
                """, Boolean.class, job)).isTrue();
        assertThat(status(request)).isEqualTo("SUCCEEDED");
        assertError(owner.submit(INPUT, request.toString()), 410, "RESULT_EXPIRED");
        assertError(owner.submit("Changed after purge", request.toString()), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(MODEL_REQUESTS).hasValue(1);
    }

    @Test
    void invalidOutputAndSentDisconnectGetDifferentDurableCodes() throws Exception {
        REPLY.set(exchange -> respond(exchange, "{\"title\":\"incomplete candidate\"}"));
        UUID invalid = UUID.randomUUID();
        assertError(owner.submit(INPUT, invalid.toString()), 502, "INVALID_MODEL_OUTPUT");
        assertFailed(invalid, "INVALID_MODEL_OUTPUT");

        REPLY.set(HttpExchange::close);
        UUID disconnected = UUID.randomUUID();
        assertError(owner.submit(INPUT, disconnected.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
        assertFailed(disconnected, "PROVIDER_OUTCOME_UNKNOWN");
        assertError(owner.submit(INPUT, disconnected.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
        assertThat(MODEL_REQUESTS).hasValue(2);
    }

    @Test
    void sentReadTimeoutAndRefusedConnectionHaveDifferentDurableCodes() throws Exception {
        var release = new CountDownLatch(1);
        REPLY.set(exchange -> waitFor(release));
        try {
            UUID timedOut = UUID.randomUUID();
            assertError(owner.submit(INPUT, timedOut.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
            assertFailed(timedOut, "PROVIDER_OUTCOME_UNKNOWN");
            assertThat(MODEL_REQUESTS).hasValue(1);
        } finally {
            release.countDown();
        }

        var closedProvider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int refusedPort = closedProvider.getAddress().getPort();
        closedProvider.start();
        closedProvider.stop(0);
        try (var isolated = startApplication("local", refusedPort, true)) {
            var noConnection = Browser.signIn(isolated, OTHER);
            UUID notSent = UUID.randomUUID();
            assertError(noConnection.submit(INPUT, notSent.toString()), 502, "MODEL_NOT_SENT");
            assertThat(json(noConnection.find(notSent)).path("errorCode").asText()).isEqualTo("MODEL_NOT_SENT");
        }
        assertThat(MODEL_REQUESTS).hasValue(1);
    }

    @Test
    void expiredGenerationCannotWriteLateCandidateOrSendAgain() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        REPLY.set(exchange -> {
            entered.countDown();
            waitFor(release);
            respond(exchange, CANDIDATE);
        });
        UUID request = UUID.randomUUID();
        var pending = owner.submitAsync(INPUT, request);
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            expireLease(request);
            assertFailed(request, "PROVIDER_OUTCOME_UNKNOWN");
        } finally {
            release.countDown();
        }
        assertError(pending.get(10, TimeUnit.SECONDS), 502, "PROVIDER_OUTCOME_UNKNOWN");
        assertError(owner.submit(INPUT, request.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
        assertThat(MODEL_REQUESTS).hasValue(1);
    }

    @Test
    void databaseRollbackDoesNotProduceFalseSuccessAndLostHttpResponseReplays() throws Exception {
        UUID rejected = UUID.randomUUID();
        int jobsBefore = count("ai_job");
        jdbc.execute("""
                CREATE FUNCTION focusbuddy.jobs_it_fail() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture rollback'; END; $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER jobs_it_insert_failure BEFORE INSERT ON focusbuddy.ai_job_request
                    FOR EACH ROW WHEN (NEW.request_id = '%s'::uuid) EXECUTE FUNCTION focusbuddy.jobs_it_fail()
                    """.formatted(rejected));
            assertError(owner.submit(INPUT, rejected.toString()), 503, "STORAGE_UNAVAILABLE");
            assertError(owner.find(rejected), 404, "NOT_FOUND");
            assertThat(count("ai_job")).isEqualTo(jobsBefore);
            assertThat(MODEL_REQUESTS).hasValue(0);

            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER jobs_it_finish_failure AFTER UPDATE ON focusbuddy.ai_job
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.status = 'SUCCEEDED')
                    EXECUTE FUNCTION focusbuddy.jobs_it_fail()
                    """);
            UUID rolledBack = UUID.randomUUID();
            assertError(owner.submit(INPUT, rolledBack.toString()), 503, "STORAGE_UNAVAILABLE");
            assertThat(status(rolledBack)).isEqualTo("RUNNING");
            assertThat(json(owner.find(rolledBack)).path("result").isNull()).isTrue();
            assertThat(owner.submit(INPUT, rolledBack.toString()).statusCode()).isEqualTo(202);
            expireLease(rolledBack);
            assertFailed(rolledBack, "PROVIDER_OUTCOME_UNKNOWN");
            assertThat(MODEL_REQUESTS).hasValue(1);
        } finally {
            jdbc.execute("DROP FUNCTION focusbuddy.jobs_it_fail() CASCADE");
        }

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        REPLY.set(exchange -> {
            entered.countDown();
            waitFor(release);
            respond(exchange, CANDIDATE);
        });
        UUID lost = UUID.randomUUID();
        var abandonedHttp = owner.submitAsync(INPUT, lost);
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(abandonedHttp.cancel(true)).isTrue();
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(status(lost)).isEqualTo("SUCCEEDED"));
        assertThat(json(owner.submit(INPUT, lost.toString()))).isEqualTo(JSON.readTree(CANDIDATE));
        assertThat(MODEL_REQUESTS).hasValue(2);
    }

    @Test
    void routeIsAbsentWithoutOptInAndInProdEvenWhenOptedIn() throws Exception {
        for (String profile : List.of("local", "local,prod")) {
            try (var isolated = startApplication(profile, provider.getAddress().getPort(), profile.contains("prod"))) {
                assertThat(isolated.getBeansOfType(TaskSuggestionJobController.class)).isEmpty();
            }
        }
        assertThat(MODEL_REQUESTS).hasValue(0);
    }

    private static ConfigurableApplicationContext startApplication(String profiles, int qwenPort, boolean enabled) {
        return new SpringApplicationBuilder(FocusBuddyApplication.class, AdmissionFixture.class, LoopbackModelRateLimitFixture.class).run(
                "--spring.config.location=classpath:/application.yml",
                "--spring.profiles.active=" + profiles, "--server.port=0",
                "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false", "--focusbuddy.redis.enabled=false",
                "--focusbuddy.schedule.qwen-enabled=false", "--focusbuddy.wechat.enabled=false",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + qwenPort,
                "--spring.ai.dashscope.chat.options.multi-model=false",
                "--focusbuddy.ai.task-suggestion-jobs.enabled=" + enabled);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class AdmissionFixture {
        @Primary
        @Bean
        AiJobAdmission controllableAdmission() {
            return (user, job) -> ADMISSION.get().authorize(user, job);
        }
    }

    private void assertRejected(UUID request, String error) throws Exception {
        var stored = json(owner.find(request));
        assertThat(stored.path("status").asText()).isEqualTo("REJECTED");
        assertThat(stored.path("errorCode").asText()).isEqualTo(error);
        assertThat(jdbc.queryForObject("SELECT generation FROM focusbuddy.ai_job WHERE id = ?", Long.class, jobId(request)))
                .isZero();
    }

    private void assertFailed(UUID request, String error) throws Exception {
        var stored = json(owner.find(request));
        assertThat(stored.path("status").asText()).isEqualTo("FAILED");
        assertThat(stored.path("errorCode").asText()).isEqualTo(error);
        assertThat(stored.path("result").isNull()).isTrue();
    }

    private static UUID jobId(UUID request) {
        return jdbc.queryForObject("SELECT job_id FROM focusbuddy.ai_job_request WHERE request_id = ?", UUID.class, request);
    }

    private static String status(UUID request) {
        return jdbc.queryForObject("SELECT status FROM focusbuddy.ai_job WHERE id = ?", String.class, jobId(request));
    }

    private static int count(String fixtureTable) {
        return jdbc.queryForObject("SELECT count(*) FROM focusbuddy." + fixtureTable, Integer.class);
    }

    private int ownerCount(String fixtureTable) {
        return jdbc.queryForObject("SELECT count(*) FROM focusbuddy." + fixtureTable + " WHERE user_id = ?", Integer.class, owner.id);
    }

    private static void expireLease(UUID request) {
        assertThat(jdbc.update("UPDATE focusbuddy.ai_job SET lease_until = clock_timestamp() - INTERVAL '1 second' WHERE id = ?",
                jobId(request))).isEqualTo(1);
    }

    private static void respond(HttpExchange exchange, String candidate) throws IOException {
        var body = JSON.writeValueAsBytes(Map.of("request_id", "fixture", "output", Map.of("choices", List.of(Map.of(
                "finish_reason", "stop", "message", Map.of("role", "assistant", "content", candidate)))),
                "usage", Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(35, TimeUnit.SECONDS)) throw new AssertionError("Fixture barrier timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(status);
        assertThat(json(response).path("code").asText()).isEqualTo(code);
        assertThat(json(response).path("message").asText()).isNotBlank();
    }

    @FunctionalInterface
    private interface FixtureReply {
        void respond(HttpExchange exchange) throws IOException, InterruptedException;
    }

    static final class Browser {
        private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build();
        private final String base;
        private String cookie;
        private String csrf;
        private long id;

        Browser(ConfigurableApplicationContext app) {
            this(((ServletWebServerApplicationContext) app).getWebServer().getPort());
        }

        Browser(int port) {
            base = "http://127.0.0.1:" + port + "/api/focusbuddy";
        }

        static void register(ConfigurableApplicationContext app, String username) throws Exception {
            var browser = new Browser(app);
            browser.refreshCsrf();
            assertThat(browser.send("POST", "/auth/register", credentials(username), browser.csrf).statusCode()).isEqualTo(204);
        }

        static Browser signIn(ConfigurableApplicationContext app, String username) throws Exception {
            return signIn(((ServletWebServerApplicationContext) app).getWebServer().getPort(), username);
        }

        static Browser signIn(int port, String username) throws Exception {
            var browser = new Browser(port);
            browser.refreshCsrf();
            assertThat(browser.send("POST", "/auth/login", credentials(username), browser.csrf).statusCode()).isEqualTo(204);
            browser.refreshCsrf();
            browser.id = json(browser.send("GET", "/me", null, null)).path("id").asLong();
            assertThat(browser.id).isPositive();
            return browser;
        }

        long userId() {
            return id;
        }

        private static String credentials(String username) {
            return JSON.createObjectNode().put("username", username).put("password", PASSWORD).toString();
        }

        void refreshCsrf() throws Exception {
            csrf = json(send("GET", "/auth/csrf", null, null)).path("token").asText();
            assertThat(csrf).isNotBlank();
        }

        HttpResponse<String> submit(String description, String... keys) throws Exception {
            return submitJson(JSON.createObjectNode().put("description", description).toString(), keys);
        }

        HttpResponse<String> submitJson(String body, String... keys) throws Exception {
            return send("POST", PATH, body, csrf, keys);
        }

        HttpResponse<String> write(String method, String path, String body, String... keys) throws Exception {
            return send(method, path, body, csrf, keys);
        }

        HttpResponse<java.io.InputStream> openStream(String path, String body, UUID key) throws Exception {
            return client.send(request("POST", path, body, csrf, key.toString()), HttpResponse.BodyHandlers.ofInputStream());
        }

        CompletableFuture<HttpResponse<String>> writeAsync(String path, String body, String key) {
            return client.sendAsync(request("POST", path, body, csrf, key), HttpResponse.BodyHandlers.ofString());
        }

        CompletableFuture<HttpResponse<String>> confirmTask(String body, UUID key) {
            var request = requestBuilder("/tasks", body, csrf, key.toString())
                    .header("FocusBuddy-Task-Confirmation", "CREATE_MICRO_TASK")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            return client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        }

        CompletableFuture<HttpResponse<String>> submitAsync(String description, UUID request) {
            return client.sendAsync(request("POST", PATH, JSON.createObjectNode().put("description", description).toString(),
                    csrf, request.toString()), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> find(UUID request) throws Exception {
            return send("GET", PATH + "/" + request, null, null);
        }

        HttpResponse<String> send(String method, String path, String body, String token, String... keys) throws Exception {
            var response = client.send(request(method, path, body, token, keys), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Set-Cookie").ifPresent(value -> cookie = value.split(";", 2)[0]);
            return response;
        }

        private HttpRequest request(String method, String path, String body, String token, String... keys) {
            return requestBuilder(path, body, token, keys).method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build();
        }

        private HttpRequest.Builder requestBuilder(String path, String body, String token, String... keys) {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(35));
            if (cookie != null) request.header("Cookie", cookie);
            if (token != null) request.header("X-CSRF-TOKEN", token);
            if (body != null) request.header("Content-Type", "application/json");
            for (String key : keys) request.header("Idempotency-Key", key);
            return request;
        }
    }
}
