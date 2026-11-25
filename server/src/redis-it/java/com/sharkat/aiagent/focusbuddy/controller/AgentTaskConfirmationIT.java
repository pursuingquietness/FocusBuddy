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
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskCreationConfirmation;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.*;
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

import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Testcontainers
class AgentTaskConfirmationIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHAT = "{\"message\":\"Help me begin\"}";
    private static final String TASK = "{\"title\":\"Read the notes\",\"category\":\"study\","
            + "\"steps\":[\"Open the file\",\"Write a question\"]}";
    private static final String FINAL = "{\"reply\":\"Open the file.\",\"evidence_record_ids\":[],\"evidence_claims\":[]}";
    private static final int PG_PORT = 8666;
    private static final int REDIS_PORT = 8667;
    private static final String PASSWORD = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private static final Network NETWORK = Network.newNetwork();

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK).withNetworkAliases("postgres").withDatabaseName("focusbuddy_r4b_it")
            .withUsername("fb_r4b_it").withPassword(PASSWORD);
    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse(
            System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm")))
            .withNetwork(NETWORK).withNetworkAliases("redis").withEnv("REDIS_PASSWORD", PASSWORD)
            .withTmpFs(Map.of("/data", "rw"))
            .withCopyFileToContainer(MountableFile.forHostPath("../deploy/showcase/redis-entrypoint.sh"),
                    "/opt/focusbuddy/redis-entrypoint.sh").withCommand("sh", "/opt/focusbuddy/redis-entrypoint.sh");
    @Container
    private static final ToxiproxyContainer TOXIPROXY = loopback(new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0"))
            .withNetwork(NETWORK);

    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static volatile boolean summarize;
    private static ConfigurableApplicationContext app;
    private static HttpServer provider;
    private static ExecutorService providerWorkers;
    private static JdbcTemplate jdbc;
    private static Proxy postgresProxy;
    private static Proxy redisProxy;
    private Browser owner;

    @BeforeAll
    static void start() throws Exception {
        var direct = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), PASSWORD);
        jdbc = new JdbcTemplate(direct);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("focusbuddy_r4b_it");
        assertThat(jdbc.queryForObject("SHOW server_version_num", Integer.class)).isBetween(160000, 169999);
        for (int port : List.of(8474, PG_PORT, REDIS_PORT)) {
            assertThat(TOXIPROXY.getContainerInfo().getNetworkSettings().getPorts().getBindings())
                    .anySatisfy((exposed, bindings) -> {
                        assertThat(exposed.getPort()).isEqualTo(port);
                        assertThat(bindings).singleElement().satisfies(binding -> assertThat(binding.getHostIp()).isEqualTo("127.0.0.1"));
                    });
        }
        var migrations = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        Arrays.sort(migrations, Comparator.comparing(Resource::getFilename));
        assertThat(migrations).hasSize(17);
        assertThat(migrations[16].getFilename()).isEqualTo("V017__agent_task_confirmation_ledger.sql");
        new ResourceDatabasePopulator(migrations).execute(direct);
        var proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474));
        postgresProxy = proxy.createProxy("r4b-postgres", "0.0.0.0:" + PG_PORT, "postgres:5432");
        redisProxy = proxy.createProxy("r4b-redis", "0.0.0.0:" + REDIS_PORT, "redis:6379");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(REDIS.execInContainer("sh", "-c", "export REDISCLI_AUTH=\"$REDIS_PASSWORD\"; redis-cli INFO server")
                        .getStdout()).contains("redis_version:7.4.12"));

        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerWorkers = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(providerWorkers);
        provider.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                int round = MODEL_CALLS.incrementAndGet();
                var message = summarize && round == 2
                        ? Map.of("role", "assistant", "content", FINAL)
                        : Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                                Map.of("id", "r4b-fixture-call", "type", "function", "function",
                                        Map.of("name", "create_micro_task", "arguments", TASK))));
                var response = JSON.createObjectNode().put("request_id", "r4b-local-fixture");
                response.set("output", JSON.valueToTree(Map.of("choices", List.of(Map.of(
                        "finish_reason", summarize && round == 2 ? "stop" : "tool_calls", "message", message)))));
                response.set("usage", JSON.valueToTree(Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
                byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();
        String pgUrl = "jdbc:postgresql://" + TOXIPROXY.getHost() + ":" + TOXIPROXY.getMappedPort(PG_PORT)
                + "/" + POSTGRES.getDatabaseName() + "?socketTimeout=8&connectTimeout=2";
        app = new SpringApplicationBuilder(FocusBuddyApplication.class, TrustedAgentFixture.class).run(
                "--spring.config.location=classpath:/application.yml", "--spring.profiles.active=local",
                "--server.port=0", "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + pgUrl, "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + PASSWORD, "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false", "--focusbuddy.wechat.enabled=false", "--focusbuddy.redis.enabled=true",
                "--spring.data.redis.host=" + TOXIPROXY.getHost(), "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(REDIS_PORT),
                "--spring.data.redis.password=" + PASSWORD, "--spring.data.redis.timeout=300ms",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + provider.getAddress().getPort(),
                "--spring.ai.dashscope.chat.options.multi-model=false", "--focusbuddy.ai.agent-jobs.enabled=true",
                "--focusbuddy.ai.task-suggestion-jobs.redis-scope=r4b-" + PASSWORD.substring(0, 8));
        assertThat(app.getBeansOfType(SessionRepository.class).values()).singleElement()
                .isInstanceOf(JdbcIndexedSessionRepository.class);
    }

    @AfterAll
    static void stop() {
        if (app != null) app.close();
        if (provider != null) provider.stop(0);
        if (providerWorkers != null) providerWorkers.shutdownNow();
    }

    @BeforeEach
    void freshUser() throws Exception {
        redisProxy.enable();
        assertThat(REDIS.execInContainer("sh", "-c", "export REDISCLI_AUTH=\"$REDIS_PASSWORD\"; redis-cli FLUSHDB")
                .getStdout()).contains("OK"); // This Redis instance is exclusive to the fixture.
        MODEL_CALLS.set(0);
        summarize = false;
        reset(app.getBean(FocusBuddyAgent.class));
        jdbc.update("DELETE FROM focusbuddy.auth_rate_limit"); // Isolated fixture users share one loopback IP.
        owner = newUser();
    }

    @Test
    void independentIdenticalActionsCreateTwoTasksAndUseDecisionCOperationIds() throws Exception {
        UUID first = candidate();
        UUID second = candidate();
        assertThat(first).isNotEqualTo(second);
        // The registered candidates and the edited final commands are different.
        String edited = TASK.replace("Read the notes", "Read the edited notes");
        var a = confirm(first, edited, 200);
        var b = confirm(second, edited, 200);
        assertThat(a.path("operationId").asText()).isEqualTo(operationId(first, edited));
        assertThat(b.path("operationId").asText()).isEqualTo(operationId(second, edited));
        assertThat(a.path("operationId")).isNotEqualTo(b.path("operationId"));
        assertThat(taskId(a)).isNotEqualTo(taskId(b));
        assertCommitted(first, a);
        assertCommitted(second, b);
        assertThat(MODEL_CALLS).hasValue(2);
    }

    @Test
    void twentyConcurrentHttpConfirmationsCommitExactlyOneTaskAndResultWhileRedisIsDown() throws Exception {
        UUID key = candidate();
        redisProxy.disable();
        try {
            var calls = IntStream.range(0, 20).mapToObj(index -> owner.confirmTask(TASK, key)).toList();
            CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(25, TimeUnit.SECONDS);
            var first = json(calls.getFirst().join(), 200);
            for (var call : calls) assertThat(json(call.join(), 200)).isEqualTo(first);
            assertCommitted(key, first);
            assertThat(MODEL_CALLS).hasValue(1);
        } finally {
            redisProxy.enable();
        }
    }

    @Test
    void differentConfirmedCommandsConflictAndTaskEditsDoNotChangeHistoricalToolResult() throws Exception {
        UUID key = candidate();
        var first = confirm(key, TASK, 200);
        assertThat(confirm(key, TASK.replace("Read the notes", "Change title"), 409).path("code").asText())
                .isEqualTo("CONFIRMATION_CONFLICT");
        assertThat(confirm(key, TASK.replace("\"Open the file\",\"Write a question\"", "\"Write a question\",\"Open the file\""), 409)
                .path("code").asText()).isEqualTo("CONFIRMATION_CONFLICT");
        assertThat(confirm(key, TASK.replaceFirst("\\{", "{\"deadlineAt\":\"2026-11-27T01:00:00Z\","), 409)
                .path("code").asText()).isEqualTo("CONFIRMATION_CONFLICT");
        long task = taskId(first);
        jdbc.update("UPDATE focusbuddy.task SET title = 'New title after save' WHERE id = ?", task);
        json(owner.write("POST", "/tasks/" + task + "/complete", null), 200);
        assertThat(confirm(key, TASK, 200)).isEqualTo(first);
        assertThat(first.at("/toolResult/result/task/status").asText()).isEqualTo("TODO");
        assertCommitted(key, first);
    }

    @Test
    void eventFailureRollsBackTheTaskStepsAndLedgerAndSameKeyCanRetry() throws Exception {
        UUID key = candidate();
        jdbc.execute("ALTER TABLE focusbuddy.task_event ADD CONSTRAINT reject_r4b_creation CHECK (event_type <> 'TASK_CREATED') NOT VALID");
        try {
            assertThat(confirm(key, TASK, 503).path("code").asText()).isEqualTo("CONFIRMATION_UNAVAILABLE");
            assertNoWrites(key);
            assertThat(count("SELECT count(*) FROM focusbuddy.task_step WHERE user_id = ?", owner.userId())).isZero();
            assertThat(count("SELECT count(*) FROM focusbuddy.task_event WHERE user_id = ?", owner.userId())).isZero();
        } finally {
            jdbc.execute("ALTER TABLE focusbuddy.task_event DROP CONSTRAINT reject_r4b_creation");
        }
        assertCommitted(key, confirm(key, TASK, 200));
    }

    @Test
    void deletedTasksAndExpiredUnconfirmedSlotsCannotBeRecreated() throws Exception {
        UUID saved = candidate();
        var first = confirm(saved, TASK, 200);
        assertThat(jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ? AND id = ?", owner.userId(), taskId(first))).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT original_task_id, live_task_id, tool_result, invalidated_at FROM focusbuddy.agent_task_confirmation
                WHERE user_id = ? AND confirmation_key = ?
                """, owner.userId(), saved)).containsEntry("original_task_id", taskId(first))
                .containsEntry("live_task_id", null).containsEntry("tool_result", null).hasEntrySatisfying("invalidated_at", value -> assertThat(value).isNotNull());
        assertThat(confirm(saved, TASK, 410).path("code").asText()).isEqualTo("CONFIRMATION_INVALIDATED");
        assertThat(confirm(saved, TASK.replace("Read the notes", "Different"), 409).path("code").asText())
                .isEqualTo("CONFIRMATION_CONFLICT");
        json(owner.write("POST", "/tasks", TASK, saved.toString()), 409);
        UUID expired = candidate();
        jdbc.update("""
                UPDATE focusbuddy.ai_job SET finished_at = clock_timestamp() - interval '2 seconds',
                    result_expires_at = clock_timestamp() - interval '1 second'
                WHERE user_id = ? AND id = (SELECT job_id FROM focusbuddy.agent_candidate_slot WHERE user_id = ? AND confirmation_key = ?)
                """, owner.userId(), owner.userId(), expired);
        assertThat(confirm(expired, TASK, 410).path("code").asText()).isEqualTo("CONFIRMATION_INVALIDATED");
        assertNoWrites(expired);
        assertThat(count("SELECT count(*) FROM focusbuddy.task WHERE user_id = ?", owner.userId())).isZero();
    }

    @Test
    void lostHttpResponseAfterCommitRecoversFromLedgerThroughTheOriginalKey() throws Exception {
        UUID key = candidate();
        // PostgreSQL commits locally before Toxiproxy delivers the commit acknowledgement to the app.
        var lag = postgresProxy.toxics().latency("commit-ack-lag", ToxicDirection.DOWNSTREAM, 800);
        try {
            var cut = owner.confirmTask(TASK, key);
            await().pollInterval(Duration.ofMillis(40)).atMost(Duration.ofSeconds(22)).until(() -> ledgerCount(key) == 1);
            assertThat(cut.isDone()).isFalse();
            assertThat(cut.cancel(true)).isTrue();
            assertThatThrownBy(cut::join).satisfiesAnyOf(
                    failure -> assertThat(failure).isInstanceOf(CancellationException.class),
                    failure -> assertThat(failure).isInstanceOf(CompletionException.class)
                            .hasCauseInstanceOf(CancellationException.class));
        } finally {
            lag.remove();
        }
        var replay = confirm(key, TASK, 200);
        assertCommitted(key, replay);
        assertThat(MODEL_CALLS).hasValue(1);
    }

    @Test
    void missingProofDisabledIdentityAndCrossUserCandidateCannotWrite() throws Exception {
        UUID key = candidate();
        assertNoWrites(key); // The ordinary Agent tool call only produced a candidate.
        json(owner.write("POST", "/tasks", TASK, key.toString()), 409);
        assertThat(confirm(UUID.randomUUID(), TASK, 404).path("code").asText()).isEqualTo("CONFIRMATION_NOT_FOUND");
        var other = newUser();
        assertThat(json(other.confirmTask(TASK, key).get(10, TimeUnit.SECONDS), 404))
                .isEqualTo(json(other.confirmTask(TASK, UUID.randomUUID()).get(10, TimeUnit.SECONDS), 404));
        assertThat(new Browser(app).confirmTask(TASK, key).get(10, TimeUnit.SECONDS).statusCode()).isIn(401, 403);
        assertNoWrites(key);
        jdbc.update("UPDATE focusbuddy.app_user SET status = 'DISABLED' WHERE id = ?", owner.userId());
        assertThat(owner.confirmTask(TASK, key).get(10, TimeUnit.SECONDS).statusCode()).isIn(401, 403);
        assertNoWrites(key);
        // An unmarked manual key remains scoped to its own user, even when equal to another user's slot UUID.
        var manual = json(other.write("POST", "/tasks", TASK, key.toString()), 200);
        assertThat(json(other.write("POST", "/tasks", TASK, key.toString()), 200)).isEqualTo(manual);
        assertThat(count("SELECT count(*) FROM focusbuddy.agent_task_confirmation WHERE confirmation_key = ?", key)).isZero();
    }

    @Test
    void staleAgentGenerationCannotWriteOrRegisterACheckpoint() throws Exception {
        UUID candidate = candidate();
        UUID request = UUID.randomUUID();
        trustedTool(candidate, () -> jdbc.update("""
                UPDATE focusbuddy.ai_job SET generation = generation + 1, send_intent_generation = generation + 1
                WHERE user_id = ? AND id = (SELECT job_id FROM focusbuddy.ai_job_request WHERE user_id = ? AND request_id = ?)
                """, owner.userId(), owner.userId(), request), null);
        owner.write("POST", "/chat", CHAT, request.toString());
        assertThat(jdbc.queryForMap("""
                SELECT generation,agent_tool_checkpoint FROM focusbuddy.ai_job
                WHERE id = (SELECT job_id FROM focusbuddy.ai_job_request WHERE user_id = ? AND request_id = ?)
                """, owner.userId(), request)).containsEntry("generation", 2L).containsEntry("agent_tool_checkpoint", null);
        assertNoWrites(candidate);
    }

    @Test
    void restConfirmedLedgerRecoversPartialChatResultAndDeletionInvalidatesBothPaths() throws Exception {
        UUID candidate = candidate();
        var rest = confirm(candidate, TASK, 200);
        trustedTool(candidate, null, redisProxy::disable);
        UUID request = UUID.randomUUID();
        JsonNode partial;
        try {
            partial = json(owner.write("POST", "/chat", CHAT, request.toString()), 200);
        } finally {
            redisProxy.enable();
        }
        assertThat(partial.path("status").asText()).isEqualTo("PARTIALLY_SUCCEEDED");
        assertThat(partial.at("/summaryFailure/stage").asText()).isEqualTo("AGENT_SUMMARY");
        assertThat(partial.at("/summaryFailure/code").asText()).isEqualTo("GLOBAL_LIMITER_UNAVAILABLE");
        assertThat(partial.at("/toolResults/0")).isEqualTo(rest.path("toolResult"));
        assertReferenceOnly(request, rest);
        assertThat(json(owner.send("GET", "/chat/jobs/" + request, null, null), 200).path("result")).isEqualTo(partial);
        assertCommitted(candidate, rest);
        assertThat(MODEL_CALLS).hasValue(2);

        jdbc.update("DELETE FROM focusbuddy.task WHERE user_id = ? AND id = ?", owner.userId(), taskId(rest));
        var unavailable = json(owner.send("GET", "/chat/jobs/" + request, null, null), 200);
        assertThat(unavailable.path("status").asText()).isEqualTo("PARTIALLY_SUCCEEDED");
        assertThat(unavailable.path("resultAvailability").asText()).isEqualTo("INVALIDATED");
        assertThat(unavailable.path("result").isNull()).isTrue();
        confirm(candidate, TASK, 410);
        assertReferenceOnly(request, rest);
    }

    @Test
    void trustedFirstWriteSharesTheCheckpointTransactionAndSuccessfulChatKeepsOnlyReferences() throws Exception {
        UUID candidate = candidate();
        UUID request = UUID.randomUUID();
        trustedTool(candidate, null, () -> assertThat(jdbc.queryForObject("""
                SELECT j.xmin = c.xmin AND c.xmin = t.xmin AS atomic
                FROM focusbuddy.ai_job_request r
                JOIN focusbuddy.ai_job j ON (j.user_id, j.id) = (r.user_id, r.job_id)
                JOIN focusbuddy.agent_task_confirmation c ON c.user_id = j.user_id
                JOIN focusbuddy.task t ON (t.id, t.user_id) = (c.live_task_id, c.user_id)
                WHERE r.request_id = ? AND c.confirmation_key = ?
                  AND j.agent_tool_checkpoint #>> '{0,operationId}' = c.operation_id
                """, Boolean.class, request, candidate)).isTrue());
        MODEL_CALLS.set(0);
        summarize = true;
        var reply = json(owner.write("POST", "/chat", CHAT, request.toString()), 200);
        assertThat(reply.path("status").asText()).isEqualTo("SUCCEEDED");
        var rest = confirm(candidate, TASK, 200);
        assertThat(reply.at("/toolResults/0")).isEqualTo(rest.path("toolResult"));
        assertReferenceOnly(request, rest);
        assertCommitted(candidate, rest);
    }

    @Test
    void legacyInlineCheckpointRemainsReadableWithoutBackfillingTheLedger() throws Exception {
        UUID confirmation = UUID.randomUUID();
        long task = json(owner.write("POST", "/tasks", TASK, confirmation.toString()), 200).path("id").asLong();
        UUID request = UUID.randomUUID();
        UUID job = UUID.randomUUID();
        UUID conversation = UUID.randomUUID();
        String checkpoint = """
                [{"confirmationId":"%s","result":{"code":"SAVED","message":"Legacy snapshot",
                    "pendingAction":null,"task":{"id":%d,"status":"TODO","stepCount":2}}}]
                """.formatted(confirmation, task);
        byte[] digest = new byte[32];
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job(id,user_id,operation,status,input_digest,user_admission_required,
                    user_admission_approved_at,agent_conversation_id,generation,send_intent_generation,
                    send_intent_at,lease_until,agent_tool_checkpoint)
                VALUES (?,?,'AGENT_CHAT','RUNNING',?,TRUE,clock_timestamp(),?,1,1,
                    clock_timestamp(),clock_timestamp()-interval '1 second',CAST(? AS jsonb))
                """, job, owner.userId(), digest, conversation, checkpoint);
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job_request(user_id,request_id,operation,request_digest,job_id)
                VALUES (?,?,'AGENT_CHAT',?,?)
                """, owner.userId(), request, digest, job);
        var recovered = json(owner.send("GET", "/chat/jobs/" + request, null, null), 200);
        assertThat(recovered.path("status").asText()).isEqualTo("PARTIALLY_SUCCEEDED");
        assertThat(recovered.at("/result/toolResults/0/result/message").asText()).isEqualTo("Legacy snapshot");
        assertThat(ledgerCount(confirmation)).isZero();
        assertThat(MODEL_CALLS).hasValue(0);
    }

    private void trustedTool(UUID candidate, Hook before, Hook after) throws Exception {
        var command = TaskCreateRequest.from(JSON.readTree(TASK)).command(candidate);
        var agent = app.getBean(FocusBuddyAgent.class);
        doAnswer(invocation -> {
            FocusBuddyChatRequest input = invocation.getArgument(0);
            FocusBuddyAgent.StreamEvents events = invocation.getArgument(1);
            FocusBuddyAgent.JobHooks hooks = invocation.getArgument(2);
            var context = new HashMap<>(hooks.toolContext());
            context.put(TaskCreationConfirmation.CONTEXT_KEY,
                    TaskCreationConfirmation.afterExplicitUserConfirmation(app.getBean(CurrentUserProvider.class), command));
            var writer = (CreateMicroTaskTool.ConfirmedWriter) context.get(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY);
            context.put(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY, (CreateMicroTaskTool.ConfirmedWriter) proof -> {
                run(before);
                var saved = writer.save(proof);
                run(after);
                return saved;
            });
            return agent.executeJob(input, events, new FocusBuddyAgent.JobHooks(hooks.jobId(), hooks.beforeSend(),
                    hooks.roundFinished(), hooks.evidenceShown(), hooks.afterCommit(), context, hooks.candidateFound()));
        }).when(agent).executeJob(any(), nullable(FocusBuddyAgent.StreamEvents.class),
                argThat(hooks -> hooks != null && !hooks.toolContext().containsKey(TaskCreationConfirmation.CONTEXT_KEY)));
    }

    private static void run(Hook hook) {
        if (hook == null) return;
        try { hook.run(); } catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static Browser newUser() throws Exception {
        String username = "r4b_" + UUID.randomUUID().toString().substring(0, 8);
        Browser.register(app, username);
        return Browser.signIn(app, username);
    }

    private UUID candidate() throws Exception {
        var response = json(owner.write("POST", "/chat", CHAT, UUID.randomUUID().toString()), 200);
        return UUID.fromString(response.at("/toolResults/0/result/pendingAction/requestId").asText());
    }

    private JsonNode confirm(UUID key, String body, int status) throws Exception {
        return json(owner.confirmTask(body, key).get(25, TimeUnit.SECONDS), status);
    }

    private String operationId(UUID key, String body) throws Exception {
        var fingerprint = TaskCreateRequest.from(JSON.readTree(body)).command(key).fingerprint();
        String input = "[\"create_micro_task:v1\",\"%d\",\"%s\",\"%s\"]".formatted(owner.userId(), key, fingerprint);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private void assertReferenceOnly(UUID request, JsonNode rest) throws Exception {
        var stored = JSON.readTree(jdbc.queryForObject("""
                SELECT j.result::text FROM focusbuddy.ai_job j JOIN focusbuddy.ai_job_request r ON (j.user_id,j.id) = (r.user_id,r.job_id)
                WHERE r.user_id = ? AND r.request_id = ?
                """, String.class, owner.userId(), request));
        assertThat(stored.path("version").asInt()).isEqualTo(3);
        assertThat(stored.at("/reply/toolResults").size()).isEqualTo(1);
        var entry = stored.at("/reply/toolResults/0/result");
        assertThat(entry.path("operationId")).isEqualTo(rest.path("operationId"));
        assertThat(entry.path("kind").asText()).isEqualTo("LEDGER_V1");
        assertThat(stored.toString()).doesNotContain("\"task\":", "\"stepCount\":", "\"code\":\"SAVED\"");
    }

    private void assertCommitted(UUID key, JsonNode response) throws Exception {
        long task = taskId(response);
        assertThat(task).isPositive();
        assertThat(count("SELECT count(*) FROM focusbuddy.task WHERE user_id = ? AND client_request_id = ?", owner.userId(), key)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM focusbuddy.task_step WHERE task_id = ? AND user_id = ?", task, owner.userId())).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM focusbuddy.task_event WHERE task_id = ? AND user_id = ? AND event_type = 'TASK_CREATED'",
                task, owner.userId())).isEqualTo(1);
        assertThat(ledgerCount(key)).isEqualTo(1);
        var persisted = jdbc.queryForMap("""
                SELECT operation_id,original_task_id,tool_result::text AS snapshot FROM focusbuddy.agent_task_confirmation
                WHERE user_id = ? AND confirmation_key = ?
                """, owner.userId(), key);
        assertThat(persisted).containsEntry("operation_id", response.path("operationId").asText()).containsEntry("original_task_id", task);
        assertThat(JSON.readTree((String) persisted.get("snapshot"))).isEqualTo(response.path("toolResult"));
    }

    private void assertNoWrites(UUID key) {
        assertThat(count("SELECT count(*) FROM focusbuddy.task WHERE user_id = ? AND client_request_id = ?", owner.userId(), key)).isZero();
        assertThat(ledgerCount(key)).isZero();
    }

    private int ledgerCount(UUID key) {
        return count("SELECT count(*) FROM focusbuddy.agent_task_confirmation WHERE user_id = ? AND confirmation_key = ?", owner.userId(), key);
    }

    private static int count(String sql, Object... parameters) {
        return jdbc.queryForObject(sql, Integer.class, parameters);
    }

    private static long taskId(JsonNode response) {
        return response.at("/toolResult/result/task/id").asLong();
    }

    private static JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertThat(response.statusCode()).as("HTTP body: %s", response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static <T extends GenericContainer<?>> T loopback(T container) {
        container.withCreateContainerCmdModifier(cmd -> {
            var ports = new Ports();
            for (var exposed : cmd.getExposedPorts()) ports.bind(exposed, Ports.Binding.bindIp("127.0.0.1"));
            cmd.getHostConfig().withPortBindings(ports);
        });
        return container;
    }

    @FunctionalInterface
    private interface Hook { void run() throws Exception; }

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
}
