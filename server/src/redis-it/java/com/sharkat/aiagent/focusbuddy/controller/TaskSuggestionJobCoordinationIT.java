package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import com.sharkat.aiagent.focusbuddy.controller.TaskSuggestionJobPostgresIT.Browser;
import com.sharkat.aiagent.focusbuddy.redis.AiJobInflightStore;
import com.sharkat.aiagent.focusbuddy.service.AiJobAdmission;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import com.sharkat.aiagent.focusbuddy.support.LoopbackModelRateLimitFixture;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

@Testcontainers
public class TaskSuggestionJobCoordinationIT {
    private static final String REDIS_IMAGE = System.getenv().getOrDefault("FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");
    private static final String PASSWORD = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    private static final String OWNER = "r2b_owner";
    private static final String OTHER = "r2b_other";
    private static final String MODEL = "qwen3.8-flash";
    private static final int PROXY_PORT = 8666;
    private static final String SCOPE = "r2b-" + UUID.randomUUID().toString().substring(0, 8);
    private static final UUID LEGACY_SUCCESS = UUID.randomUUID();
    private static final UUID LEGACY_RUNNING = UUID.randomUUID();
    private static final String CANDIDATE = """
            {"title":"Read the notes","steps":["Open the notes","Write a question"],"suggestedFirstStep":"Open the notes",
             "suggestedTimeboxSeconds":120,"reason":"Start with one page","evidenceRecordIds":[]}
            """;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Network NETWORK = Network.newNetwork();
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static final AtomicReference<Gate> PROVIDER_GATE = new AtomicReference<>();
    private static volatile Gate beforeIntent;
    private static Path beforeIntentFile;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK).withDatabaseName("focusbuddy_coordination_it")
            .withUsername("fb_coordination_it").withPassword(PASSWORD);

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
    private static ExecutorService providerWorkers;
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
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("focusbuddy_coordination_it");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class)).isBetween(160000, 169999);
        var versions = Arrays.stream(new PathMatchingResourcePatternResolver()
                        .getResources("classpath:db/focusbuddy/V*.sql"))
                .filter(resource -> resource.getFilename().matches("V00[1-9]__.*\\.sql"))
                .sorted(Comparator.comparing(resource -> resource.getFilename()))
                .toArray(org.springframework.core.io.Resource[]::new);
        assertThat(versions).hasSize(9);
        new ResourceDatabasePopulator(versions).execute(dataSource);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
        assertThat(redis("INFO", "server")).contains(REDIS_IMAGE.equals("redis:7.4.12-bookworm")
                ? "redis_version:7.4.12" : "redis_version:7.4.");
        proxy = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getMappedPort(8474))
                .createProxy("coordination-redis", "0.0.0.0:" + PROXY_PORT, "redis:6379");
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerWorkers = Executors.newVirtualThreadPerTaskExecutor();
        provider.setExecutor(providerWorkers);
        provider.createContext("/", TaskSuggestionJobCoordinationIT::respond);
        provider.start();
        appA = startApplication(MODEL, true);
        appB = startApplication(MODEL, false);
        Browser.register(appA, OWNER);
        Browser.register(appB, OTHER);
        ownerA = Browser.signIn(appA, OWNER);
        ownerB = Browser.signIn(appB, OWNER);
        other = Browser.signIn(appB, OTHER);
        legacyJob(LEGACY_SUCCESS, true);
        legacyJob(LEGACY_RUNNING, false);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V010__ai_job_execution_fencing.sql"))
                .execute(dataSource);
        UUID v010Job = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, input_digest,
                    send_intent_generation, send_intent_at, result, finished_at, result_expires_at)
                VALUES (?, ?, 'TASK_SUGGESTION', 'SUCCEEDED', 1, ?, 1, clock_timestamp(), CAST(? AS jsonb),
                    clock_timestamp(), clock_timestamp() + INTERVAL '7 days')
                """, v010Job, ownerA.userId(), new byte[32], CANDIDATE);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V011__schedule_generation_jobs.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V012__ai_job_user_admission.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V013__ai_job_token_usage.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V014__ai_job_global_rate_limit.sql"))
                .execute(dataSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/focusbuddy/V015__agent_chat_jobs.sql"),
                new ClassPathResource("db/focusbuddy/V016__agent_candidate_slots.sql"),
                new ClassPathResource("db/focusbuddy/V017__agent_task_confirmation_ledger.sql")).execute(dataSource);
        assertThat(jdbc.queryForObject("SELECT status FROM focusbuddy.ai_job WHERE id = ?", String.class, v010Job))
                .isEqualTo("SUCCEEDED");
    }

    @AfterAll
    static void stop() {
        if (appA != null) appA.close();
        if (appB != null) appB.close();
        if (provider != null) provider.stop(0);
        if (providerWorkers != null) providerWorkers.shutdownNow();
    }

    @BeforeEach
    void reset() {
        REQUESTS.set(0);
        beforeIntent = null;
        PROVIDER_GATE.set(null);
    }

    @Test
    void twentyRequestsAndIndependentAliasesShareOneJobAcrossTwoInstances() throws Exception {
        UUID original = UUID.randomUUID();
        UUID alias = UUID.randomUUID();
        String input = "Read notes from both instances";
        var gate = holdProvider();
        var first = ownerA.submitAsync(input, original);
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            gate.awaitEntry();
            UUID job = jobId(original);
            assertThat(jdbc.queryForObject("""
                    SELECT send_intent_generation = generation AND
                        extract(epoch FROM (lease_until - send_intent_at)) BETWEEN 59 AND 61
                    FROM focusbuddy.ai_job WHERE id = ?
                    """, Boolean.class, job)).isTrue();
            var barrier = new CyclicBarrier(20);
            var duplicates = IntStream.range(0, 20).mapToObj(i -> clients.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return (i % 2 == 0 ? ownerA : ownerB).submit(input, original.toString());
            })).toList();
            for (var pending : duplicates) assertThat(accepted(pending.get(15, TimeUnit.SECONDS))).isEqualTo(job);
            assertThat(accepted(ownerB.submit(input, alias.toString()))).isEqualTo(job);
            assertThat(json(ownerA.find(alias)).path("jobId").asText()).isEqualTo(job.toString());
            assertThat(other.find(alias).statusCode()).isEqualTo(404);
            assertThat(REQUESTS).hasValue(1);

            UUID force = UUID.randomUUID();
            assertThat(force(ownerB, input, force).statusCode()).isEqualTo(200);
            assertThat(jobId(force)).isNotEqualTo(job);
            assertThat(force(ownerA, input, force).statusCode()).isEqualTo(200);
            error(ownerB.submit(input, force.toString()), 409, "IDEMPOTENCY_KEY_REUSED");
            UUID changed = UUID.randomUUID();
            assertThat(ownerB.submit(input + " tomorrow", changed.toString()).statusCode()).isEqualTo(200);
            assertThat(jobId(changed)).isNotEqualTo(job);
            UUID privateRequest = UUID.randomUUID();
            assertThat(other.submit(input, privateRequest.toString()).statusCode()).isEqualTo(200);
            assertThat(jobId(privateRequest)).isNotEqualTo(job);
            assertThat(REQUESTS).hasValue(4);
        } finally {
            gate.release();
        }
        assertThat(first.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(json(ownerB.submit(input, alias.toString()))).isEqualTo(JSON.readTree(CANDIDATE));
        assertThat(REQUESTS).hasValue(4);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(redis("GET", requestKey(original))).isEmpty());
    }

    @Test
    void modelConfigurationChangeDoesNotMergeButAnExistingRequestStillReplays() throws Exception {
        UUID request = UUID.randomUUID();
        UUID changed = UUID.randomUUID();
        String input = "Check the active model configuration";
        var gate = holdProvider();
        var first = ownerA.submitAsync(input, request);
        try {
            gate.awaitEntry();
            try (var variant = startApplication("qwen-plus", false)) {
                var differentModel = Browser.signIn(variant, OWNER);
                assertThat(accepted(differentModel.submit(input, request.toString()))).isEqualTo(jobId(request));
                assertThat(differentModel.submit(input, changed.toString()).statusCode()).isEqualTo(200);
                assertThat(jobId(changed)).isNotEqualTo(jobId(request));
                assertThat(REQUESTS).hasValue(2);
            }
        } finally {
            gate.release();
        }
        assertThat(first.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
    }

    @Test
    void strictBooleanValidationAndLegacyRequests() throws Exception {
        UUID rejected = UUID.randomUUID();
        for (String invalid : List.of("\"true\"", "1", "null", "[]", "{}")) {
            error(ownerA.submitJson("{\"description\":\"force\",\"forceNew\":" + invalid + "}", rejected.toString()),
                    400, "INVALID_REQUEST");
        }
        error(ownerA.submitJson("{\"description\":\"force\",\"other\":false}", rejected.toString()), 400, "INVALID_REQUEST");
        error(ownerA.submitJson("{\"description\":\"force\",\"forceNew\":true,\"forceNew\":false}", rejected.toString()),
                400, "INVALID_REQUEST");
        assertThat(ownerA.find(rejected).statusCode()).isEqualTo(404);
        assertThat(json(ownerA.submit("Legacy request", LEGACY_SUCCESS.toString()))).isEqualTo(JSON.readTree(CANDIDATE));
        error(force(ownerA, "Legacy request", LEGACY_SUCCESS), 409, "IDEMPOTENCY_KEY_REUSED");
        error(ownerB.submit("Legacy request", LEGACY_RUNNING.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
        assertThat(REQUESTS).hasValue(0);

        String input = "Absent force matches explicit false";
        UUID implicit = UUID.randomUUID();
        assertThat(ownerA.submit(input, implicit.toString()).statusCode()).isEqualTo(200);
        assertThat(ownerB.submitJson(JSON.createObjectNode().put("description", input).put("forceNew", false).toString(),
                implicit.toString()).statusCode()).isEqualTo(200);
        assertThat(REQUESTS).hasValue(1);
    }

    @Test
    void oldExecutionCannotDispatchOrOverwriteAfterNewGenerationClaims() throws Exception {
        var oldGate = new Gate();
        beforeIntent = oldGate;
        UUID original = UUID.randomUUID();
        UUID alias = UUID.randomUUID();
        String input = "Recover only a request that did not reach dispatch";
        var pending = ownerA.submitAsync(input, original);
        var providerGate = holdProvider();
        try {
            oldGate.awaitEntry();
            UUID job = jobId(original);
            assertThat(generation(job)).isEqualTo(1);
            assertThat(intent(job)).isNull();
            expire(job);
            assertThat(json(ownerB.find(original)).path("status").asText()).isEqualTo("RUNNING");
            var resumed = ownerB.submitAsync(input, alias);
            providerGate.awaitEntry();
            assertThat(generation(job)).isEqualTo(2);
            assertThat(intent(job)).isEqualTo(2);
            oldGate.release();
            assertThat(accepted(pending.get(10, TimeUnit.SECONDS))).isEqualTo(job);
            assertThat(REQUESTS).hasValue(1);
            providerGate.release();
            assertThat(resumed.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(json(ownerA.find(original)).path("result")).isEqualTo(JSON.readTree(CANDIDATE));
        } finally {
            oldGate.release();
            providerGate.release();
        }
    }

    @Test
    void saturatedWorkerImmediatelyClosesTheCommittedTakeover() throws Exception {
        var occupied = new CountDownLatch(2);
        var free = new CountDownLatch(1);
        var workers = appB.getBean("taskSuggestionWorkers", ExecutorService.class);
        var tasks = IntStream.range(0, 2).mapToObj(i -> workers.submit(() -> {
            occupied.countDown();
            return free.await(20, TimeUnit.SECONDS);
        })).toList();
        var oldGate = new Gate();
        beforeIntent = oldGate;
        UUID original = UUID.randomUUID();
        var pending = ownerA.submitAsync("Busy after claiming a new generation", original);
        try {
            oldGate.awaitEntry();
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            UUID job = jobId(original);
            expire(job);
            error(ownerB.submit("Busy after claiming a new generation", original.toString()), 503, "MODEL_BUSY");
            var state = json(ownerB.find(original));
            assertThat(state.path("status").asText()).isEqualTo("FAILED");
            assertThat(state.path("errorCode").asText()).isEqualTo("MODEL_BUSY");
            assertThat(generation(job)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT lease_until IS NULL FROM focusbuddy.ai_job WHERE id = ?", Boolean.class, job))
                    .isTrue();
            oldGate.release();
            error(pending.get(10, TimeUnit.SECONDS), 503, "MODEL_BUSY");
            assertThat(REQUESTS).hasValue(0);
        } finally {
            oldGate.release();
            free.countDown();
            for (var task : tasks) task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void redisDisconnectTimeoutAndRestartDoNotBlockDurableCoordination() throws Exception {
        proxy.disable();
        try {
            runThroughRedisFault("Disconnect", false);
        } finally {
            proxy.enable();
        }

        var delay = proxy.toxics().latency("marker-timeout", ToxicDirection.DOWNSTREAM, 1000);
        try {
            runThroughRedisFault("Command timeout", false);
        } finally {
            delay.remove();
        }

        runThroughRedisFault("Redis restart", true);
        assertThat(REQUESTS).hasValue(3);
    }

    private static void runThroughRedisFault(String input, boolean restart) throws Exception {
        var gate = holdProvider();
        UUID request = UUID.randomUUID();
        UUID alias = UUID.randomUUID();
        int modelBefore = REQUESTS.get();
        var first = ownerA.submitAsync(input, request);
        try {
            gate.awaitEntry();
            UUID job = jobId(request);
            if (restart) {
                assertThat(redis("GET", requestKey(request))).contains(job.toString());
                REDIS.getDockerClient().restartContainerCmd(REDIS.getContainerId()).exec();
                await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> assertThat(redis("PING")).isEqualTo("PONG"));
                assertThat(redis("GET", requestKey(request))).isEmpty();
            }
            assertThat(accepted(ownerB.submit(input, alias.toString()))).isEqualTo(job);
            assertThat(REQUESTS).hasValue(modelBefore + 1);
        } finally {
            gate.release();
        }
        assertThat(first.get(12, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(ownerB.submit(input, alias.toString()).statusCode()).isEqualTo(200);
        assertThat(REQUESTS).hasValue(modelBefore + 1);
    }

    @Test
    void expiredRedisOwnerCannotRenewOrDeleteReplacementAndLuaRejectsInvalidTtls() throws Exception {
        var store = appB.getBean(AiJobInflightStore.class);
        var template = appB.getBean(StringRedisTemplate.class);
        UUID request = UUID.randomUUID();
        UUID job = UUID.randomUUID();
        var old = store.marker(ownerA.userId(), request, new byte[32], false, job, 1);
        var replacement = store.marker(ownerA.userId(), request, new byte[32], false, job, 2);
        String key = requestKey(request);
        store.tryMark(old);
        assertThat(redis("GET", key)).isEqualTo(old.owner());
        assertThat(redis("PEXPIRE", key, "50")).isEqualTo("1");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(redis("GET", key)).isEmpty());
        store.tryMark(replacement);
        store.renew(old);
        store.release(old);
        assertThat(redis("GET", key)).isEqualTo(replacement.owner());

        var renew = script("compare-and-expire.lua");
        for (String invalid : List.of("0", "-1", "1.5", "1e3", "bad", "60001")) {
            assertThat(template.execute(renew, List.of(key), replacement.owner(), invalid)).isZero();
        }
        assertThat(template.execute(renew, List.of(key), replacement.owner(), "5500")).isEqualTo(1);
        assertThat(Long.parseLong(redis("PTTL", key))).isBetween(1L, 5500L);
        assertThat(redis("SET", key, replacement.owner())).isEqualTo("OK");
        assertThat(template.execute(renew, List.of(key), replacement.owner(), "5000")).isZero();
        assertThat(template.execute(script("compare-and-delete.lua"), List.of(key), replacement.owner())).isZero();
        assertThat(redis("PTTL", key)).isEqualTo("-1");
        assertThat(redis("DEL", key)).isEqualTo("1");
        store.tryMark(replacement);
        store.release(replacement);
        assertThat(redis("GET", key)).isEmpty();
    }

    @Test
    void unavailableRedisDuringTakeoverAndFailedIntentWriteKeepPostgresAuthoritative() throws Exception {
        var oldGate = new Gate();
        beforeIntent = oldGate;
        UUID request = UUID.randomUUID();
        String input = "Take over while Redis is offline";
        var first = ownerA.submitAsync(input, request);
        try {
            oldGate.awaitEntry();
            UUID job = jobId(request);
            expire(job);
            proxy.disable();
            assertThat(ownerB.submit(input, request.toString()).statusCode()).isEqualTo(200);
            assertThat(generation(job)).isEqualTo(2);
            oldGate.release();
            assertThat(first.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            oldGate.release();
            proxy.enable();
        }

        jdbc.execute("""
                CREATE FUNCTION focusbuddy.r2b_fail_intent() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture rejects durable intent'; END; $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER r2b_fail_intent BEFORE UPDATE ON focusbuddy.ai_job
                    FOR EACH ROW WHEN (OLD.send_intent_generation IS NULL AND NEW.send_intent_generation IS NOT NULL)
                    EXECUTE FUNCTION focusbuddy.r2b_fail_intent()
                    """);
            UUID failed = UUID.randomUUID();
            error(ownerB.submit("Storage before dispatch", failed.toString()), 503, "STORAGE_UNAVAILABLE");
            assertThat(intent(jobId(failed))).isNull();
            assertThat(REQUESTS).hasValue(1);
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS r2b_fail_intent ON focusbuddy.ai_job");
            jdbc.execute("DROP FUNCTION focusbuddy.r2b_fail_intent()");
        }
    }

    @Test
    void aLateReplyCannotReplaceAnUnknownTerminalResultAcrossInstances() throws Exception {
        UUID request = UUID.randomUUID();
        UUID alias = UUID.randomUUID();
        String input = "Do not save a response past the database lease";
        var gate = holdProvider();
        var first = ownerA.submitAsync(input, request);
        try {
            gate.awaitEntry();
            UUID job = jobId(request);
            expire(job);
            error(ownerB.submit(input, alias.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
            assertThat(jobId(alias)).isEqualTo(job);
            assertThat(generation(job)).isEqualTo(1);
        } finally {
            gate.release();
        }
        error(first.get(10, TimeUnit.SECONDS), 502, "PROVIDER_OUTCOME_UNKNOWN");
        var stored = json(ownerB.find(request));
        assertThat(stored.path("status").asText()).isEqualTo("FAILED");
        assertThat(stored.path("result").isNull()).isTrue();
        assertThat(REQUESTS).hasValue(1);
    }

    @Test
    void killingOwnedProcessBeforeOrAfterIntentOnlyRecoversTheUnsentGeneration(@TempDir Path tmp) throws Exception {
        for (boolean sent : new boolean[]{false, true}) {
            var gate = sent ? holdProvider() : null;
            Path dir = Files.createDirectory(tmp.resolve(sent ? "sent" : "unsent"));
            Path portFile = dir.resolve("port");
            Path intentGate = dir.resolve("before-intent");
            var child = startChild(dir, portFile, sent ? "-" : intentGate.toString());
            UUID request = UUID.randomUUID();
            String input = sent ? "Process stopped after dispatch" : "Process stopped before dispatch";
            try {
                await().atMost(Duration.ofSeconds(35)).until(() -> Files.exists(portFile) && Files.size(portFile) > 0);
                var browser = Browser.signIn(Integer.parseInt(Files.readString(portFile).strip()), OWNER);
                var response = browser.submitAsync(input, request);
                if (sent) gate.awaitEntry();
                else await().atMost(Duration.ofSeconds(12)).until(() -> Files.exists(intentGate));
                assertThat(intent(jobId(request))).isEqualTo(sent ? 1L : null);
                child.destroyForcibly();
                assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
                await().atMost(Duration.ofSeconds(5)).until(response::isCompletedExceptionally);
                expire(jobId(request));
                if (sent) {
                    error(ownerB.submit(input, request.toString()), 502, "PROVIDER_OUTCOME_UNKNOWN");
                    assertThat(generation(jobId(request))).isEqualTo(1);
                } else {
                    assertThat(ownerB.submit(input, request.toString()).statusCode()).isEqualTo(200);
                    assertThat(generation(jobId(request))).isEqualTo(2);
                }
            } finally {
                if (gate != null) gate.release();
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
                }
            }
        }
        assertThat(REQUESTS).hasValue(2);
    }

    private static Process startChild(Path dir, Path portFile, String intentGate) throws IOException {
        var args = new ArrayList<>(List.of("-Duser.timezone=Pacific/Honolulu", "-cp",
                System.getProperty("surefire.test.class.path"), ChildServer.class.getName(), portFile.toString(), intentGate));
        args.addAll(options(MODEL));
        Path argFile = dir.resolve("java.args");
        Files.write(argFile, args.stream().map(arg -> "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\"").toList());
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        return new ProcessBuilder(java.toString(), "@" + argFile).redirectErrorStream(true)
                .redirectOutput(dir.resolve("child.log").toFile()).start();
    }

    public static final class ChildServer {
        public static void main(String[] args) throws IOException {
            beforeIntentFile = "-".equals(args[1]) ? null : Path.of(args[1]);
            var context = builder(beforeIntentFile != null).run(Arrays.copyOfRange(args, 2, args.length));
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            Files.writeString(Path.of(args[0]), Integer.toString(port));
        }
    }

    private static DefaultRedisScript<Long> script(String name) {
        var script = new DefaultRedisScript<Long>();
        script.setLocation(new ClassPathResource("redis/focusbuddy/" + name));
        script.setResultType(Long.class);
        return script;
    }

    private static HttpResponse<String> force(Browser browser, String input, UUID request) throws Exception {
        return browser.submitJson(JSON.createObjectNode().put("description", input).put("forceNew", true).toString(),
                request.toString());
    }

    private static Gate holdProvider() {
        var gate = new Gate();
        PROVIDER_GATE.set(gate);
        return gate;
    }

    private static void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            REQUESTS.incrementAndGet();
            var gate = PROVIDER_GATE.getAndSet(null);
            if (gate != null) gate.hold();
            var body = JSON.writeValueAsBytes(Map.of("request_id", "fixture", "output", Map.of("choices", List.of(Map.of(
                    "finish_reason", "stop", "message", Map.of("role", "assistant", "content", CANDIDATE)))),
                    "usage", Map.of("input_tokens", 2, "output_tokens", 3, "total_tokens", 5)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static void legacyJob(UUID request, boolean success) throws Exception {
        UUID job = UUID.randomUUID();
        if (success) {
            jdbc.update("""
                    INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, result, finished_at, result_expires_at)
                    VALUES (?, ?, 'TASK_SUGGESTION', 'SUCCEEDED', 1, CAST(? AS jsonb), clock_timestamp(),
                            clock_timestamp() + INTERVAL '7 days')
                    """, job, ownerA.userId(), CANDIDATE);
        } else {
            jdbc.update("""
                    INSERT INTO focusbuddy.ai_job (id, user_id, operation, status, generation, lease_until)
                    VALUES (?, ?, 'TASK_SUGGESTION', 'RUNNING', 1, clock_timestamp() - INTERVAL '1 second')
                    """, job, ownerA.userId());
        }
        byte[] digest = MessageDigest.getInstance("SHA-256").digest("TASK_SUGGESTION:v1\nLegacy request".getBytes(StandardCharsets.UTF_8));
        jdbc.update("""
                INSERT INTO focusbuddy.ai_job_request (user_id, request_id, operation, request_digest, job_id)
                VALUES (?, ?, 'TASK_SUGGESTION', ?, ?)
                """, ownerA.userId(), request, digest, job);
    }

    private static ConfigurableApplicationContext startApplication(String model, boolean fixture) {
        return builder(fixture).run(options(model).toArray(String[]::new));
    }

    private static SpringApplicationBuilder builder(boolean fixture) {
        return fixture ? new SpringApplicationBuilder(FocusBuddyApplication.class, GateConfiguration.class, CoordinationAdmissionFixture.class, LoopbackModelRateLimitFixture.class)
                : new SpringApplicationBuilder(FocusBuddyApplication.class, CoordinationAdmissionFixture.class, LoopbackModelRateLimitFixture.class);
    }

    private static List<String> options(String model) {
        return List.of("--spring.config.location=classpath:/application.yml", "--spring.profiles.active=local",
                "--server.port=0", "--server.address=127.0.0.1", "--server.forward-headers-strategy=none",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(), "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + PASSWORD, "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false", "--focusbuddy.schedule.qwen-enabled=false", "--focusbuddy.wechat.enabled=false",
                "--focusbuddy.redis.enabled=true", "--spring.data.redis.host=" + TOXIPROXY.getHost(),
                "--spring.data.redis.port=" + TOXIPROXY.getMappedPort(PROXY_PORT), "--spring.data.redis.password=" + PASSWORD,
                "--spring.data.redis.timeout=300ms",
                "--spring.ai.dashscope.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.api-key=focusbuddy-r2a-local-fixture",
                "--spring.ai.dashscope.chat.base-url=http://127.0.0.1:" + provider.getAddress().getPort(),
                "--spring.ai.dashscope.chat.options.model=" + model, "--spring.ai.dashscope.chat.options.multi-model=false",
                "--focusbuddy.ai.task-suggestion-jobs.enabled=true", "--focusbuddy.ai.task-suggestion-jobs.redis-scope=" + SCOPE);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CoordinationAdmissionFixture {
        // Test-only stub isolating R2-B inflight hint outage tests from R3-A1 fail-closed admission.
        @Primary
        @Bean
        AiJobAdmission coordinationAllowAdmission() {
            return (userId, jobId) -> AiJobAdmission.Decision.ALLOW;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class GateConfiguration {
        @Bean
        static BeanPostProcessor workerBeforeIntentGate() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (!(bean instanceof AiJobInflightStore store)) return bean;
                    var instrumented = spy(store);
                    doAnswer(call -> {
                        call.callRealMethod();
                        if (beforeIntentFile != null) {
                            Files.writeString(beforeIntentFile, "ready");
                            new Gate().hold();
                        }
                        var gate = beforeIntent;
                        if (gate != null) gate.hold();
                        return null;
                    }).when(instrumented).tryMark(any());
                    return instrumented;
                }
            };
        }
    }

    private static UUID jobId(UUID request) {
        return jdbc.queryForObject("SELECT job_id FROM focusbuddy.ai_job_request WHERE request_id = ?", UUID.class, request);
    }

    private static long generation(UUID job) {
        return jdbc.queryForObject("SELECT generation FROM focusbuddy.ai_job WHERE id = ?", Long.class, job);
    }

    private static Long intent(UUID job) {
        return jdbc.queryForObject("SELECT send_intent_generation FROM focusbuddy.ai_job WHERE id = ?", Long.class, job);
    }

    private static void expire(UUID job) {
        assertThat(jdbc.update("UPDATE focusbuddy.ai_job SET lease_until = clock_timestamp() - INTERVAL '1 second' WHERE id = ?",
                job)).isEqualTo(1);
    }

    private static String requestKey(UUID request) {
        return "fb:ai:inflight:request:" + SCOPE + ":" + ownerA.userId() + ":" + request;
    }

    private static String redis(String... args) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("sh", "-ec", "REDISCLI_AUTH=\"$REDIS_PASSWORD\" exec redis-cli --raw \"$@\"", "sh"));
        command.addAll(List.of(args));
        var result = REDIS.execInContainer(command.toArray(String[]::new));
        assertThat(result.getExitCode()).isZero();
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
                    assertThat(bindings).singleElement().satisfies(binding -> assertThat(binding.getHostIp()).isEqualTo("127.0.0.1"));
                });
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }

    private static UUID accepted(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(202);
        return UUID.fromString(json(response).path("jobId").asText());
    }

    private static void error(HttpResponse<String> response, int status, String code) throws IOException {
        assertThat(response.statusCode()).as("HTTP response %s", response.body()).isEqualTo(status);
        assertThat(json(response).path("code").asText()).isEqualTo(code);
    }

    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void awaitEntry() throws InterruptedException {
            assertThat(entered.await(12, TimeUnit.SECONDS)).as("fixture entered").isTrue();
        }

        void hold() {
            entered.countDown();
            try {
                if (!released.await(22, TimeUnit.SECONDS)) throw new AssertionError("Fixture was not released");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            }
        }

        void release() {
            released.countDown();
        }
    }
}
