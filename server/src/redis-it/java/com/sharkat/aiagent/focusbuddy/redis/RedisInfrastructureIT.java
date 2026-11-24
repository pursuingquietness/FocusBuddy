package com.sharkat.aiagent.focusbuddy.redis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Ports;
import com.sharkat.aiagent.FocusBuddyApplication;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;

@Testcontainers
class RedisInfrastructureIT {
    private static final String REDIS_IMAGE = System.getenv().getOrDefault(
            "FOCUSBUDDY_REDIS_IMAGE", "redis:7.4.12-bookworm");
    private static final String REDIS_PASSWORD = randomPassword();
    private static final int PROXY_PORT = 8666;
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> postgres = loopback(new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")))
            .withNetwork(NETWORK)
            .withDatabaseName("focusbuddy_redis_it")
            .withUsername("fb_redis_it")
            .withPassword(randomPassword());

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
            .withNetwork(NETWORK)
            .withNetworkAliases("redis")
            .withEnv("REDIS_PASSWORD", REDIS_PASSWORD)
            .withTmpFs(Map.of("/data", "rw"))
            .withCopyFileToContainer(MountableFile.forHostPath("../deploy/showcase/redis-entrypoint.sh"),
                    "/opt/focusbuddy/redis-entrypoint.sh")
            .withCommand("sh", "/opt/focusbuddy/redis-entrypoint.sh");

    @Container
    static final ToxiproxyContainer toxiproxy = loopback(new ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.5.0"))
            .withNetwork(NETWORK);

    private static Proxy proxy;

    @BeforeAll
    static void prepareIsolatedServices() throws Exception {
        verifyMappedPort(postgres, 5432);
        verifyMappedPort(toxiproxy, PROXY_PORT);
        verifyMappedPort(toxiproxy, 8474);
        assertThat(redis.isRunning()).isTrue();
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("select current_database()", String.class)).isEqualTo("focusbuddy_redis_it");
        assertThat(jdbc.queryForObject("show server_version_num", Integer.class)).isBetween(160000, 169999);
        var migrations = new PathMatchingResourcePatternResolver().getResources("classpath:db/focusbuddy/V*.sql");
        assertThat(migrations.length).isGreaterThanOrEqualTo(8);
        Arrays.sort(migrations, Comparator.comparing(resource -> resource.getFilename()));
        new ResourceDatabasePopulator(migrations).execute(source);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(
                () -> assertThat(redisCommand("ping")).isEqualTo("PONG"));
        proxy = new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getMappedPort(8474))
                .createProxy("focusbuddy-redis", "0.0.0.0:" + PROXY_PORT, "redis:6379");
    }

    @Test
    void authenticatedRedisUsesVolatileMemoryAndExpiresKeys() throws Exception {
        try (var app = startApplication()) {
            assertThat(app.getBean(RedisReadinessProbe.class).check()).isEqualTo(RedisReadinessProbe.Status.UP);
            verifyJdbcSessionRepository(app);
            var denied = redis.execInContainer("redis-cli", "--raw", "ping");
            assertThat(denied.getStdout() + denied.getStderr()).contains("NOAUTH");
            assertThat(redisCommand("info server")).contains(
                    REDIS_IMAGE.equals("redis:7.4.12-bookworm") ? "redis_version:7.4.12" : "redis_version:7.4.");
            assertThat(redisCommand("config get maxmemory maxmemory-policy appendonly"))
                    .contains("67108864", "noeviction", "appendonly\nno");
            assertThat(redisCommand("config get save")).isEqualTo("save");
            assertThat(redis.getContainerInfo().getNetworkSettings().getPorts().getBindings().values())
                    .allMatch(bindings -> bindings == null || bindings.length == 0);

            var values = app.getBean(StringRedisTemplate.class);
            var key = "fb:it:" + UUID.randomUUID() + ":ttl";
            values.opsForValue().set(key, "fixture", Duration.ofSeconds(2));
            assertThat(values.opsForValue().get(key)).isEqualTo("fixture");
            assertThat(values.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS)).isBetween(1L, 2000L);
            await().atMost(Duration.ofSeconds(6)).untilAsserted(
                    () -> assertThat(values.opsForValue().get(key)).isNull());
        }
    }

    @Test
    void startsWithoutRedisAndKeepsLoginAndManualTasksInPostgres() throws Exception {
        proxy.disable();
        try (var app = startApplication()) {
            assertThat(app.getBean(RedisReadinessProbe.class).check()).isEqualTo(RedisReadinessProbe.Status.CONNECTION_FAILED);
            verifyJdbcSessionRepository(app);
            String credentials = new ObjectMapper().createObjectNode()
                    .put("username", "r1a_user").put("password", randomPassword()).toString();
            assertThat(new Browser(app).write("POST", "/auth/register", credentials).statusCode()).isEqualTo(204);
            var browser = new Browser(app);
            var login = browser.write("POST", "/auth/login", credentials);
            assertThat(login.statusCode()).isEqualTo(204);
            assertThat(login.headers().firstValue("Set-Cookie")).hasValueSatisfying(cookie ->
                    assertThat(cookie).contains("FOCUSBUDDY_SESSION=", "Path=/api", "HttpOnly", "SameSite=Lax"));
            assertThat(browser.read("/me").statusCode()).isEqualTo(200);

            var jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("""
                    select count(*) from focusbuddy.spring_session s
                    join focusbuddy.spring_session_attributes a on a.session_primary_id = s.primary_id
                    where a.attribute_name = 'SPRING_SECURITY_CONTEXT' and s.max_inactive_interval = 1800
                    """, Integer.class)).isPositive();

            var task = browser.write("POST", "/tasks", """
                    {"title":"Redis outage fixture","steps":["Open the file","Write one line"]}
                    """);
            assertThat(task.statusCode()).isEqualTo(200);
            String taskPath = "/tasks/" + browser.json(task).path("id").asLong();
            assertThat(browser.json(browser.read(taskPath)).path("status").asText()).isEqualTo("TODO");
            assertThat(browser.write("POST", taskPath + "/complete", null).statusCode()).isEqualTo(200);
            assertThat(browser.json(browser.read(taskPath)).path("status").asText()).isEqualTo("COMPLETED");
        } finally {
            proxy.enable();
        }
    }

    @Test
    void distinguishesHandshakeAndCommandTimeoutAndRecoversAfterDisconnect() throws Exception {
        try (var app = startApplication()) {
            var probe = app.getBean(RedisReadinessProbe.class);
            var factory = app.getBean(RedisConnectionFactory.class);
            try (var connection = factory.getConnection()) {
                assertThat(connection.ping()).isEqualTo("PONG");
                var delay = proxy.toxics().latency("slow-replies", ToxicDirection.DOWNSTREAM, 2100);
                try {
                    assertThat(probe.check()).isEqualTo(RedisReadinessProbe.Status.CONNECTION_TIMEOUT);
                    var failure = catchThrowableOfType(connection::ping, DataAccessException.class);
                    assertThat(failure).isNotNull();
                    assertThat(RedisReadinessProbe.classify(failure)).isEqualTo(RedisReadinessProbe.Status.COMMAND_TIMEOUT);
                } finally {
                    delay.remove();
                }
                proxy.disable();
                try {
                    await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                            assertThat(catchThrowableOfType(connection::ping, DataAccessException.class)).isNotNull());
                    assertThat(probe.check()).isEqualTo(RedisReadinessProbe.Status.CONNECTION_FAILED);
                } finally {
                    proxy.enable();
                }
                assertThat(probe.check()).isEqualTo(RedisReadinessProbe.Status.UP);
                assertThat(catchThrowableOfType(connection::ping, DataAccessException.class)).isNotNull();
            }
        }
    }

    private ConfigurableApplicationContext startApplication() {
        return new SpringApplicationBuilder(FocusBuddyApplication.class).run(
                "--spring.config.location=classpath:/application.yml",
                "--spring.profiles.active=local",
                "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--focusbuddy.database.schema=focusbuddy", "--spring.session.jdbc.cleanup-cron=-",
                "--focusbuddy.expiry.enabled=false",
                "--spring.ai.dashscope.api-key=not-configured",
                "--focusbuddy.wechat.enabled=false", "--focusbuddy.schedule.qwen-enabled=false",
                "--focusbuddy.redis.enabled=true",
                "--spring.data.redis.host=" + toxiproxy.getHost(),
                "--spring.data.redis.port=" + toxiproxy.getMappedPort(PROXY_PORT),
                "--spring.data.redis.password=" + REDIS_PASSWORD,
                "--spring.data.redis.connect-timeout=500ms", "--spring.data.redis.timeout=1s");
    }

    private static void verifyJdbcSessionRepository(ConfigurableApplicationContext app) {
        assertThat(app.getBeansOfType(SessionRepository.class).values()).hasSize(1).allSatisfy(
                repository -> assertThat(repository).isInstanceOf(JdbcIndexedSessionRepository.class));
    }

    private static String redisCommand(String args) throws Exception {
        var response = redis.execInContainer(
                "sh", "-ec", "REDISCLI_AUTH=\"$REDIS_PASSWORD\" redis-cli --raw " + args);
        assertThat(response.getExitCode()).isZero();
        return response.getStdout().stripTrailing().replace("\r\n", "\n");
    }

    private static <T extends GenericContainer<?>> T loopback(T container) {
        container.withCreateContainerCmdModifier(command -> {
            var ports = new Ports();
            for (var exposed : command.getExposedPorts()) ports.bind(exposed, Ports.Binding.bindIp("127.0.0.1"));
            command.getHostConfig().withPortBindings(ports);
        });
        return container;
    }

    private static void verifyMappedPort(GenericContainer<?> container, int port) {
        int mappedPort = container.getMappedPort(port);
        assertThat(container.isRunning()).isTrue();
        assertThat(container.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(mappedPort).isNotIn(5432, 6379, 15432, 16379);
        assertThat(container.getContainerInfo().getNetworkSettings().getPorts().getBindings())
                .anySatisfy((exposed, bindings) -> {
                    assertThat(exposed.getPort()).isEqualTo(port);
                    assertThat(bindings).singleElement().satisfies(binding -> {
                        assertThat(binding.getHostIp()).isEqualTo("127.0.0.1");
                        assertThat(binding.getHostPortSpec()).isEqualTo(Integer.toString(mappedPort));
                    });
                });
    }

    private static String randomPassword() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static class Browser {
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        private final ObjectMapper mapper = new ObjectMapper();
        private final String baseUrl;
        private String cookie;

        Browser(ConfigurableApplicationContext app) {
            int port = ((ServletWebServerApplicationContext) app).getWebServer().getPort();
            baseUrl = "http://127.0.0.1:" + port + "/api/focusbuddy";
        }

        JsonNode json(HttpResponse<String> response) throws Exception {
            return mapper.readTree(response.body());
        }

        HttpResponse<String> read(String path) throws Exception {
            return send("GET", path, null, null);
        }

        HttpResponse<String> write(String method, String path, String body) throws Exception {
            var csrf = read("/auth/csrf");
            assertThat(csrf.statusCode()).isEqualTo(200);
            return send(method, path, body, json(csrf).path("token").asText());
        }

        private HttpResponse<String> send(String method, String path, String body, String csrf) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10))
                    .header("Idempotency-Key", UUID.randomUUID().toString());
            if (cookie != null) request.header("Cookie", cookie);
            if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
            if (body != null) request.header("Content-Type", "application/json");
            var response = client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            response.headers().firstValue("Set-Cookie").ifPresent(value -> cookie = value.split(";", 2)[0]);
            return response;
        }
    }
}
