package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.controller.TaskSuggestionJobPostgresIT.Browser;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.service.AiJobAdmission;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.service.AiJobAdmission.Decision.ALLOW;
import static com.sharkat.aiagent.focusbuddy.service.AiJobAdmission.Decision.DENY;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Testcontainers
class ScheduleGenerationJobIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DATE = "2035-12-10";
    private static final String DAY = "/schedule/" + DATE;
    private static final String JOBS = "/schedule/jobs/";
    private static final String OWNER = "r2c_owner";
    private static final String OTHER = "r2c_other";
    private static final int PROXY_PORT = 8666;
    private static final String REDIS_IMAGE = System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");
    private static final String PASSWORD = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicReference<AiJobAdmission> ADMISSION = new AtomicReference<>();
    private static final AtomicReference<Gate> RESPONSE_GATE = new AtomicReference<>();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static volatile int providerStatus;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK).withDatabaseName("focusbuddy_schedule_jobs_it")
            .withUsername("fb_schedule_jobs_it").withPassword(PASSWORD);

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

    private static JdbcTemplate jdbc;
    private static Proxy proxy;
    private static HttpServer provider;
    private static ExecutorService httpThreads;
    private static ConfigurableApplicationContext appA;
    private static ConfigurableApplicationContext appB;
    private static Browser ownerA;
    private static Browser ownerB;
    private static Browser other;

    @BeforeAll
    static void start() throws Exception {
        verifyMapping(POSTGRES, 5432);
        verifyMapping(TOXIPROXY, 8474);
        verifyMapping(TOXIPROXY, PROXY_PORT);
        var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), PASSWORD);
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("focusbuddy_schedule_jobs_it");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class)).isBetween(160000, 169999);
        var migrations = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        assertThat(migrations).hasSize(17);
        Arrays.sort(migrations, Comparator.comparing(resource -> resource.getFilename()));
        new ResourceDatabasePopulator(migrations).execute(dataSource);
        assertThat(REDIS.isRunning()).isTrue();
        proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474))
                .createProxy("schedule-jobs", "0.0.0.0:" + PROXY_PORT, "redis:6379");
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpThreads = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(httpThreads);
        provider.createContext("/", ScheduleGenerationJobIT::respond);
        provider.start();
        appA = startApplication(true, true);
        appB = startApplication(true, true);
        Browser.register(appA, OWNER);
        Browser.register(appB, OTHER);
        ownerA = Browser.signIn(appA, OWNER);
        ownerB = Browser.signIn(appB, OWNER);
        other = Browser.signIn(appB, OTHER);
    }

    @AfterAll
    static void stop() {
        if (appA != null) appA.close();
        if (appB != null) appB.close();
        if (provider != null) provider.stop(0);
        if (httpThreads != null) httpThreads.shutdownNow();
    }

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM focusbuddy.schedule_day WHERE user_id = ?", ownerA.userId());
        jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ?", ownerA.userId());
        CALLS.set(0);
        RESPONSE_GATE.set(null);
        ADMISSION.set((user, job) -> ALLOW);
        providerStatus = 200;
    }

    @Test
    void standardAndFeedbackRequestsCoalesceAndKeepTheirOwnReplayAcrossTwoInstances() throws Exception {
        long task = task();
        var ready = windows();
        var standard = command(ready, "GENERATE").put("ai", true);
        UUID key = UUID.randomUUID();
        UUID alias = UUID.randomUUID();
        var gate = blockProvider();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = pool.submit(() -> post(ownerA, standard, key));
                gate.awaitEntry();
                var same = accepted(post(ownerB, standard, key));
                assertThat(accepted(post(ownerB, standard, alias))).isEqualTo(same);
                error(ownerB.write("POST", "/schedule/2035-12-11", standard.toString(), key.toString()),
                        409, "SCHEDULE_CONFLICT");
                assertThat(CALLS).hasValue(1);
                gate.release();
                var done = json(ok(first.get(15, TimeUnit.SECONDS)));
                assertThat(done.path("result").path("draft").path("source").asText()).isEqualTo("QWEN");
                assertThat(done.path("result").path("version").asLong()).isEqualTo(ready.path("version").asLong() + 1);
                assertThat(json(ok(post(ownerB, standard, alias))).path("result")).isEqualTo(done.path("result"));
                assertThat(current(ownerB).path("version")).isEqualTo(done.path("result").path("version"));
                error(post(other, standard, key), 404, "NOT_FOUND");
                error(status(other, alias), 404, "NOT_FOUND");
                error(post(ownerA, standard.deepCopy().put("forceNew", true), key), 409, "SCHEDULE_CONFLICT");
            } finally {
                gate.release();
            }
        }
        var discarded = json(ok(post(ownerA, command(current(ownerA), "DISCARD"))));
        long event = feedback(task);
        var feedback = command(discarded, "GENERATE").put("ai", true).put("feedbackEventId", event);
        var feedbackGate = blockProvider();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = pool.submit(() -> post(ownerA, feedback, UUID.randomUUID()));
                feedbackGate.awaitEntry();
                var pending = post(ownerB, feedback, UUID.randomUUID());
                var job = accepted(pending);
                feedbackGate.release();
                var done = json(ok(first.get(15, TimeUnit.SECONDS)));
                assertThat(done.path("jobId").asText()).isEqualTo(job);
                var draft = done.path("result").path("draft");
                assertThat(draft.path("source").asText()).isEqualTo("QWEN");
                assertThat(draft.path("feedback").path("eventId").asLong()).isEqualTo(event);
                assertThat(draft.path("blocks").size()).isEqualTo(1);
            } finally {
                feedbackGate.release();
            }
        }
        assertThat(CALLS).hasValue(2);
    }

    @Test
    void pendingAdmissionDenyExceptionAndWorkerRejectionNeverWriteFallbackDraft() throws Exception {
        task();
        var existing = json(ok(post(ownerA, command(windows(), "GENERATE").put("ai", false))));
        var change = command(existing, "GENERATE").put("ai", true);
        var admissionCalls = new AtomicInteger();
        for (boolean throwsFailure : new boolean[]{false, true}) {
            UUID key = UUID.randomUUID();
            ADMISSION.set((user, job) -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(jobRow(key).get("status")).isEqualTo("PENDING");
                admissionCalls.incrementAndGet();
                if (throwsFailure) throw new IllegalStateException("fixture admission unavailable");
                return DENY;
            });
            var code = throwsFailure ? "ADMISSION_UNAVAILABLE" : "ADMISSION_DENIED";
            error(post(ownerA, change, key), throwsFailure ? 503 : 403, code);
            assertRejected(key, code);
            error(post(ownerB, change, key), throwsFailure ? 503 : 403, code);
        }
        assertThat(admissionCalls).hasValue(2);
        ADMISSION.set((user, job) -> ALLOW);
        var workers = appA.getBean("taskSuggestionWorkers", ExecutorService.class);
        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var held = new ArrayList<Future<Boolean>>();
        try {
            for (int i = 0; i < 2; i++) held.add(workers.submit(() -> {
                occupied.countDown();
                return release.await(15, TimeUnit.SECONDS);
            }));
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            UUID key = UUID.randomUUID();
            error(post(ownerA, change, key), 503, "MODEL_BUSY");
            assertRejected(key, "MODEL_BUSY");
        } finally {
            release.countDown();
            for (var entry : held) assertThat(entry.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(current(ownerA)).isEqualTo(existing);
        assertThat(CALLS).hasValue(0);
    }

    @Test
    void strictJobParametersAndNonJobRoutesKeepTheirExistingShapes() throws Exception {
        long task = task();
        var ready = windows();
        var change = command(ready, "GENERATE").put("ai", true);
        UUID key = UUID.randomUUID();
        error(ownerA.write("POST", DAY, change.toString()), 400, "INVALID_SCHEDULE");
        error(ownerA.write("POST", DAY, change.toString(), key.toString(), key.toString()), 400, "INVALID_SCHEDULE");
        error(ownerA.write("POST", DAY, change.toString(), "bad-key"), 400, "INVALID_SCHEDULE");
        for (String value : List.of("\"true\"", "1", "null")) {
            change.set("forceNew", JSON.readTree(value));
            error(ownerA.write("POST", DAY, change.toString(), key.toString()), 400, "INVALID_SCHEDULE");
        }
        error(status(ownerA, key), 404, "NOT_FOUND");
        assertThat(CALLS).hasValue(0);
        long event = feedback(task);
        var legacy = json(ok(post(ownerA, command(ready, "GENERATE").put("feedbackEventId", event))));
        assertThat(legacy.has("jobId")).isFalse();
        assertThat(legacy.path("draft").path("feedback").path("eventId").asLong()).isEqualTo(event);
        assertThat(legacy.path("draft").path("source").asText()).isEqualTo("RULES");
        assertThat(CALLS).hasValue(0);
        var confirmed = command(legacy, "CONFIRM");
        confirmed.set("blocks", legacy.path("draft").path("blocks"));
        assertThat(json(ok(post(ownerA, confirmed))).path("confirmed").isArray()).isTrue();
    }

    @Test
    void modelOutcomeSurvivesVersionConflictBetweenIndependentGenerations() throws Exception {
        task();
        var ready = windows();
        UUID losing = UUID.randomUUID();
        var original = command(ready, "GENERATE").put("ai", true);
        var gate = blockProvider();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var delayed = pool.submit(() -> post(ownerA, original, losing));
                gate.awaitEntry();
                var winner = json(ok(post(ownerB, original.deepCopy().put("forceNew", true), UUID.randomUUID())));
                gate.release();
                error(delayed.get(15, TimeUnit.SECONDS), 409, "SCHEDULE_CONFLICT");
                assertThat(jobRow(losing)).containsEntry("status", "FAILED")
                        .containsEntry("provider_outcome", "RESPONSE_OBSERVED").containsEntry("error_code", "SCHEDULE_CONFLICT");
                assertThat(current(ownerA).path("draft")).isEqualTo(winner.path("result").path("draft"));
                error(post(ownerB, original, losing), 409, "SCHEDULE_CONFLICT");
            } finally {
                gate.release();
            }
        }
        assertThat(CALLS).hasValue(2);
    }

    @Test
    void commitFailuresRollBackBothDraftAndResultButPreserveObservedCall() throws Exception {
        task();
        var existing = json(ok(post(ownerA, command(windows(), "GENERATE").put("ai", false))));
        var change = command(existing, "GENERATE").put("ai", true);
        jdbc.execute("""
                CREATE FUNCTION focusbuddy.schedule_it_rollback() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture rolls back draft or result'; END; $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER schedule_it_draft_failure BEFORE UPDATE ON focusbuddy.schedule_day
                    FOR EACH ROW EXECUTE FUNCTION focusbuddy.schedule_it_rollback()
                    """);
            UUID draftFailure = UUID.randomUUID();
            error(post(ownerA, change.deepCopy().put("forceNew", true), draftFailure), 503, "STORAGE_UNAVAILABLE");
            assertThat(jobRow(draftFailure)).containsEntry("status", "RUNNING")
                    .containsEntry("provider_outcome", "RESPONSE_OBSERVED");
            assertThat(current(ownerB)).isEqualTo(existing);
            jdbc.execute("DROP TRIGGER schedule_it_draft_failure ON focusbuddy.schedule_day");

            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER schedule_it_result_failure AFTER UPDATE ON focusbuddy.ai_job
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.status = 'SUCCEEDED')
                    EXECUTE FUNCTION focusbuddy.schedule_it_rollback()
                    """);
            UUID resultFailure = UUID.randomUUID();
            error(post(ownerA, change.deepCopy().put("forceNew", true), resultFailure), 503, "STORAGE_UNAVAILABLE");
            assertThat(jobRow(resultFailure)).containsEntry("status", "RUNNING")
                    .containsEntry("provider_outcome", "RESPONSE_OBSERVED");
            assertThat(json(ok(status(ownerB, resultFailure))).path("result").isNull()).isTrue();
            assertThat(current(ownerB)).isEqualTo(existing);
            var repeat = post(ownerB, change.deepCopy().put("forceNew", true), resultFailure);
            assertThat(repeat.statusCode()).isEqualTo(202);
            assertThat(CALLS).hasValue(2);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS schedule_it_draft_failure ON focusbuddy.schedule_day");
            jdbc.execute("DROP TRIGGER IF EXISTS schedule_it_result_failure ON focusbuddy.ai_job");
            jdbc.execute("DROP FUNCTION focusbuddy.schedule_it_rollback()");
        }
    }

    @Test
    void deletingOwnedTaskStepOrFeedbackInvalidatesHistoryAndRefreshHidesOnlyTheStaleJobDraft() throws Exception {
        for (String removal : List.of("task", "step", "feedback")) {
            jdbc.update("DELETE FROM focusbuddy.schedule_day WHERE user_id = ?", ownerA.userId());
            jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ?", ownerA.userId());
            long task = task();
            var change = command(windows(), "GENERATE").put("ai", true);
            long event = removal.equals("feedback") ? feedback(task) : 0;
            if (event > 0) change.put("feedbackEventId", event);
            UUID key = UUID.randomUUID();
            var result = json(ok(post(ownerA, change, key))).path("result");
            long version = result.path("version").asLong();
            switch (removal) {
                case "task" -> assertThat(jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ? AND id = ?",
                        ownerA.userId(), task)).isEqualTo(1);
                case "step" -> {
                    long step = result.path("draft").path("blocks").get(0).path("ref").path("stepId").asLong();
                    assertThat(step).isPositive();
                    assertThat(jdbc.update("DELETE FROM focusbuddy.task_step WHERE user_id = ? AND task_id = ? AND id = ?",
                            ownerA.userId(), task, step)).isEqualTo(1);
                }
                case "feedback" -> assertThat(jdbc.update("DELETE FROM focusbuddy.task_event WHERE user_id = ? AND id = ?",
                        ownerA.userId(), event)).isEqualTo(1);
                default -> throw new AssertionError(removal);
            }
            error(status(ownerB, key), 410, "RESULT_UNAVAILABLE");
            error(post(ownerB, change, key), 410, "RESULT_UNAVAILABLE");
            error(status(other, key), 404, "NOT_FOUND");
            error(post(other, change, key), 404, "NOT_FOUND");
            var fresh = current(ownerB);
            assertThat(fresh.path("version").asLong()).isEqualTo(version);
            assertThat(fresh.path("draft").isNull()).isTrue();
            assertThat(fresh.path("confirmed").isArray()).isTrue();
            assertThat(jobRow(key)).containsEntry("status", "SUCCEEDED");
        }
        assertThat(CALLS).hasValue(3);
    }

    @Test
    void sevenDayCleanupRetainsSourceOutcomeAndRequestIdentity() throws Exception {
        task();
        var change = command(windows(), "GENERATE").put("ai", true);
        UUID key = UUID.randomUUID();
        ok(post(ownerA, change, key));
        var id = jobRow(key).get("id");
        assertThatThrownBy(() -> jdbc.update("UPDATE focusbuddy.ai_job SET result = NULL WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update("""
                UPDATE focusbuddy.ai_job SET finished_at = clock_timestamp() - INTERVAL '8 days',
                    result_expires_at = clock_timestamp() - INTERVAL '1 day' WHERE id = ?
                """, id)).isEqualTo(1);
        assertThat(appA.getBean(AiJobRepository.class).purgeExpiredResults(10)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT result IS NULL AND result_purged_at >= result_expires_at FROM focusbuddy.ai_job WHERE id = ?
                """, Boolean.class, id)).isTrue();
        assertThat(jobRow(key)).containsEntry("status", "SUCCEEDED").containsEntry("result_source", "QWEN")
                .containsEntry("provider_outcome", "RESPONSE_OBSERVED");
        error(status(ownerB, key), 410, "RESULT_EXPIRED");
        error(post(ownerB, change, key), 410, "RESULT_EXPIRED");
        error(post(ownerB, change.deepCopy().put("forceNew", true), key), 409, "SCHEDULE_CONFLICT");
        assertThat(current(ownerB).path("draft").path("source").asText()).isEqualTo("QWEN");
        assertThat(CALLS).hasValue(1);
    }

    @Test
    void redisLossAndProviderFailureStillCommitRulesWhileDisabledModelReplays() throws Exception {
        task();
        var ready = windows();
        var change = command(ready, "GENERATE").put("ai", true);
        UUID key = UUID.randomUUID();
        proxy.disable();
        try {
            var done = json(ok(post(ownerA, change, key)));
            assertThat(done.path("result").path("draft").path("source").asText()).isEqualTo("RULES");
            assertThat(done.path("result").path("fallbackReason").asText()).isEqualTo("GLOBAL_LIMITER_UNAVAILABLE");
            assertThat(jobRow(key)).containsEntry("status", "SUCCEEDED")
                    .containsEntry("result_source", "RULES").containsEntry("provider_outcome", "NOT_SENT");
            assertThat(CALLS).hasValue(0);
            assertThat(json(ok(post(ownerB, change, key)))).isEqualTo(done);
        } finally {
            proxy.enable();
        }
        providerStatus = 429;
        UUID providerRejected = UUID.randomUUID();
        var retry = command(current(ownerB), "GENERATE").put("ai", true);
        var returned = json(ok(post(ownerB, retry, providerRejected)));
        assertThat(returned.at("/result/fallbackReason").asText()).isEqualTo("MODEL_REQUEST_FAILED");
        assertThat(jobRow(providerRejected)).containsEntry("status", "SUCCEEDED")
                .containsEntry("result_source", "RULES").containsEntry("provider_outcome", "RESPONSE_OBSERVED");
        try (var disabled = startApplication(true, false); var original = startApplication(false, false)) {
            var noModel = Browser.signIn(disabled, OWNER);
            var noJobs = Browser.signIn(original, OWNER);
            assertThat(json(ok(post(noModel, change, key))).path("jobId").asText()).isNotEmpty();
            assertThat(json(ok(status(noModel, key))).path("status").asText()).isEqualTo("SUCCEEDED");
            var fallback = json(ok(post(noModel, command(current(noModel), "GENERATE").put("ai", true))));
            assertThat(fallback.path("draft").path("source").asText()).isEqualTo("RULES");
            assertThat(fallback.has("jobId")).isFalse();
            var legacy = json(ok(post(noJobs, command(current(noJobs), "GENERATE").put("ai", true))));
            assertThat(legacy.has("jobId")).isFalse();
            assertThat(legacy.path("draft").path("source").asText()).isEqualTo("RULES");
            error(status(noJobs, key), 404, "NOT_FOUND");
        }
        assertThat(CALLS).hasValue(1);
    }

    @Test
    void estimateOrFeedbackEvidenceChangesInvalidateInflightBusinessResults() throws Exception {
        for (boolean changeFeedback : new boolean[]{false, true}) {
            jdbc.update("DELETE FROM focusbuddy.schedule_day WHERE user_id = ?", ownerA.userId());
            jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ?", ownerA.userId());
            long task = task();
            var ready = windows();
            long event = changeFeedback ? feedback(task) : 0;
            var command = command(ready, "GENERATE").put("ai", true);
            if (changeFeedback) command.put("feedbackEventId", event);
            var key = UUID.randomUUID();
            var gate = blockProvider();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    var first = pool.submit(() -> post(ownerA, command, key));
                    gate.awaitEntry();
                    if (changeFeedback) {
                        assertThat(jdbc.update("DELETE FROM focusbuddy.task_event WHERE user_id = ? AND id = ?",
                                ownerB.userId(), event)).isEqualTo(1);
                    } else {
                        long step = ready.path("tasks").get(0).path("steps").get(0).path("ref").path("stepId").asLong();
                        ok(ownerB.write("PUT", DAY + "/estimate?zone=UTC",
                                "{\"ref\":{\"taskId\":" + task + ",\"stepId\":" + step + "},\"minutes\":40}"));
                    }
                    gate.release();
                    error(first.get(15, TimeUnit.SECONDS), 409, "SCHEDULE_CONFLICT");
                    assertThat(jobRow(key)).containsEntry("provider_outcome", "RESPONSE_OBSERVED");
                    assertThat(current(ownerB).path("draft").isNull()).isTrue();
                } finally {
                    gate.release();
                }
            }
        }
        assertThat(CALLS).hasValue(2);
    }

    @Test
    void taskCompletionAndConfirmedBlocksAreRecheckedBeforeSaving() throws Exception {
        for (boolean confirm : new boolean[]{false, true}) {
            jdbc.update("DELETE FROM focusbuddy.schedule_day WHERE user_id = ?", ownerA.userId());
            jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ?", ownerA.userId());
            long task = task();
            var ready = json(ok(post(ownerA, command(windows(), "GENERATE").put("ai", false))));
            var input = command(ready, "GENERATE").put("ai", true);
            UUID key = UUID.randomUUID();
            var gate = blockProvider();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    var first = pool.submit(() -> post(ownerA, input, key));
                    gate.awaitEntry();
                    if (confirm) {
                        var command = command(ready, "CONFIRM");
                        command.set("blocks", ready.path("draft").path("blocks"));
                        ok(post(ownerB, command));
                    } else {
                        ok(ownerB.write("POST", "/tasks/" + task + "/complete", null));
                    }
                    var authoritative = current(ownerB);
                    gate.release();
                    error(first.get(15, TimeUnit.SECONDS), 409, "SCHEDULE_CONFLICT");
                    assertThat(current(ownerA)).isEqualTo(authoritative);
                    assertThat(jobRow(key)).containsEntry("provider_outcome", "RESPONSE_OBSERVED");
                } finally {
                    gate.release();
                }
            }
        }
        assertThat(CALLS).hasValue(2);
    }

    @Test
    void lostHttpResponseReplaysTheCommittedDraftWithoutAnotherCall() throws Exception {
        task();
        var ready = windows();
        var input = command(ready, "GENERATE").put("ai", true);
        UUID key = UUID.randomUUID();
        var gate = blockProvider();
        var disconnected = ownerA.writeAsync(DAY, input.toString(), key.toString());
        try {
            gate.awaitEntry();
            assertThat(disconnected.cancel(true)).isTrue();
        } finally {
            gate.release();
        }
        await().atMost(Duration.ofSeconds(12)).untilAsserted(() ->
                assertThat(jobRow(key)).containsEntry("status", "SUCCEEDED"));
        var replay = json(ok(post(ownerB, input, key))).path("result");
        assertThat(replay.path("version").asLong()).isEqualTo(ready.path("version").asLong() + 1);
        assertThat(current(ownerB).path("draft")).isEqualTo(replay.path("draft"));
        assertThat(CALLS).hasValue(1);
    }

    private static ConfigurableApplicationContext startApplication(boolean jobs, boolean model) {
        return new SpringApplicationBuilder(FocusBuddyApplication.class, AdmissionFixture.class).run(
                "--spring.config.location=classpath:/application.yml", "--spring.profiles.active=local",
                "--server.port=0", "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(), "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + PASSWORD, "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false", "--focusbuddy.wechat.enabled=false",
                "--focusbuddy.redis.enabled=true", "--spring.data.redis.host=" + TOXIPROXY.getHost(),
                "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(PROXY_PORT), "--spring.data.redis.password=" + PASSWORD,
                "--spring.data.redis.timeout=300ms", "--focusbuddy.schedule.qwen-enabled=" + model,
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + provider.getAddress().getPort(),
                "--spring.ai.dashscope.chat.options.multi-model=false",
                "--focusbuddy.ai.schedule-jobs.enabled=" + jobs);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class AdmissionFixture {
        @Primary
        @Bean
        AiJobAdmission controllableScheduleAdmission() {
            return (user, job) -> ADMISSION.get().authorize(user, job);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            var request = JSON.readTree(exchange.getRequestBody());
            var messages = request.path("input").path("messages");
            var input = JSON.readTree(messages.get(messages.size() - 1).path("content").asText());
            CALLS.incrementAndGet();
            var gate = RESPONSE_GATE.getAndSet(null);
            if (gate != null) gate.hold();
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
            String output = JSON.createObjectNode().set("blocks", blocks).toString();
            var body = JSON.writeValueAsBytes(Map.of("request_id", "fixture", "output", Map.of("choices", List.of(Map.of(
                    "finish_reason", "stop", "message", Map.of("role", "assistant", "content", output)))),
                    "usage", Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(providerStatus, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static long task() throws Exception {
        var created = ownerA.write("POST", "/tasks", """
                {"title":"Read the test notes","steps":["Open them","Write one question"]}
                """, UUID.randomUUID().toString());
        return json(ok(created)).path("id").asLong();
    }

    private static long feedback(long task) throws Exception {
        return json(ok(ownerA.write("POST", "/tasks/" + task + "/feedback", "{\"reportedStarted\":false}")))
                .path("id").asLong();
    }

    private static JsonNode windows() throws Exception {
        var command = command(current(ownerA), "WINDOWS");
        command.set("windows", JSON.readTree("""
                [{"startsAt":"2035-12-10T09:00:00Z","endsAt":"2035-12-10T18:00:00Z"}]
                """));
        return json(ok(post(ownerA, command)));
    }

    private static ObjectNode command(JsonNode view, String action) {
        return JSON.createObjectNode().put("action", action).put("version", view.path("version").asLong())
                .put("basis", view.path("basis").asText()).put("zone", "UTC");
    }

    private static JsonNode current(Browser browser) throws Exception {
        return json(ok(browser.send("GET", DAY + "?zone=UTC", null, null)));
    }

    private static HttpResponse<String> post(Browser browser, ObjectNode change, UUID... key) throws Exception {
        return browser.write("POST", DAY, change.toString(), Arrays.stream(key).map(UUID::toString).toArray(String[]::new));
    }

    private static HttpResponse<String> status(Browser browser, UUID requestId) throws Exception {
        return browser.send("GET", JOBS + requestId, null, null);
    }

    private static Map<String, Object> jobRow(UUID request) {
        return jdbc.queryForMap("""
                SELECT j.id, j.status, j.lease_until, j.error_code, j.provider_outcome, j.result_source
                FROM focusbuddy.ai_job_request r JOIN focusbuddy.ai_job j ON r.job_id = j.id
                WHERE r.request_id = ?
                """, request);
    }

    private static void assertRejected(UUID key, String code) throws Exception {
        assertThat(jobRow(key)).containsEntry("status", "REJECTED").containsEntry("error_code", code)
                .containsEntry("lease_until", null);
        assertThat(json(ok(status(ownerA, key))).path("result").isNull()).isTrue();
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(200);
        return response;
    }

    private static String accepted(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(202);
        return json(response).path("jobId").asText();
    }

    private static void error(HttpResponse<String> response, int expected, String code) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(expected);
        assertThat(json(response).path("code").asText()).isEqualTo(code);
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
                    assertThat(bindings).singleElement().satisfies(binding -> assertThat(binding.getHostIp()).isEqualTo("127.0.0.1"));
                });
    }

    private static Gate blockProvider() {
        var gate = new Gate();
        RESPONSE_GATE.set(gate);
        return gate;
    }

    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void awaitEntry() throws InterruptedException {
            assertThat(entered.await(12, TimeUnit.SECONDS)).as("provider received the request").isTrue();
        }

        void hold() throws IOException {
            entered.countDown();
            try {
                if (!released.await(18, TimeUnit.SECONDS)) throw new IOException("Fixture gate timed out");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Fixture gate interrupted");
            }
        }

        void release() {
            released.countDown();
        }
    }
}
