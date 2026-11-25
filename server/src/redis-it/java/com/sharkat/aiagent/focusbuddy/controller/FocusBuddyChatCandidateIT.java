package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.controller.TaskSuggestionJobPostgresIT.Browser;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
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
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.Resource;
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

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.sha256;

@Testcontainers
class FocusBuddyChatCandidateIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHAT = "/chat";
    private static final String STREAM = CHAT + "/stream";
    private static final String INPUT = "{\"message\":\"Help me begin\"}";
    private static final String CANDIDATE = "{\"title\":\" Plan \",\"steps\":[\"  Read  \",\"Open\"]}";
    private static final String OWNER = "r4a_owner";
    private static final String PASSWORD = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private static final String SCOPE = "r4a-" + PASSWORD.substring(0, 8);
    private static final int PG_PORT = 8666;
    private static final int REDIS_PORT = 8667;
    private static final int GATE_LOCK = 164016;
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static final AtomicReference<ModelScript> SCRIPT = new AtomicReference<>();
    private static final UUID PRE_V016_JOB = UUID.randomUUID();
    private static final UUID PRE_V016_REQUEST = UUID.randomUUID();
    private static final UUID PRE_V016_CANDIDATE = UUID.randomUUID();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK).withNetworkAliases("postgres").withDatabaseName("focusbuddy_r4a_it")
            .withUsername("fb_r4a_it").withPassword(PASSWORD);

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(
            System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm")))
            .withNetwork(NETWORK).withNetworkAliases("redis").withEnv("REDIS_PASSWORD", PASSWORD)
            .withTmpFs(Map.of("/data", "rw"))
            .withCopyFileToContainer(MountableFile.forHostPath("../deploy/showcase/redis-entrypoint.sh"),
                    "/opt/focusbuddy/redis-entrypoint.sh").withCommand("sh", "/opt/focusbuddy/redis-entrypoint.sh");

    @Container
    static final ToxiproxyContainer TOXIPROXY = loopback(new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0"))
            .withNetwork(NETWORK);

    private static DriverManagerDataSource direct;
    private static JdbcTemplate jdbc;
    private static Proxy pgProxy;
    private static HttpServer provider;
    private static ExecutorService workers;
    private static ConfigurableApplicationContext app;
    private static Browser owner;
    private static Browser other;

    @BeforeAll
    static void start() throws Exception {
        verifyLoopback(POSTGRES, 5432);
        for (int port : List.of(8474, PG_PORT, REDIS_PORT)) verifyLoopback(TOXIPROXY, port);
        direct = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), PASSWORD);
        jdbc = new JdbcTemplate(direct);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("focusbuddy_r4a_it");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class)).isBetween(160000, 169999);
        var migrations = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        Arrays.sort(migrations, Comparator.comparing(Resource::getFilename));
        assertThat(migrations).hasSize(17);
        assertThat(migrations[15].getFilename()).isEqualTo("V016__agent_candidate_slots.sql");
        new ResourceDatabasePopulator(Arrays.copyOf(migrations, 15)).execute(direct);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(redis("INFO server")).contains("redis_version:7.4.12"));
        var toxiproxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474));
        pgProxy = toxiproxy.createProxy("r4a-postgres", "0.0.0.0:" + PG_PORT, "postgres:5432");
        toxiproxy.createProxy("r4a-redis", "0.0.0.0:" + REDIS_PORT, "redis:6379");
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(workers);
        provider.createContext("/", FocusBuddyChatCandidateIT::respond);
        provider.start();
        app = startApp(true);
        assertThat(app.getBeansOfType(SessionRepository.class).values()).singleElement().isInstanceOf(JdbcIndexedSessionRepository.class);
        Browser.register(app, OWNER);
        Browser.register(app, "r4a_other");
        owner = Browser.signIn(app, OWNER);
        other = Browser.signIn(app, "r4a_other");
        // Before V016 exists, the upgraded binary must still support manual save and replay.
        UUID manualKey = UUID.randomUUID();
        var manual = json(owner.write("POST", "/tasks", CANDIDATE, manualKey.toString()), 200);
        assertThat(json(owner.write("POST", "/tasks", CANDIDATE, manualKey.toString()), 200)).isEqualTo(manual);
        assertThat(jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ? AND client_request_id = ?",
                owner.userId(), manualKey)).isEqualTo(1);
        seedV015Candidate();
        new ResourceDatabasePopulator(migrations[15], migrations[16]).execute(direct);
    }

    @BeforeEach
    void resetFixture() throws Exception {
        redis("FLUSHDB"); // This container is exclusive to this fixture.
        MODEL_CALLS.set(0);
        SCRIPT.set(exchange -> tools(exchange, call("a", CANDIDATE)));
    }

    @AfterAll
    static void stop() {
        if (app != null) app.close();
        if (provider != null) provider.stop(0);
        if (workers != null) workers.shutdownNow();
    }

    @Test
    void distinctSameArgumentsAndRepeatedProviderIdKeepIndependentStableSlots() throws Exception {
        var first = call("a", CANDIDATE);
        SCRIPT.set(exchange -> tools(exchange, first, first, call("b", CANDIDATE),
                call("c", "{\"title\":\" Other title \",\"category\":\" study  \",\"steps\":[\"Open\",\"Read\"]}")));
        UUID key = UUID.randomUUID();
        var delivered = json(post(CHAT, key), 200);
        var actions = actions(delivered);
        assertThat(actions).hasSize(3);
        assertThat(actions.stream().map(action -> action.path("requestId").asText())).doesNotHaveDuplicates();
        assertThat(snapshot(actions.get(0))).isEqualTo(snapshot(actions.get(1)))
                .isEqualTo(JSON.readTree("{\"title\":\"Plan\",\"category\":\"general\",\"steps\":[\"Read\",\"Open\"]}"));
        assertThat(snapshot(actions.get(2))).isEqualTo(JSON.readTree(
                "{\"title\":\"Other title\",\"category\":\"study\",\"steps\":[\"Open\",\"Read\"]}"));
        var slots = slots(jobId(key));
        assertThat(slots).extracting(row -> row.get("source_call_index")).containsExactly(1, 3, 4);
        assertThat(slots).extracting(row -> row.get("confirmation_key").toString())
                .containsExactlyElementsOf(actions.stream().map(action -> action.path("requestId").asText()).toList());
        assertThat(actions(json(post(CHAT, key), 200))).isEqualTo(actions);
        assertThat(actions(done(post(STREAM, key).body()))).isEqualTo(actions);
        assertThat(actions(json(get(owner, key), 200).path("result"))).isEqualTo(actions);
        assertThat(MODEL_CALLS).hasValue(1);
        noBusinessWrites();
    }

    @Test
    void committedCandidateSurvivesDroppedClientResponseAndAppRestart() throws Exception {
        UUID key = UUID.randomUUID();
        UUID candidate;
        try (var gate = new CommitGate(true); var body = owner.openStream(STREAM, INPUT, key).body()) {
            gate.awaitWriter();
            body.close();
            gate.release();
            await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(status(key)).isEqualTo("SUCCEEDED"));
            candidate = (UUID) slots(jobId(key)).getFirst().get("confirmation_key");
        }
        app.close();
        app = startApp(true);
        owner = Browser.signIn(app, OWNER);
        other = Browser.signIn(app, "r4a_other");
        assertThat(actions(json(get(owner, key), 200).path("result"))).singleElement()
                .satisfies(action -> assertThat(action.path("requestId").asText()).isEqualTo(candidate.toString()));
        assertThat(MODEL_CALLS).hasValue(1);
        noBusinessWrites();
    }

    @Test
    void sseRestAndGetDeliverOnlyAfterCandidateAndSuccessCommit() throws Exception {
        UUID key = UUID.randomUUID();
        try (var gate = new CommitGate(true); var body = owner.openStream(STREAM, INPUT, key).body();
             var stream = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            gate.awaitWriter(); // Both writes have executed; COMMIT is waiting on the deferred trigger.
            var job = json(get(owner, key), 200);
            assertThat(job.path("status").asText()).isEqualTo("RUNNING");
            assertThat(job.path("result").isNull()).isTrue();
            assertThat(slots(jobId(key))).isEmpty();
            // The replay's admission check can wait on the finishing transaction's user lock.
            var restReplay = owner.writeAsync(CHAT, INPUT, key.toString());
            var before = new StringBuilder();
            while (!before.toString().contains("\"phase\":\"finished\"")) {
                String line = stream.readLine();
                assertThat(line).isNotNull();
                before.append(line).append('\n');
            }
            assertNoCandidate(before.toString());
            var tail = workers.submit(() -> {
                var text = new StringBuilder();
                for (String line; (line = stream.readLine()) != null; ) text.append(line).append('\n');
                return text.toString();
            });
            assertThatThrownBy(() -> tail.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThatThrownBy(() -> restReplay.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            gate.release();
            var shipped = actions(done(before.toString() + tail.get(10, TimeUnit.SECONDS)));
            assertThat(shipped).hasSize(1);
            assertThat(actions(json(restReplay.get(10, TimeUnit.SECONDS), 200))).isEqualTo(shipped);
            assertThat(actions(json(get(owner, key), 200).path("result"))).isEqualTo(shipped);
            assertThat(jdbc.queryForObject("""
                    SELECT j.xmin = s.xmin FROM focusbuddy.ai_job j
                    JOIN focusbuddy.agent_candidate_slot s ON (s.user_id,s.job_id) = (j.user_id,j.id)
                    WHERE j.id = ? AND j.status = 'SUCCEEDED'
                    """, Boolean.class, jobId(key))).isTrue();
            noBusinessWrites();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedTerminalWriteRollsBackEveryCandidateAndSseDelivery(boolean suppressUpdate) throws Exception {
        UUID key = UUID.randomUUID();
        installTrigger(false, suppressUpdate ? "RETURN NULL;" : "RAISE EXCEPTION 'R4-A integration failure';");
        try {
            var response = post(STREAM, key);
            assertThat(response.body()).contains("event: app_error", "STORAGE_UNAVAILABLE");
            assertNoCandidate(response.body());
            assertThat(slots(jobId(key))).isEmpty();
            assertThat(status(key)).isEqualTo("RUNNING");
        } finally {
            removeTrigger();
        }
        noBusinessWrites();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiredOrReplacedExecutionCannotPersistCandidates(boolean replaceGeneration) throws Exception {
        UUID key = UUID.randomUUID();
        var called = new CountDownLatch(1);
        var respond = new CountDownLatch(1);
        SCRIPT.set(exchange -> {
            called.countDown();
            if (!respond.await(10, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for the test fence");
            tools(exchange, call("a", CANDIDATE));
        });
        var pending = owner.writeAsync(STREAM, INPUT, key.toString());
        try {
            assertThat(called.await(10, TimeUnit.SECONDS)).isTrue();
            UUID job = jobId(key);
            if (replaceGeneration) {
                jdbc.update("UPDATE focusbuddy.ai_job SET generation = generation + 1, send_intent_generation = generation + 1 WHERE id = ?", job);
            } else {
                jdbc.update("UPDATE focusbuddy.ai_job SET lease_until = clock_timestamp() - interval '1 second' WHERE id = ?", job);
            }
            respond.countDown();
            assertNoCandidate(pending.get(15, TimeUnit.SECONDS).body());
            assertThat(slots(job)).isEmpty();
            assertThat(status(key)).isEqualTo(replaceGeneration ? "RUNNING" : "FAILED");
        } finally {
            respond.countDown();
        }
        noBusinessWrites();
    }

    @Test
    void postgresProxyDisconnectBeforeCommitRollsBackCandidates() throws Exception {
        UUID key = UUID.randomUUID();
        try (var gate = new CommitGate(false); var body = owner.openStream(STREAM, INPUT, key).body()) {
            var pending = workers.submit(() -> readFaultedStream(body));
            gate.awaitWriter();
            pgProxy.disable();
            try {
                gate.release();
                assertFaultWithoutCandidate(pending.get(15, TimeUnit.SECONDS));
            } finally {
                pgProxy.enable();
            }
        }
        assertThat(slots(jobId(key))).isEmpty();
        assertThat(status(key)).isEqualTo("RUNNING");
        noBusinessWrites();
    }

    @Test
    void lostPostgresCommitReplyRecoversAlreadyCommittedSlotsWithoutAnotherModelCall() throws Exception {
        UUID key = UUID.randomUUID();
        try (var gate = new CommitGate(true); var body = owner.openStream(STREAM, INPUT, key).body()) {
            var pending = workers.submit(() -> readFaultedStream(body));
            gate.awaitWriter();
            var delay = pgProxy.toxics().latency("commit-reply-delay", ToxicDirection.DOWNSTREAM, 12000);
            try {
                gate.release();
                await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(status(key)).isEqualTo("SUCCEEDED"));
                assertFaultWithoutCandidate(pending.get(20, TimeUnit.SECONDS));
            } finally {
                delay.remove();
            }
        }
        var slot = slots(jobId(key)).getFirst();
        assertThat(actions(json(post(CHAT, key), 200))).singleElement().satisfies(action ->
                assertThat(action.path("requestId").asText()).isEqualTo(slot.get("confirmation_key").toString()));
        assertThat(MODEL_CALLS).hasValue(1);
        noBusinessWrites();
    }

    @Test
    void expiryPurgesSnapshotAtomicallyAndRetainsMappingAndGoneReplay() throws Exception {
        UUID key = UUID.randomUUID();
        assertThat(actions(json(post(CHAT, key), 200))).hasSize(1);
        UUID job = jobId(key);
        jdbc.update("""
                UPDATE focusbuddy.ai_job SET finished_at = clock_timestamp() - interval '2 days',
                    result_expires_at = clock_timestamp() - interval '1 day' WHERE id = ?
                """, job);
        assertGone(key, "CHAT_RESULT_EXPIRED");
        var before = slots(job).getFirst();
        assertThat(before.get("candidate_snapshot")).isNotNull();
        var repository = app.getBean(AiJobRepository.class);
        assertThat(repository.purgeExpiredResults(100)).isOne();
        assertThat(repository.purgeExpiredResults(100)).isZero();
        var after = slots(job).getFirst();
        for (String column : List.of("user_id", "job_id", "confirmation_key", "source_batch_id", "source_call_index")) {
            assertThat(after.get(column)).isEqualTo(before.get(column));
        }
        assertThat(after.get("candidate_snapshot")).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT j.result IS NULL AND j.xmin = s.xmin AND j.result_purged_at = s.snapshot_purged_at
                FROM focusbuddy.ai_job j JOIN focusbuddy.agent_candidate_slot s ON s.job_id = j.id WHERE j.id = ?
                """, Boolean.class, job)).isTrue();
        assertThat(json(get(owner, key), 200).path("resultAvailability").asText()).isEqualTo("EXPIRED");
        assertGone(key, "CHAT_RESULT_EXPIRED");
        assertThat(MODEL_CALLS).hasValue(1);
        noBusinessWrites();
    }

    @Test
    void unknownSlotAndOtherOwnerCannotReadCandidates() throws Exception {
        UUID key = UUID.randomUUID();
        json(post(CHAT, key), 200);
        UUID job = jobId(key);
        json(get(other, key), 404);
        assertThat(app.getBean(AiJobRepository.class).findAgentCandidateSlots(other.userId(), job)).isEmpty();
        assertThat(actions(json(other.write("POST", CHAT, INPUT, key.toString()), 200))).singleElement()
                .satisfies(action -> assertThat(action.path("requestId").asText())
                        .isNotEqualTo(slots(job).getFirst().get("confirmation_key").toString()));
        jdbc.update("DELETE FROM focusbuddy.agent_candidate_slot WHERE user_id = ? AND job_id = ?", owner.userId(), job);
        var recovery = json(get(owner, key), 200);
        assertThat(recovery.path("resultAvailability").asText()).isEqualTo("INVALIDATED");
        assertThat(recovery.path("result").isNull()).isTrue();
        assertGone(key, "CHAT_RESULT_UNAVAILABLE");
        noBusinessWrites();
    }

    @Test
    void invalidToolFieldsAndConflictingTransmissionDoNotWriteSlots() throws Exception {
        UUID invalid = UUID.randomUUID();
        SCRIPT.set(exchange -> tools(exchange, call("a", CANDIDATE.replace("{", "{\"deadlineAt\":\"2026-11-25T03:00:00Z\","))));
        assertThat(json(post(CHAT, invalid), 502).path("code").asText()).isEqualTo("TOOL_FAILURE");
        assertThat(slots(jobId(invalid))).isEmpty();
        UUID conflict = UUID.randomUUID();
        SCRIPT.set(exchange -> tools(exchange, call("a", CANDIDATE), call("a", CANDIDATE.replace("Plan", "Changed"))));
        assertThat(json(post(CHAT, conflict), 502).path("code").asText()).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(slots(jobId(conflict))).isEmpty();
        noBusinessWrites();
    }

    @Test
    void disabledJobFlagKeepsLegacyCandidateWithoutPersistingIt() throws Exception {
        try (var legacyApp = startApp(false)) {
            var legacy = Browser.signIn(legacyApp, OWNER);
            int rowCount = jdbc.queryForObject("SELECT count(*) FROM focusbuddy.agent_candidate_slot", Integer.class);
            int jobCount = jdbc.queryForObject("SELECT count(*) FROM focusbuddy.ai_job", Integer.class);
            var first = actions(json(legacy.write("POST", CHAT, INPUT), 200));
            var second = actions(done(legacy.write("POST", STREAM, INPUT).body()));
            assertThat(first).hasSize(1);
            assertThat(second).hasSize(1).isNotEqualTo(first);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.agent_candidate_slot", Integer.class)).isEqualTo(rowCount);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.ai_job", Integer.class)).isEqualTo(jobCount);
        }
        noBusinessWrites();
    }

    @Test
    void v016PreservesPreexistingJobsAndEnforcesOwnershipCallSlotAndSnapshotConstraints() throws Exception {
        assertThat(status(PRE_V016_REQUEST)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT result::text FROM focusbuddy.ai_job WHERE id = ?", String.class, PRE_V016_JOB))
                .contains(PRE_V016_CANDIDATE.toString());
        assertThat(slots(PRE_V016_JOB)).isEmpty();
        assertThat(json(get(owner, PRE_V016_REQUEST), 200).path("resultAvailability").asText()).isEqualTo("INVALIDATED");
        assertGone(PRE_V016_REQUEST, "CHAT_RESULT_UNAVAILABLE");
        assertThat(MODEL_CALLS).hasValue(0);
        UUID key = UUID.randomUUID();
        json(post(CHAT, key), 200);
        var row = slots(jobId(key)).getFirst();
        var repository = app.getBean(AiJobRepository.class);
        String valid = row.get("candidate_snapshot").toString();
        UUID batch = (UUID) row.get("source_batch_id");
        UUID job = jobId(key);
        assertThatThrownBy(() -> repository.insertAgentCandidateSlot(other.userId(), job, 1, 2, batch, 2, UUID.randomUUID(), valid))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_agent_candidate_job");
        assertThatThrownBy(() -> repository.insertAgentCandidateSlot(owner.userId(), job, 1, 2, batch, 1, UUID.randomUUID(), valid))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uq_agent_candidate_call");
        assertThatThrownBy(() -> repository.insertAgentCandidateSlot(owner.userId(), job, 1, 1, batch, 2, UUID.randomUUID(), valid))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("pk_agent_candidate_slot");
        assertThatThrownBy(() -> repository.insertAgentCandidateSlot(owner.userId(), job, 1, 2, batch, 2,
                (UUID) row.get("confirmation_key"), valid)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_agent_candidate_confirmation");
        assertThatThrownBy(() -> repository.insertAgentCandidateSlot(owner.userId(), job, 1, 2, batch, 2, UUID.randomUUID(),
                valid.replace("{", "{\"deadlineAt\":null,"))).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_agent_candidate_snapshot");
        assertThat(slots(job)).hasSize(1);
        noBusinessWrites();
    }

    private static void seedV015Candidate() throws IOException {
        UUID conversation = UUID.randomUUID();
        var digest = sha256(JSON.createArrayNode().add("agent-chat:v1").add(JSON.readTree(INPUT).path("message").asText())
                .addNull().addNull().toString());
        String priorResult = """
                {"version":1,"evidenceShown":[],"reply":{"reply":"V015 candidate", "conversationId":"%s",
                 "evidence_record_ids":[],"evidence_status":"GENERAL_ADVICE","evidence_records":[],"toolResults":[
                 {"toolName":"create_micro_task","result":{"code":"PENDING_CONFIRMATION","pendingAction":
                 {"type":"CREATE_MICRO_TASK","requestId":"%s","candidate":%s}}}]}}
                """.formatted(conversation, PRE_V016_CANDIDATE, CANDIDATE);
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job(id,user_id,operation,status,input_digest,user_admission_required,
                    user_admission_approved_at,agent_conversation_id,generation,send_intent_generation,send_intent_at,
                    finished_at,result,result_expires_at)
                VALUES (?,?,'AGENT_CHAT','SUCCEEDED',?,TRUE,clock_timestamp(),?,1,1,clock_timestamp(),
                    clock_timestamp(),CAST(? AS jsonb),clock_timestamp()+interval '1 day')
                """, PRE_V016_JOB, owner.userId(), digest, conversation, priorResult);
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job_request(user_id,request_id,operation,request_digest,job_id)
                VALUES (?,?,'AGENT_CHAT',?,?)
                """, owner.userId(), PRE_V016_REQUEST, digest, PRE_V016_JOB);
    }

    private static ConfigurableApplicationContext startApp(boolean jobsEnabled) {
        String pgUrl = "jdbc:postgresql://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(PG_PORT)
                + "/" + POSTGRES.getDatabaseName() + "?socketTimeout=4&connectTimeout=2";
        return new SpringApplicationBuilder(FocusBuddyApplication.class).run(
                "--spring.config.location=classpath:/application.yml", "--spring.profiles.active=local",
                "--server.port=0", "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + pgUrl, "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + PASSWORD, "--spring.datasource.hikari.connection-timeout=1500",
                "--spring.session.jdbc.cleanup-cron=-", "--focusbuddy.expiry.enabled=false", "--focusbuddy.wechat.enabled=false",
                "--focusbuddy.redis.enabled=true", "--spring.data.redis.host=" + TOXIPROXY.getHost(),
                "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(REDIS_PORT), "--spring.data.redis.password=" + PASSWORD,
                "--spring.data.redis.timeout=500ms", "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + provider.getAddress().getPort(),
                "--spring.ai.dashscope.chat.options.multi-model=false", "--focusbuddy.ai.agent-jobs.enabled=" + jobsEnabled,
                "--focusbuddy.ai.task-suggestion-jobs.redis-scope=" + SCOPE);
    }

    private static <T extends GenericContainer<?>> T loopback(T container) {
        container.withCreateContainerCmdModifier(cmd -> {
            var ports = new Ports();
            for (var port : cmd.getExposedPorts()) ports.bind(port, Ports.Binding.bindIp("127.0.0.1"));
            cmd.getHostConfig().withPortBindings(ports);
        });
        return container;
    }

    private static void verifyLoopback(GenericContainer<?> container, int port) {
        assertThat(container.getMappedPort(port)).isNotIn(5432, 6379, 15432, 16379);
        assertThat(container.getContainerInfo().getNetworkSettings().getPorts().getBindings())
                .anySatisfy((exposed, bindings) -> {
                    assertThat(exposed.getPort()).isEqualTo(port);
                    assertThat(bindings).singleElement().satisfies(binding -> assertThat(binding.getHostIp()).isEqualTo("127.0.0.1"));
                });
    }

    private static String redis(String command) throws IOException, InterruptedException {
        var result = REDIS.execInContainer("sh", "-c", "export REDISCLI_AUTH=\"$REDIS_PASSWORD\"; exec redis-cli " + command);
        assertThat(result.getExitCode()).isZero();
        return result.getStdout().strip();
    }

    private static void installTrigger(boolean deferred, String action) {
        jdbc.execute("""
                CREATE FUNCTION focusbuddy.r4a_test_gate() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    %s
                    RETURN NEW;
                END $$;
                """.formatted(action));
        String timing = deferred
                ? "CONSTRAINT TRIGGER r4a_test_gate AFTER UPDATE ON focusbuddy.ai_job DEFERRABLE INITIALLY DEFERRED"
                : "TRIGGER r4a_test_gate BEFORE UPDATE ON focusbuddy.ai_job";
        jdbc.execute("CREATE " + timing + " FOR EACH ROW WHEN (NEW.status = 'SUCCEEDED')"
                + " EXECUTE FUNCTION focusbuddy.r4a_test_gate()");
    }

    private static void removeTrigger() {
        jdbc.execute("DROP TRIGGER IF EXISTS r4a_test_gate ON focusbuddy.ai_job; DROP FUNCTION IF EXISTS focusbuddy.r4a_test_gate()");
    }

    private static final class CommitGate implements AutoCloseable {
        private final Connection lock;

        private CommitGate(boolean deferred) throws SQLException {
            lock = direct.getConnection();
            try {
                executeLock("pg_advisory_lock");
                installTrigger(deferred, "PERFORM pg_advisory_xact_lock(" + GATE_LOCK + ");");
            } catch (SQLException | RuntimeException failure) {
                lock.close();
                throw failure;
            }
        }

        private void executeLock(String function) throws SQLException {
            try (var statement = lock.createStatement()) {
                statement.execute("SELECT " + function + "(" + GATE_LOCK + ")");
            }
        }

        void awaitWriter() {
            await().atMost(Duration.ofSeconds(10)).until(() -> Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT exists(SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND objid = ? AND NOT granted)
                    """, Boolean.class, GATE_LOCK)));
        }

        void release() throws SQLException {
            executeLock("pg_advisory_unlock");
        }

        @Override public void close() throws SQLException {
            lock.close();
            removeTrigger();
        }
    }

    private static HttpResponse<String> post(String path, UUID key) throws Exception {
        return owner.write("POST", path, INPUT, key.toString());
    }

    private static HttpResponse<String> get(Browser browser, UUID key) throws Exception {
        return browser.send("GET", CHAT + "/jobs/" + key, null, null);
    }

    private static JsonNode json(HttpResponse<String> response, int status) throws IOException {
        assertThat(response.statusCode()).as("HTTP %s", response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static JsonNode done(String body) throws IOException {
        var frames = Arrays.stream(body.split("\n\n")).filter(frame -> frame.startsWith("event: done\ndata: ")).toList();
        assertThat(frames).as("SSE %s", body).hasSize(1);
        assertThat(body).doesNotContain("event: app_error");
        return JSON.readTree(frames.getFirst().substring("event: done\ndata: ".length()));
    }

    private static void assertNoCandidate(String body) {
        assertThat(body).doesNotContain("event: done", "pendingAction", "PENDING_CONFIRMATION", "\"title\":\"Plan\"");
    }

    private static FaultedStream readFaultedStream(InputStream input) {
        var bytes = new ByteArrayOutputStream();
        try {
            input.transferTo(bytes);
            return new FaultedStream(bytes.toString(StandardCharsets.UTF_8), false);
        } catch (IOException disconnected) {
            return new FaultedStream(bytes.toString(StandardCharsets.UTF_8), true);
        }
    }

    private static void assertFaultWithoutCandidate(FaultedStream stream) {
        assertThat(stream.body()).contains("\"phase\":\"finished\"");
        assertNoCandidate(stream.body());
        if (!stream.disconnected()) assertThat(stream.body()).contains("event: app_error");
    }

    private record FaultedStream(String body, boolean disconnected) {}

    private static void assertGone(UUID key, String code) throws Exception {
        for (String path : List.of(CHAT, STREAM)) assertThat(json(post(path, key), 410).path("code").asText()).isEqualTo(code);
    }

    private static List<JsonNode> actions(JsonNode reply) {
        var actions = new ArrayList<JsonNode>();
        for (JsonNode tool : reply.path("toolResults")) {
            if (tool.path("result").path("code").asText().equals("PENDING_CONFIRMATION")) {
                actions.add(tool.path("result").path("pendingAction"));
            }
        }
        return actions;
    }

    private static JsonNode snapshot(JsonNode action) {
        var candidate = JSON.createObjectNode();
        for (String field : List.of("title", "category", "steps")) candidate.set(field, action.path("candidate").path(field));
        return candidate;
    }

    private static UUID jobId(UUID request) {
        return jdbc.queryForObject("SELECT job_id FROM focusbuddy.ai_job_request WHERE user_id = ? AND request_id = ?",
                UUID.class, owner.userId(), request);
    }

    private static String status(UUID request) {
        return jdbc.queryForObject("SELECT status FROM focusbuddy.ai_job WHERE id = ?", String.class, jobId(request));
    }

    private static List<Map<String, Object>> slots(UUID job) {
        return jdbc.queryForList("SELECT * FROM focusbuddy.agent_candidate_slot WHERE job_id = ? ORDER BY slot_no", job);
    }

    private static void noBusinessWrites() {
        assertThat(jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM focusbuddy.task) + (SELECT count(*) FROM focusbuddy.task_step)
                    + (SELECT count(*) FROM focusbuddy.task_event) + (SELECT count(*) FROM focusbuddy.focus_session)
                """, Long.class)).isZero();
    }

    private static Map<String, ?> call(String id, String args) {
        return Map.of("id", id, "type", "function", "function", Map.of("name", "create_micro_task", "arguments", args));
    }

    @SafeVarargs
    private static void tools(HttpExchange exchange, Map<String, ?>... calls) throws IOException {
        var message = Map.of("role", "assistant", "content", "", "tool_calls", Arrays.asList(calls));
        var body = JSON.writeValueAsString(Map.of("request_id", "r4a-fixture", "output",
                Map.of("choices", List.of(Map.of("finish_reason", "tool_calls", "message", message))),
                "usage", Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
        boolean streaming = "enable".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("X-DashScope-SSE"));
        exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
        byte[] response = (streaming ? "data: " + body + "\n\ndata: [DONE]\n\n" : body).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, streaming ? 0 : response.length);
        exchange.getResponseBody().write(response);
    }

    private static void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            MODEL_CALLS.incrementAndGet();
            SCRIPT.get().respond(exchange);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private interface ModelScript {
        void respond(HttpExchange exchange) throws IOException, InterruptedException;
    }
}
