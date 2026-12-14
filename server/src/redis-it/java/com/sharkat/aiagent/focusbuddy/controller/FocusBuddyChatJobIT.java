package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.controller.TaskSuggestionJobPostgresIT.Browser;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskCreateRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.redis.RedisGlobalModelRateLimiter;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskCreationConfirmation;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.sha256;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Testcontainers
class FocusBuddyChatJobIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHAT = "/chat";
    private static final String STREAM = CHAT + "/stream";
    private static final String JOBS = CHAT + "/jobs/";
    private static final String INPUT = "{\"message\":\"Help me begin\"}";
    private static final String FINAL = "{\"reply\":\"Open the notes.\",\"evidence_record_ids\":[],\"evidence_claims\":[]}";
    private static final String TASK = "{\"title\":\"Confirmed fixture task\",\"steps\":[\"Open notes\",\"Write one line\"]}";
    private static final int PROXY_PORT = 8666;
    private static final String PASSWORD = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private static final String SCOPE = "r3b2-" + PASSWORD.substring(0, 8);
    private static final Network NETWORK = Network.newNetwork();
    private static final String REDIS_IMAGE = System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK).withDatabaseName("focusbuddy_r3b2_it").withUsername("fb_r3b2_it").withPassword(PASSWORD);
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
            .withNetwork(NETWORK).withNetworkAliases("redis").withEnv("REDIS_PASSWORD", PASSWORD)
            .withTmpFs(Map.of("/data", "rw"))
            .withCopyFileToContainer(MountableFile.forHostPath("../deploy/showcase/redis-entrypoint.sh"),
                    "/opt/focusbuddy/redis-entrypoint.sh").withCommand("sh", "/opt/focusbuddy/redis-entrypoint.sh");
    @Container
    static final ToxiproxyContainer TOXIPROXY = loopback(new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0"))
            .withNetwork(NETWORK);

    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicReference<ModelScript> SCRIPT = new AtomicReference<>();
    private static ConfigurableApplicationContext appA;
    private static ConfigurableApplicationContext appB;
    private static Browser ownerA;
    private static Browser ownerB;
    private static Browser other;
    private static Proxy proxy;
    private static JdbcTemplate jdbc;
    private static HttpServer provider;
    private static ExecutorService providerThreads;
    private static String redisRunId;

    @BeforeAll
    static void start() throws Exception {
        verifyMapping(POSTGRES, 5432);
        verifyMapping(TOXIPROXY, 8474);
        verifyMapping(TOXIPROXY, PROXY_PORT);
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), PASSWORD);
        jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("focusbuddy_r3b2_it");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class)).isBetween(160000, 169999);
        var ddl = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        Arrays.sort(ddl, Comparator.comparing(Resource::getFilename));
        assertThat(ddl).hasSize(18);
        new ResourceDatabasePopulator(Arrays.copyOf(ddl, 14)).execute(source);
        long legacy = jdbc.queryForObject("INSERT INTO focusbuddy.app_user(display_name) VALUES ('Legacy') RETURNING id", Long.class);
        UUID legacyJob = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job(id,user_id,operation,status,user_admission_required)
                VALUES (?,?,'TASK_SUGGESTION','PENDING',TRUE)
                """, legacyJob, legacy);
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job_user_admission(job_id,user_id,operation,claim_owner,status,expires_at)
                VALUES (?,?,'TASK_SUGGESTION',?,'CLAIMED',clock_timestamp() + interval '1 minute')
                """, legacyJob, legacy, UUID.randomUUID());
        new ResourceDatabasePopulator(Arrays.copyOfRange(ddl, 14, ddl.length)).execute(source);
        assertThat(jdbc.queryForObject("SELECT status FROM focusbuddy.ai_job_user_admission WHERE job_id = ?", String.class, legacyJob))
                .isEqualTo("CLAIMED");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
        String info = redis("INFO", "server");
        if (REDIS_IMAGE.equals("redis:7.4.12-bookworm")) assertThat(info).contains("redis_version:7.4.12");
        redisRunId = info.lines().filter(line -> line.startsWith("run_id:")).findFirst().orElseThrow().substring(7);
        proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474))
                .createProxy("agent-jobs", "0.0.0.0:" + PROXY_PORT, "redis:6379");
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerThreads = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(providerThreads);
        provider.createContext("/", FocusBuddyChatJobIT::respond);
        provider.start();
        appA = app(true);
        appB = app(false);
        for (var app : List.of(appA, appB)) {
            assertThat(app.getBeansOfType(SessionRepository.class).values()).singleElement()
                    .isInstanceOf(JdbcIndexedSessionRepository.class);
        }
        Browser.register(appA, "r3b2_owner");
        Browser.register(appA, "r3b2_other");
        ownerA = Browser.signIn(appA, "r3b2_owner");
        ownerB = Browser.signIn(appB, "r3b2_owner");
        other = Browser.signIn(appB, "r3b2_other");
    }

    @AfterAll
    static void stop() {
        if (appA != null) appA.close();
        if (appB != null) appB.close();
        if (provider != null) provider.stop(0);
        if (providerThreads != null) providerThreads.shutdownNow();
    }

    @BeforeEach
    void resetWindows() throws Exception {
        proxy.enable();
        redis("DEL", globalKey(), userKey(ownerA), userKey(other));
        CALLS.set(0);
        SCRIPT.set((exchange, round) -> finalReply(exchange, FINAL));
        reset(appA.getBean(FocusBuddyAgent.class));
    }

    @Test
    void helpUsesOwnedProgressAndBindsJobToSelectedStep() throws Exception {
        var task = ok(ownerA.write("POST", "/tasks", """
                {"title":"Experiment","category":"study","steps":["Collect data","Compare values"]}
                """, UUID.randomUUID().toString()));
        long id = task.path("id").asLong();
        long first = task.path("steps").get(0).path("id").asLong();
        long second = task.path("steps").get(1).path("id").asLong();
        ok(ownerA.write("POST", "/tasks/" + id + "/steps/" + first + "/complete", ""));
        long session = ok(ownerA.write("POST", "/tasks/" + id + "/sessions",
                "{\"stepId\":" + second + ",\"durationSeconds\":1200}", UUID.randomUUID().toString())).path("id").asLong();
        var body = """
                {"message":"I am stuck","context":{"taskId":%d,"stepId":%d,"sessionId":%d}}
                """.formatted(id, second, session);
        var prompt = new java.util.concurrent.atomic.AtomicReference<String>();
        SCRIPT.set((exchange, round) -> {
            prompt.set(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            finalReply(exchange, FINAL);
        });
        UUID key = UUID.randomUUID();
        var result = done(post(ownerA, STREAM, body, key));
        assertThat(result.path("reply").asText()).isEqualTo("Open the notes.");
        assertThat(result.path("toolResults").size()).isOne();
        var summary = result.path("toolResults").get(0).path("result");
        assertThat(summary.path("task").path("completedStepCount").asInt()).isOne();
        assertThat(summary.path("session").path("id").asLong()).isEqualTo(session);
        assertThat(summary.toString()).doesNotContain("Collect data", "Compare values");
        assertThat(prompt.get()).contains("Collect data", "COMPLETED", "Compare values", "selectedStepId")
                .doesNotContain("create_micro_task");
        assertThat(ok(post(ownerB, CHAT, body, key))).isEqualTo(result);
        error(post(ownerB, CHAT, body.replace("\"stepId\":" + second, "\"stepId\":" + first), key),
                409, "IDEMPOTENCY_KEY_REUSED");
        error(post(other, CHAT, body, UUID.randomUUID()), 503, "EVIDENCE_UNAVAILABLE");
        ok(ownerA.write("POST", "/sessions/" + session + "/end", ""));
        error(post(ownerA, CHAT, body, key), 410, "CHAT_RESULT_UNAVAILABLE");
        assertThat(CALLS.get()).isOne();
    }

    @Test
    void helpRejectsCandidateCallsAndInvalidatesAnAnswerWhenTheStepFinishes() throws Exception {
        var task = ok(ownerA.write("POST", "/tasks", """
                {"title":"Analysis","category":"study","steps":["Open notes","Write text"]}
                """, UUID.randomUUID().toString()));
        long id = task.path("id").asLong();
        long step = task.path("steps").get(0).path("id").asLong();
        var body = """
                {"message":"Break this down","context":{"taskId":%d,"stepId":%d}}
                """.formatted(id, step);
        SCRIPT.set((exchange, round) -> tool(exchange, "create_micro_task", TASK, round));
        error(post(ownerA, CHAT, body, UUID.randomUUID()), 502, "TOOL_NOT_ALLOWED");
        SCRIPT.set((exchange, round) -> {
            ok(ownerB.write("POST", "/tasks/" + id + "/steps/" + step + "/complete", ""));
            finalReply(exchange, FINAL);
        });
        error(post(ownerA, CHAT, body, UUID.randomUUID()), 503, "EVIDENCE_UNAVAILABLE");
        assertThat(CALLS.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void threeRoundsChargeOneUserSlotAndThreeRealSends(boolean streaming) throws Exception {
        SCRIPT.set((exchange, round) -> {
            if (round <= 2) tool(exchange, "get_user_preferences", "{}", round);
            else finalReply(exchange, FINAL);
        });
        UUID key = UUID.randomUUID();
        var done = streaming ? done(post(ownerA, STREAM, INPUT, key)) : ok(post(ownerA, CHAT, INPUT, key));
        assertThat(done.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(done.path("reply").asText()).isEqualTo("Open the notes.");
        assertThat(done.path("conversationId").asText()).isNotEqualTo(key.toString());
        assertThat(job(key)).containsEntry("generation", 1L).containsEntry("send_intent_generation", 1L);
        assertThat(usage(key)).containsEntry("usage_status", "ACTUAL").containsEntry("actual_total_tokens", 15)
                .containsEntry("estimated_total_tokens", 0);
        assertThat(rounds(key)).extracting(row -> row.get("usage_status")).containsExactly("ACTUAL", "ACTUAL", "ACTUAL");
        assertCounts(1, 3, 3);
        var replay = streaming ? ok(post(ownerB, CHAT, INPUT, key)) : done(post(ownerB, STREAM, INPUT, key));
        assertThat(replay).isEqualTo(done);
        assertThat(ok(find(ownerB, key)).path("result")).isEqualTo(done);
        assertThat(find(other, key).statusCode()).isEqualTo(404);
        error(post(ownerB, CHAT, "{\"message\":\"different\"}", key), 409, "IDEMPOTENCY_KEY_REUSED");
        assertCounts(1, 3, 3);
    }

    @Test
    void confirmedToolAndTraceReplayAcrossInstancesFromTheVersionThreeLedgerResult() throws Exception {
        UUID key = UUID.randomUUID();
        var checkpoint = new AtomicReference<JsonNode>();
        UUID confirmation = confirmTask(null, () -> checkpoint.set(JSON.readTree(jdbc.queryForObject("""
                SELECT j.agent_tool_checkpoint::text
                FROM focusbuddy.ai_job j JOIN focusbuddy.ai_job_request r ON j.id = r.job_id
                WHERE r.user_id = ? AND r.request_id = ?
                """, String.class, ownerA.userId(), key))));
        SCRIPT.set((exchange, round) -> {
            if (round == 1) tool(exchange, "create_micro_task", TASK, round);
            else finalReply(exchange, FINAL);
        });
        var live = done(post(ownerA, STREAM, INPUT, key));
        assertThat(live.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(live.path("reply").asText()).isEqualTo("Open the notes.");
        assertThat(live.path("toolResults").size()).isEqualTo(1);
        long task = assertConfirmedTask(live, confirmation);
        var trace = assertTrace(live, "PASSED", 2, 1);
        assertThat(trace.path("firstRoundModelTtftMs").isNull()).isTrue();
        assertUsage(trace, 4, 6, 10);

        String persisted = jdbc.queryForObject("""
                SELECT j.result::text
                FROM focusbuddy.ai_job j JOIN focusbuddy.ai_job_request r ON j.id = r.job_id
                WHERE r.user_id = ? AND r.request_id = ?
                """, String.class, ownerA.userId(), key);
        var result = JSON.readTree(persisted);
        var reference = result.at("/reply/toolResults/0/result");
        assertThat(result.path("version").asInt()).isEqualTo(3);
        assertThat(result.at("/reply/trace")).isEqualTo(trace);
        assertThat(reference.path("kind").asText()).isEqualTo("LEDGER_V1");
        assertThat(reference.path("confirmationId").asText()).isEqualTo(confirmation.toString());
        assertThat(checkpoint.get()).isNotNull();
        assertThat(checkpoint.get().size()).isEqualTo(1);
        assertThat(checkpoint.get().get(0)).isEqualTo(reference);
        assertThat(jdbc.queryForObject("""
                SELECT live_task_id FROM focusbuddy.agent_task_confirmation
                WHERE user_id = ? AND confirmation_key = ? AND operation_id = ?
                """, Long.class, ownerA.userId(), confirmation, reference.path("operationId").asText())).isEqualTo(task);

        assertCrossChannelReplay(ownerB, key, live);
        assertCounts(1, 2, 2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void firstRoundTtftReflectsTheOriginalChannelOnReplay(boolean streaming) throws Exception {
        UUID key = UUID.randomUUID();
        var live = streaming ? done(post(ownerA, STREAM, INPUT, key)) : ok(post(ownerA, CHAT, INPUT, key));
        assertThat(live.path("status").asText()).isEqualTo("SUCCEEDED");
        var trace = assertTrace(live, "PASSED", 1, 0);
        var ttft = trace.path("firstRoundModelTtftMs");
        if (streaming) {
            assertThat(ttft.isIntegralNumber()).isTrue();
            assertThat(ttft.longValue()).isNotNegative();
        } else {
            assertThat(ttft.isNull()).isTrue();
        }
        assertUsage(trace, 2, 3, 5);
        assertCrossChannelReplay(ownerB, key, live);
        assertCounts(1, 1, 1);
    }

    @Test
    void legacyVersionOneResultWithoutTraceReplaysAcrossChannels() throws Exception {
        UUID key = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID conversation = UUID.randomUUID();
        byte[] digest = sha256(JSON.createArrayNode().add("agent-chat:v1").add(JSON.readTree(INPUT).path("message").asText())
                .addNull().addNull().toString());
        String legacy = """
                {"version":1,"evidenceShown":[],"reply":{"reply":"Legacy stored reply","toolResults":[],
                 "conversationId":"%s","evidence_record_ids":[],"evidence_status":"GENERAL_ADVICE","evidence_records":[]}}
                """.formatted(conversation);
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job(id,user_id,operation,status,input_digest,user_admission_required,
                    user_admission_approved_at,agent_conversation_id,generation,send_intent_generation,send_intent_at,
                    finished_at,result,result_expires_at)
                VALUES (?,?,'AGENT_CHAT','SUCCEEDED',?,TRUE,clock_timestamp(),?,1,1,clock_timestamp(),
                    clock_timestamp(),CAST(? AS jsonb),clock_timestamp()+interval '1 day')
                """, jobId, ownerA.userId(), digest, conversation, legacy);
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job_request(user_id,request_id,operation,request_digest,job_id)
                VALUES (?,?,'AGENT_CHAT',?,?)
                """, ownerA.userId(), key, digest, jobId);

        var response = post(ownerA, CHAT, INPUT, key);
        assertThat(response.statusCode()).isEqualTo(200);
        var replay = ok(response);
        assertThat(replay.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(replay.path("jobId").asText()).isEqualTo(jobId.toString());
        assertThat(replay.path("conversationId").asText()).isEqualTo(conversation.toString());
        assertThat(replay.path("reply").asText()).isEqualTo("Legacy stored reply");
        assertThat(replay.has("trace")).isFalse();
        assertCrossChannelReplay(ownerB, key, replay);
        assertCounts(0, 0, 0);
    }

    @Test
    void twentySameKeyCallsAcrossTwoInstancesStartOnlyOne() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        SCRIPT.set((exchange, round) -> {
            if (round == 1) {
                entered.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            finalReply(exchange, FINAL);
        });
        UUID key = UUID.randomUUID();
        var barrier = new CyclicBarrier(20);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = java.util.stream.IntStream.range(0, 20).mapToObj(i -> executor.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return post(i % 2 == 0 ? ownerA : ownerB, i % 2 == 0 ? CHAT : STREAM, INPUT, key);
            })).toList();
            try {
                assertThat(entered.await(12, TimeUnit.SECONDS)).isTrue();
                await().atMost(Duration.ofSeconds(12)).until(() -> requests.stream().filter(Future::isDone).count() >= 19);
                for (var pending : requests.stream().filter(Future::isDone).toList()) {
                    var response = pending.get();
                    assertThat(response.statusCode()).as("duplicate %s", response.body()).isEqualTo(202);
                    assertThat(response.headers().firstValue("Location")).contains("/api/focusbuddy/chat/jobs/" + key);
                }
                assertCounts(1, 1, 1);
            } finally {
                release.countDown();
            }
            int completed = 0;
            for (var request : requests) if (request.get().statusCode() == 200) completed++;
            assertThat(completed).isEqualTo(1);
        }
        var first = ok(find(ownerA, key));
        String body = JSON.createObjectNode().put("message", "Help me begin")
                .put("conversationId", first.path("conversationId").asText()).toString();
        var independent = ok(post(ownerA, CHAT, body, UUID.randomUUID()));
        assertThat(independent.path("jobId")).isNotEqualTo(first.path("jobId"));
        assertThat(independent.path("conversationId")).isEqualTo(first.path("conversationId"));
        assertCounts(2, 2, 2);
        assertThat(redis("KEYS", "fb:ai:inflight:work:" + SCOPE + ":*")).isEmpty();
    }

    @Test
    void expiredAndRevokedEvidenceReturnJsonBeforeReplaySseStarts() throws Exception {
        UUID key = UUID.randomUUID();
        var initial = ok(post(ownerA, CHAT, INPUT, key));
        jdbc.update("""
                UPDATE focusbuddy.ai_job SET finished_at = clock_timestamp() - interval '8 days',
                    result_expires_at = clock_timestamp() - interval '1 day'
                WHERE id = ?
                """, UUID.fromString(initial.path("jobId").asText()));
        error(post(ownerB, STREAM, INPUT, key), 410, "CHAT_RESULT_EXPIRED");
        assertThat(ok(find(ownerB, key)).path("resultAvailability").asText()).isEqualTo("EXPIRED");
        assertThat(appA.getBean(AiJobRepository.class).purgeExpiredResults(100)).isPositive();
        error(post(ownerB, STREAM, INPUT, key), 410, "CHAT_RESULT_EXPIRED");

        long task = ok(ownerA.write("POST", "/tasks", """
                {"title":"History","category":"study","steps":["Open","Read"]}
                """, UUID.randomUUID().toString())).path("id").asLong();
        long event = ok(ownerA.write("POST", "/tasks/" + task + "/feedback", "{\"reportedStarted\":false}"))
                .path("id").asLong();
        String output = """
                {"reply":"Read the feedback.","evidence_record_ids":["%s"],"evidence_claims":[{"event_id":"%s","task_id":"%d","reported_started":false}]}
                """.formatted(event, event, task);
        SCRIPT.set((exchange, round) -> finalReply(exchange, output));
        String input = "{\"message\":\"Read the feedback\",\"category\":\"study\"}";
        UUID evidenceKey = UUID.randomUUID();
        assertThat(ok(post(ownerA, CHAT, input, evidenceKey)).path("evidence_status").asText())
                .isEqualTo("VERIFIED_REFERENCES");
        jdbc.update("DELETE FROM focusbuddy.task_event WHERE user_id = ? AND id = ?", ownerA.userId(), event);
        error(post(ownerB, STREAM, input, evidenceKey), 410, "CHAT_RESULT_UNAVAILABLE");
        assertThat(ok(find(ownerB, evidenceKey)).path("resultAvailability").asText()).isEqualTo("INVALIDATED");
        assertCounts(2, 2, 2);
    }

    @Test
    void userRejectionIsHttpAndGlobalRejectionAfterHeartbeatIsSse() throws Exception {
        for (int i = 0; i < 5; i++) ok(post(ownerA, CHAT, INPUT, UUID.randomUUID()));
        error(post(ownerB, STREAM, INPUT, UUID.randomUUID()), 429, "USER_RATE_LIMITED");
        fillGlobal(25);
        UUID key = UUID.randomUUID();
        var response = post(other, STREAM, INPUT, key);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).startsWith(": keep-alive\n\n")
                .contains("event: app_error", "GLOBAL_RATE_LIMITED").doesNotContain("event: done");
        assertThat(usage(key)).containsEntry("usage_status", "NOT_SENT").containsEntry("estimated_total_tokens", 0);
        assertCounts(5, 30, 5);
    }

    @Test
    void laterGlobalDenialRecordsNotSentWithoutEstimating() throws Exception {
        fillGlobal(28);
        SCRIPT.set((exchange, round) -> tool(exchange, "get_user_preferences", "{}", round));
        UUID key = UUID.randomUUID();
        error(post(ownerA, CHAT, INPUT, key), 429, "GLOBAL_RATE_LIMITED");
        assertThat(rounds(key)).extracting(row -> row.get("usage_status")).containsExactly("ACTUAL", "ACTUAL", "NOT_SENT");
        assertThat(usage(key)).containsEntry("actual_total_tokens", 10).containsEntry("estimated_total_tokens", 0);
        assertThat(rounds(key).getLast()).containsEntry("estimable_missing", false);
        assertCounts(1, 30, 2);
    }

    @Test
    void confirmedResultSurvivesGlobalDenialAndTaskWithdrawalBlocksSseReplay() throws Exception {
        fillGlobal(29);
        UUID confirmation = confirmTask(null, null);
        SCRIPT.set((exchange, round) -> tool(exchange, "create_micro_task", TASK, round));
        UUID key = UUID.randomUUID();
        var partial = done(post(ownerA, STREAM, INPUT, key));
        long task = assertPartial(partial, "GLOBAL_RATE_LIMITED", confirmation);
        var trace = assertTrace(partial, "PARTIALLY_SUCCEEDED", 2, 1);
        assertThat(trace.path("firstRoundModelTtftMs").isNull()).isTrue();
        assertUsage(trace, 2, 3, 5);
        assertCrossChannelReplay(ownerB, key, partial);
        assertThat(rounds(key)).extracting(row -> row.get("usage_status")).containsExactly("ACTUAL", "NOT_SENT");
        assertThat(usage(key)).containsEntry("actual_total_tokens", 5).containsEntry("estimated_total_tokens", 0);
        assertCounts(1, 30, 1);
        jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ? AND id = ?", ownerA.userId(), task);
        error(post(ownerB, STREAM, INPUT, key), 410, "CHAT_RESULT_UNAVAILABLE");
        assertThat(ok(find(ownerB, key)).path("resultAvailability").asText()).isEqualTo("INVALIDATED");
        assertCounts(1, 30, 1);
    }

    @Test
    void disconnectAfterAnActualSendEstimatesOnlyMissingUsageOnce() throws Exception {
        Browser.register(appA, "r3b2_token_user");
        var browser = Browser.signIn(appA, "r3b2_token_user");
        SCRIPT.set((exchange, round) -> {
            if (round < 3) tool(exchange, "get_user_preferences", "{}", round);
            else finalReply(exchange, FINAL);
        });
        ok(post(browser, CHAT, INPUT, UUID.randomUUID()));
        UUID confirmation = confirmTask(browser, null, null);
        SCRIPT.set((exchange, round) -> {
            if (round == 4) tool(exchange, "create_micro_task", TASK, round);
            else exchange.getRequestBody().readAllBytes(); // Close without a response.
        });
        UUID key = UUID.randomUUID();
        var partial = ok(post(browser, CHAT, INPUT, key));
        assertThat(partial.at("/summaryFailure/code").asText()).isEqualTo("MODEL_DISCONNECTED");
        assertThat(partial.at("/toolResults/0/result/code").asText()).isEqualTo("SAVED");
        var trace = assertTrace(partial, "PARTIALLY_SUCCEEDED", 2, 1);
        assertThat(trace.path("firstRoundModelTtftMs").isNull()).isTrue();
        assertThat(trace.path("promptTokens").isNull()).isTrue();
        assertThat(trace.path("completionTokens").isNull()).isTrue();
        assertThat(trace.path("totalTokens").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.task WHERE client_request_id = ?", Integer.class, confirmation))
                .isEqualTo(1);
        assertThat(rounds(key).getLast()).containsEntry("provider_outcome", "UNKNOWN")
                .containsEntry("usage_status", "MISSING").containsEntry("estimable_missing", true);
        assertThat(usage(key)).containsEntry("estimate_baseline_tokens", 15)
                .containsEntry("actual_total_tokens", 5).containsEntry("estimated_total_tokens", 10);
        assertThat(ok(find(browser, key)).path("result")).isEqualTo(partial);
        assertCrossChannelReplay(Browser.signIn(appB, "r3b2_token_user"), key, partial);
        assertThat(usage(key)).containsEntry("estimated_total_tokens", 10);
        assertThat(CALLS).hasValue(5);
    }

    @Test
    void redisFailureAfterCommitReturnsPartialAndManualPathsContinue() throws Exception {
        UUID confirmation = confirmTask(null, () -> proxy.disable());
        SCRIPT.set((exchange, round) -> tool(exchange, "create_micro_task", TASK, round));
        UUID key = UUID.randomUUID();
        try {
            var partial = ok(post(ownerA, CHAT, INPUT, key));
            assertPartial(partial, "GLOBAL_LIMITER_UNAVAILABLE", confirmation);
            assertThat(ok(find(ownerB, key)).path("result")).isEqualTo(partial);
            error(post(ownerB, STREAM, INPUT, UUID.randomUUID()), 503, "ADMISSION_UNAVAILABLE");
            var offline = Browser.signIn(appB, "r3b2_owner");
            long task = ok(offline.write("POST", "/tasks", TASK, UUID.randomUUID().toString())).path("id").asLong();
            assertThat(ok(offline.send("GET", "/tasks/" + task, null, null)).path("id").asLong()).isEqualTo(task);
            var session = ok(offline.write("POST", "/tasks/" + task + "/sessions", "{\"durationSeconds\":120}",
                    UUID.randomUUID().toString()));
            assertThat(session.path("status").asText()).isEqualTo("RUNNING");
            assertThat(ok(offline.write("POST", "/sessions/" + session.path("id").asLong() + "/end", null))
                    .path("status").asText()).isEqualTo("ENDED");
            String path = "/schedule/2035-12-14";
            var day = ok(offline.send("GET", path + "?zone=UTC", null, null));
            var windows = JSON.createObjectNode().put("action", "WINDOWS").put("zone", "UTC")
                    .put("version", day.path("version").asLong()).put("basis", day.path("basis").asText());
            windows.set("windows", JSON.readTree("""
                    [{"startsAt":"2035-12-14T09:00:00Z","endsAt":"2035-12-14T18:00:00Z"}]
                    """));
            var ready = ok(offline.write("POST", path, windows.toString()));
            var rule = JSON.createObjectNode().put("action", "GENERATE").put("zone", "UTC").put("ai", false)
                    .put("version", ready.path("version").asLong()).put("basis", ready.path("basis").asText());
            assertThat(ok(offline.write("POST", path, rule.toString())).at("/draft/source").asText()).isEqualTo("RULES");
            assertThat(ok(offline.write("POST", "/tasks/" + task + "/complete", null)).path("status").asText())
                    .isEqualTo("COMPLETED");
            assertThat(CALLS).hasValue(1);
        } finally {
            proxy.enable();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiredOrSettledWorkerCannotCreateATask(boolean settleFirst) throws Exception {
        UUID key = UUID.randomUUID();
        UUID confirmation = confirmTask(() -> {
            expireLease(key);
            if (settleFirst) assertThat(ok(find(ownerB, key)).path("status").asText()).isEqualTo("FAILED");
        }, null);
        SCRIPT.set((exchange, round) -> tool(exchange, "create_micro_task", TASK, round));
        assertThat(post(ownerA, CHAT, INPUT, key).statusCode()).isEqualTo(502);
        assertThat(ok(find(ownerB, key)).path("status").asText()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.task WHERE client_request_id = ?", Integer.class, confirmation))
                .isZero();
        assertCounts(1, 1, 1);
    }

    @Test
    void checkpointFailureRollsBackTaskStepsAndCreationEvent() throws Exception {
        UUID confirmation = confirmTask(null, null);
        SCRIPT.set((exchange, round) -> tool(exchange, "create_micro_task", TASK, round));
        jdbc.execute("ALTER TABLE focusbuddy.ai_job ADD CONSTRAINT reject_test_checkpoint CHECK (agent_tool_checkpoint IS NULL)");
        try {
            UUID key = UUID.randomUUID();
            error(post(ownerA, CHAT, INPUT, key), 502, "TOOL_FAILURE");
            assertThat(job(key)).containsEntry("status", "FAILED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.task WHERE client_request_id = ?", Integer.class, confirmation))
                    .isZero();
            assertCounts(1, 1, 1);
        } finally {
            jdbc.execute("ALTER TABLE focusbuddy.ai_job DROP CONSTRAINT reject_test_checkpoint");
        }
    }

    @Test
    void summaryTimeoutRetainsTheCommittedTool() throws Exception {
        UUID confirmation = confirmTask(null, null);
        var release = new CountDownLatch(1);
        SCRIPT.set((exchange, round) -> {
            if (round == 1) tool(exchange, "create_micro_task", TASK, round);
            else {
                exchange.getRequestBody().readAllBytes();
                release.await(30, TimeUnit.SECONDS);
            }
        });
        UUID key = UUID.randomUUID();
        try {
            var partial = done(post(ownerA, STREAM, INPUT, key));
            assertPartial(partial, "MODEL_TIMEOUT", confirmation);
            assertThat(ok(find(ownerB, key)).path("result")).isEqualTo(partial);
            assertThat(rounds(key).getLast()).containsEntry("estimable_missing", true);
            assertCounts(1, 2, 2);
        } finally {
            release.countDown();
        }
    }

    @Test
    void committedToolCanBeRecoveredAfterLeaseExpiry() throws Exception {
        UUID key = UUID.randomUUID();
        UUID confirmation = confirmTask(null, () -> expireLease(key));
        SCRIPT.set((exchange, round) -> tool(exchange, "create_micro_task", TASK, round));
        var recovered = ok(post(ownerA, CHAT, INPUT, key));
        assertPartial(recovered, "AGENT_INTERRUPTED", confirmation);
        assertThat(recovered.has("trace")).isFalse();
        assertThat(ok(find(ownerB, key)).path("result")).isEqualTo(recovered);
        assertThat(CALLS).hasValue(1);
    }

    @Test
    void cancelledSseClosesProviderReleasesWorkerAndCleansMarker() throws Exception {
        var disconnected = new CountDownLatch(1);
        SCRIPT.set((exchange, round) -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                String preview = completion("null", Map.of("role", "assistant", "content", "{\"reply\":\"preview"), false);
                output.write(("data: " + preview + "\n\n").getBytes(StandardCharsets.UTF_8));
                output.flush();
                byte[] keepAlive = (": " + " ".repeat(4096) + "\n\n").getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 100; i++) {
                    Thread.sleep(75);
                    output.write(keepAlive);
                    output.flush();
                }
            } catch (IOException closed) {
                disconnected.countDown();
            }
        });
        UUID key = UUID.randomUUID();
        var response = ownerA.openStream(STREAM, INPUT, key);
        assertThat(response.statusCode()).isEqualTo(200);
        try (var lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertThat(lines.lines().takeWhile(line -> !line.equals("event: delta")).toList()).doesNotContain("event: app_error");
            assertThat(lines.readLine()).contains("preview");
        }
        assertThat(disconnected.await(8, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(appA.getBean("focusBuddyAgentWorkers", ThreadPoolExecutor.class).getActiveCount()).isZero();
            assertThat(redis("EXISTS", "fb:ai:inflight:request:" + SCOPE + ":" + ownerA.userId() + ":" + key)).isEqualTo("0");
            assertThat(job(key)).containsEntry("status", "FAILED").containsEntry("error_code", "CLIENT_DISCONNECTED");
        });
        assertCounts(1, 1, 1);
    }

    private static UUID confirmTask(Hook before, Hook after) throws Exception {
        return confirmTask(ownerA, before, after);
    }

    private static UUID confirmTask(Browser owner, Hook before, Hook after) throws Exception {
        UUID confirmation = UUID.randomUUID();
        var command = TaskCreateRequest.from(JSON.readTree(TASK)).command(confirmation);
        // These R3-B2 cases measure exact quota counts of the executing job. Seed its separate source slot.
        UUID sourceJob = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job(id,user_id,operation,status,input_digest,user_admission_required,
                    user_admission_approved_at,agent_conversation_id,generation,send_intent_generation,send_intent_at,
                    finished_at,result,result_expires_at)
                VALUES (?,?,'AGENT_CHAT','SUCCEEDED',?,TRUE,clock_timestamp(),?,1,1,clock_timestamp(),
                    clock_timestamp(),'{}',clock_timestamp()+interval '1 day')
                """, sourceJob, owner.userId(), new byte[32], UUID.randomUUID());
        jdbc.update("""
                INSERT INTO focusbuddy.agent_candidate_slot(user_id,job_id,slot_no,source_generation,
                    source_batch_id,source_call_index,confirmation_key,candidate_snapshot)
                VALUES (?,?,1,1,?,1,?,CAST(? AS jsonb))
                """, owner.userId(), sourceJob, UUID.randomUUID(), confirmation,
                JSON.createObjectNode().put("title", command.title()).put("category", command.category())
                        .set("steps", JSON.valueToTree(command.steps())).toString());
        var agent = appA.getBean(FocusBuddyAgent.class);
        doAnswer(invocation -> {
            FocusBuddyChatRequest input = invocation.getArgument(0);
            FocusBuddyAgent.StreamEvents events = invocation.getArgument(1);
            FocusBuddyAgent.JobHooks hooks = invocation.getArgument(2);
            var context = new HashMap<>(hooks.toolContext());
            context.put(TaskCreationConfirmation.CONTEXT_KEY,
                    TaskCreationConfirmation.afterExplicitUserConfirmation(appA.getBean(CurrentUserProvider.class), command));
            var writer = (CreateMicroTaskTool.ConfirmedWriter) context.get(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY);
            context.put(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY, (CreateMicroTaskTool.ConfirmedWriter) proof -> {
                runHook(before);
                var saved = writer.save(proof);
                runHook(after);
                return saved;
            });
            return agent.executeJob(input, events, hooks.withToolContext(context));
        }).when(agent).executeJob(any(), nullable(FocusBuddyAgent.StreamEvents.class),
                argThat(hooks -> hooks != null && !hooks.toolContext().containsKey(TaskCreationConfirmation.CONTEXT_KEY)));
        return confirmation;
    }

    private static void runHook(Hook hook) {
        if (hook == null) return;
        try { hook.run(); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static long assertPartial(JsonNode partial, String reason, UUID confirmation) {
        assertThat(partial.path("status").asText()).isEqualTo("PARTIALLY_SUCCEEDED");
        assertThat(partial.at("/summaryFailure/stage").asText()).isEqualTo("AGENT_SUMMARY");
        assertThat(partial.at("/summaryFailure/code").asText()).isEqualTo(reason);
        return assertConfirmedTask(partial, confirmation);
    }

    private static long assertConfirmedTask(JsonNode delivery, UUID confirmation) {
        assertThat(delivery.at("/toolResults/0/result/code").asText()).isEqualTo("SAVED");
        long task = delivery.at("/toolResults/0/result/task/id").asLong();
        assertThat(task).isPositive();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.task WHERE user_id = ? AND client_request_id = ? AND id = ?",
                Integer.class, ownerA.userId(), confirmation, task)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.task_step WHERE task_id = ?", Integer.class, task))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM focusbuddy.task_event WHERE task_id = ? AND event_type = 'TASK_CREATED'",
                Integer.class, task)).isEqualTo(1);
        return task;
    }

    private static JsonNode assertTrace(JsonNode delivery, String disposition, int modelRounds, int toolCalls) {
        var trace = delivery.path("trace");
        assertThat(trace.size()).isEqualTo(10);
        assertThat(trace.path("disposition").asText()).isEqualTo(disposition);
        assertThat(trace.path("totalMs").isIntegralNumber()).isTrue();
        assertThat(trace.path("totalMs").longValue()).isNotNegative();
        assertThat(trace.path("modelRounds").intValue()).isEqualTo(modelRounds);
        assertThat(trace.path("toolCalls").intValue()).isEqualTo(toolCalls);
        assertThat(trace.path("repairAttempts").isIntegralNumber()).isTrue();
        assertThat(trace.path("repairAttempts").intValue()).isZero();
        assertThat(trace.path("formatCleaned").isBoolean()).isTrue();
        assertThat(trace.path("formatCleaned").booleanValue()).isFalse();
        return trace;
    }

    private static void assertUsage(JsonNode trace, int prompt, int completion, int total) {
        assertThat(trace.path("promptTokens").asInt(-1)).isEqualTo(prompt);
        assertThat(trace.path("completionTokens").asInt(-1)).isEqualTo(completion);
        assertThat(trace.path("totalTokens").asInt(-1)).isEqualTo(total);
    }

    private static void assertCrossChannelReplay(Browser browser, UUID key, JsonNode expected) throws Exception {
        var http = post(browser, CHAT, INPUT, key);
        var get = find(browser, key);
        assertThat(http.statusCode()).isEqualTo(200);
        assertThat(get.statusCode()).isEqualTo(200);
        assertThat(ok(http)).isEqualTo(expected);
        assertThat(done(post(browser, STREAM, INPUT, key))).isEqualTo(expected);
        var envelope = ok(get);
        assertThat(envelope.has("trace")).isFalse();
        assertThat(envelope.path("result")).isEqualTo(expected);
    }

    private static void expireLease(UUID requestId) {
        jdbc.update("""
                UPDATE focusbuddy.ai_job SET lease_until = clock_timestamp() - interval '1 second'
                WHERE id = (SELECT job_id FROM focusbuddy.ai_job_request WHERE request_id = ?)
                """, requestId);
    }

    private static ConfigurableApplicationContext app(boolean trustedFixture) {
        var builder = new SpringApplicationBuilder(FocusBuddyApplication.class);
        if (trustedFixture) builder.sources(TrustedAgentFixture.class);
        return builder.run("--spring.config.location=classpath:/application.yml", "--spring.profiles.active=local",
                "--server.port=0", "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(), "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + PASSWORD, "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false", "--focusbuddy.wechat.enabled=false", "--focusbuddy.redis.enabled=true",
                "--spring.data.redis.host=" + TOXIPROXY.getHost(), "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(PROXY_PORT),
                "--spring.data.redis.password=" + PASSWORD, "--spring.data.redis.timeout=300ms",
                // The timeout fixture holds the provider open for 30s. Expire the agent before that disconnect.
                "--focusbuddy.agent.timeout-seconds=25",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + provider.getAddress().getPort(),
                "--spring.ai.dashscope.chat.options.multi-model=false", "--focusbuddy.ai.agent-jobs.enabled=true",
                "--focusbuddy.ai.task-suggestion-jobs.redis-scope=" + SCOPE);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TrustedAgentFixture {
        @Bean
        static BeanPostProcessor spyAgent() {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof FocusBuddyAgent ? spy(bean) : bean;
                }
            };
        }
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

    private static void fillGlobal(int count) {
        var limiter = appB.getBean(RedisGlobalModelRateLimiter.class);
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            try (var ignored = limiter.acquire(UUID.randomUUID())) {
                assertThat(ignored).isNotNull();
            }
        });
        for (int i = 1; i < count; i++) limiter.acquire(UUID.randomUUID()).close();
    }

    private static String globalKey() { return "fb:rl:qwen:" + SCOPE + ":" + redisRunId + ":attempts"; }
    private static String userKey(Browser browser) { return "fb:rl:user:" + SCOPE + ":" + redisRunId + ":" + browser.userId(); }

    private static String redis(String... args) throws Exception {
        var command = new String[args.length + 5];
        command[0] = "sh"; command[1] = "-c";
        command[2] = "export REDISCLI_AUTH=\"$REDIS_PASSWORD\"; exec redis-cli \"$@\"";
        command[3] = "_"; command[4] = "--raw";
        System.arraycopy(args, 0, command, 5, args.length);
        var result = REDIS.execInContainer(command);
        assertThat(result.getExitCode()).isZero();
        return result.getStdout().strip();
    }

    private static void assertCounts(int user, int global, int sends) throws Exception {
        assertThat(redis("ZCARD", userKey(ownerA))).isEqualTo(Integer.toString(user));
        assertThat(redis("ZCARD", globalKey())).isEqualTo(Integer.toString(global));
        assertThat(CALLS).hasValue(sends);
    }

    private static Map<String, Object> job(UUID key) {
        return jdbc.queryForMap("""
                SELECT j.status,j.error_code,j.generation,j.send_intent_generation FROM focusbuddy.ai_job j
                JOIN focusbuddy.ai_job_request r ON j.id = r.job_id WHERE r.request_id = ?
                """, key);
    }

    private static List<Map<String, Object>> rounds(UUID key) {
        return jdbc.queryForList("""
                SELECT u.usage_status,u.provider_outcome,u.estimable_missing FROM focusbuddy.ai_job_usage_round u
                JOIN focusbuddy.ai_job_request r ON u.job_id = r.job_id WHERE r.request_id = ? ORDER BY u.round
                """, key);
    }

    private static Map<String, Object> usage(UUID key) {
        return jdbc.queryForMap("""
                SELECT u.usage_status,u.actual_total_tokens,u.estimated_total_tokens,u.estimate_baseline_tokens
                FROM focusbuddy.ai_job_usage_summary u JOIN focusbuddy.ai_job_request r ON u.job_id = r.job_id
                WHERE r.request_id = ?
                """, key);
    }

    private static HttpResponse<String> post(Browser browser, String path, String input, UUID key) throws Exception {
        return browser.write("POST", path, input, key.toString());
    }

    private static HttpResponse<String> find(Browser browser, UUID key) throws Exception {
        return browser.send("GET", JOBS + key, null, null);
    }

    private static JsonNode ok(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as("HTTP %s", response.body()).isBetween(200, 201);
        return JSON.readTree(response.body());
    }

    private static JsonNode done(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as("SSE %s", response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).contains("text/event-stream"));
        var frames = Arrays.stream(response.body().split("\n\n")).filter(frame -> frame.startsWith("event: done\ndata: ")).toList();
        assertThat(frames).hasSize(1);
        assertThat(response.body()).doesNotContain("event: app_error");
        return JSON.readTree(frames.getFirst().substring("event: done\ndata: ".length()));
    }

    private static void error(HttpResponse<String> response, int status, String code) throws IOException {
        assertThat(response.statusCode()).as("HTTP %s", response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).contains("application/json"));
        assertThat(JSON.readTree(response.body()).path("code").asText()).isEqualTo(code);
    }

    private static void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            SCRIPT.get().respond(exchange, CALLS.incrementAndGet());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("Fixture could not respond", failure);
        }
    }

    private static void tool(HttpExchange exchange, String name, String args, int index) throws IOException {
        var call = Map.of("id", "call" + index, "type", "function",
                "function", Map.of("name", name, "arguments", args));
        send(exchange, completion("tool_calls", Map.of("role", "assistant", "content", "", "tool_calls", List.of(call)), true));
    }

    private static void finalReply(HttpExchange exchange, String output) throws IOException {
        send(exchange, completion("stop", Map.of("role", "assistant", "content", output), true));
    }

    private static String completion(String finish, Map<String, ?> message, boolean usage) {
        var response = JSON.createObjectNode().put("request_id", "agent-fixture");
        response.set("output", JSON.valueToTree(Map.of("choices", List.of(Map.of("finish_reason", finish, "message", message)))));
        if (usage) response.set("usage", JSON.valueToTree(Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
        return response.toString();
    }

    private static void send(HttpExchange exchange, String body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        boolean streaming = "enable".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("X-DashScope-SSE"));
        exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
        byte[] bytes = (streaming ? "data: " + body + "\n\ndata: [DONE]\n\n" : body).getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, streaming ? 0 : bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().flush();
    }

    @FunctionalInterface interface ModelScript { void respond(HttpExchange exchange, int round) throws Exception; }
    @FunctionalInterface interface Hook { void run() throws Exception; }
}
