package com.sharkat.aiagent.focusbuddy.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import com.sharkat.aiagent.focusbuddy.repository.WeChatRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@ActiveProfiles({"prod", "local", "focusbuddy-dev"})
class ReleaseSecurityTest extends ReleaseSecurityHttpTest {
    @MockitoBean AuthRepository auth;
    @MockitoBean AuthLimits limits;
    @MockitoBean PasswordAccounts accounts;
    @MockitoBean AppUserRepository users;
    @MockitoBean WeChatRepository wechat;
    @MockitoBean FocusBuddyAgent agent;

    @Test
    void sameOriginCanUseHealthAndCsrfWithoutCorsHeaders() throws Exception {
        var health = send(request("/health").header("Origin", origin()).GET());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).isEqualTo("ok");
        assertNoCors(health);
        var csrf = send(request("/focusbuddy/auth/csrf").header("Origin", origin()).GET());
        assertThat(csrf.statusCode()).isEqualTo(200);
        assertThat(json.readTree(csrf.body()).get("token").asText()).isNotBlank();
        assertNoCors(csrf);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://outside.invalid", "null", "http://127.0.0.1:3000"})
    void prodRejectsCrossOriginRequestsAndPreflights(String origin) throws Exception {
        for (String path : List.of("/health", "/focusbuddy/auth/csrf")) {
            var response = send(request(path).header("Origin", origin).GET());
            assertThat(response.statusCode()).isEqualTo(403);
            assertNoCors(response);
        }
        var preflight = preflight(origin);
        assertThat(preflight.statusCode()).isEqualTo(403);
        assertNoCors(preflight);
    }

    @ParameterizedTest
    @ValueSource(strings = {"register", "login"})
    void sameOriginAuthAndSessionWorkWithCsrfAndSecureCookie(String operation) throws Exception {
        var principal = new AuthPrincipal(42, 1, AuthPrincipal.Method.PASSWORD, Instant.now());
        when(accounts.register("release_fixture", "test-input")).thenReturn(principal);
        when(accounts.login("release_fixture", "test-input")).thenReturn(principal);
        when(auth.activeVersion(42)).thenReturn(Optional.of(1L));
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Release Fixture", UserStatus.ACTIVE)));
        doAnswer(call -> {
            FocusBuddyAgent.StreamEvents events = call.getArgument(1);
            events.delta("release fixture");
            events.done(new FocusBuddyAgent.Reply("release fixture", List.of(), UUID.randomUUID(),
                    List.of(), FocusBuddyAgent.EvidenceStatus.GENERAL_ADVICE, List.of()));
            return null;
        }).when(agent).chatStream(any(), any());

        String path = "/focusbuddy/auth/" + operation;
        String body = """
                {"username":"release_fixture","password":"test-input"}
                """;
        assertThat(send(post(path, body)).statusCode()).isEqualTo(403);
        var anonymousCsrf = csrf(null);
        var authenticated = send(post(path, body).header("Cookie", anonymousCsrf.cookie())
                .header(anonymousCsrf.header(), anonymousCsrf.token()));
        assertThat(authenticated.statusCode()).isEqualTo(204);
        assertNoCors(authenticated);
        String setCookie = authenticated.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(setCookie).startsWith("FOCUSBUDDY_SESSION=")
                .contains("Secure", "HttpOnly", "SameSite=Lax", "Path=/api");
        String session = setCookie.split(";", 2)[0];
        assertThat(session).isNotEqualTo(anonymousCsrf.cookie());

        var me = send(request("/focusbuddy/me").header("Origin", origin()).header("Cookie", session).GET());
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json.readTree(me.body()).get("identityMode").asText()).isEqualTo("AUTHENTICATED");
        assertNoCors(me);
        var rejected = send(request("/focusbuddy/me").header("Origin", "https://outside.invalid")
                .header("Cookie", session).GET());
        assertThat(rejected.statusCode()).isEqualTo(403);
        assertThat(rejected.body()).doesNotContain("Release Fixture");
        assertNoCors(rejected);

        var streamCsrf = csrf(session);
        var stream = send(post("/focusbuddy/chat/stream", "{\"message\":\"fixture\"}")
                .header("Cookie", session).header(streamCsrf.header(), streamCsrf.token())
                .header("Accept", "text/event-stream"));
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
        assertThat(stream.body()).containsSubsequence("event: delta", "release fixture", "event: done");
        assertNoCors(stream);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/doc.html", "/swagger-ui.html", "/swagger-ui/index.html", "/webjars/swagger-ui/index.html",
            "/v3/api-docs", "/v3/api-docs/default", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config",
            "/actuator/env", "/error", "/unknown"})
    void anonymousNonBusinessRoutesAreDeniedWithSafeErrors(String path) throws Exception {
        var response = send(request(path).GET());
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(json.readTree(response.body()).get("status").asInt()).isEqualTo(403);
        assertThat(response.body()).doesNotContain("trace", "exception", "ControllerAdviceBean", "org.springdoc");
    }

    @Test
    void anonymousBusinessRequestStillReturnsUnauthorized() throws Exception {
        var response = send(request("/focusbuddy/me").GET());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(json.readTree(response.body()).get("status").asInt()).isEqualTo(401);
    }

    private HttpRequest.Builder post(String path, String body) {
        return request(path).header("Origin", origin()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private Csrf csrf(String session) throws Exception {
        var request = request("/focusbuddy/auth/csrf");
        if (session != null) {
            request.header("Cookie", session);
        }
        var response = send(request.GET());
        assertThat(response.statusCode()).isEqualTo(200);
        var payload = json.readTree(response.body());
        String cookie = session == null
                ? response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0] : session;
        return new Csrf(cookie, payload.get("headerName").asText(), payload.get("token").asText());
    }

    private record Csrf(String cookie, String header, String token) { }
}

@ActiveProfiles("local")
class LocalCorsTest extends ReleaseSecurityHttpTest {
    @MockitoBean AuthLimits limits;

    @Test
    void localTaskPreflightAllowsTheConfirmationAndIdempotencyHeaders() throws Exception {
        String origin = "http://127.0.0.1:3000";
        var response = send(request("/focusbuddy/tasks").header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Content-Type, X-CSRF-TOKEN, Idempotency-Key, FocusBuddy-Task-Confirmation")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Access-Control-Allow-Headers"))
                .hasValueSatisfying(headers -> assertThat(headers).containsIgnoringCase("FocusBuddy-Task-Confirmation")
                        .containsIgnoringCase("Idempotency-Key"));
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains(origin);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/focusbuddy/chat/stream", "/focusbuddy/tasks/70/feedback"})
    void localPreflightAllowsIdempotencyHeader(String path) throws Exception {
        String origin = "http://127.0.0.1:3000";
        var response = send(request(path).header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Content-Type, X-CSRF-TOKEN, Idempotency-Key")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Access-Control-Allow-Headers"))
                .hasValueSatisfying(headers -> assertThat(headers).containsIgnoringCase("Idempotency-Key"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:3000", "http://localhost:3000"})
    void localViteOriginsCanUseCredentialedPreflightAndCsrf(String origin) throws Exception {
        var preflight = preflight(origin);
        assertThat(preflight.statusCode()).isEqualTo(200);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin")).contains(origin);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Credentials")).contains("true");
        var csrf = send(request("/focusbuddy/auth/csrf").header("Origin", origin).GET());
        assertThat(csrf.statusCode()).isEqualTo(200);
        assertThat(csrf.headers().firstValue("Access-Control-Allow-Origin")).contains(origin);
        assertThat(csrf.headers().firstValue("Access-Control-Allow-Credentials")).contains("true");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://outside.invalid", "null", "http://localhost:3001"})
    void localDoesNotAuthorizeOtherOrigins(String origin) throws Exception {
        var response = preflight(origin);
        assertThat(response.statusCode()).isEqualTo(403);
        assertNoCors(response);
    }
}

@ActiveProfiles({"local", "focusbuddy-dev"})
class LocalIdentitySecurityTest extends ReleaseSecurityHttpTest {
    @MockitoBean AppUserRepository users;

    @Test
    void isolatedDevelopmentIdentityStillWorksWithoutAuthenticationRoutes() throws Exception {
        when(users.findById(42)).thenReturn(Optional.of(new AppUser(42, "Local Fixture", UserStatus.ACTIVE)));
        var me = send(request("/focusbuddy/me").header("Origin", "http://127.0.0.1:3000").GET());
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json.readTree(me.body()).get("identityMode").asText()).isEqualTo("LOCAL_DEVELOPMENT");
        assertThat(send(request("/focusbuddy/auth/csrf").GET()).statusCode()).isEqualTo(404);
        assertThat(send(request("/doc.html").GET()).statusCode()).isEqualTo(403);
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.config.location=classpath:/application.yml",
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/unused",
        "spring.datasource.username=fixture",
        "spring.datasource.password=fixture",
        "spring.ai.dashscope.api-key=not-configured",
        "focusbuddy.dev.user-id=42",
        "focusbuddy.expiry.enabled=false"
})
abstract class ReleaseSecurityHttpTest {
    @LocalServerPort int port;
    @TestBean(name = "sessionRepository", methodName = "inMemorySessions", enforceOverride = true)
    SessionRepository<?> sessions;

    final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    static SessionRepository<MapSession> inMemorySessions() {
        return new MapSessionRepository(new ConcurrentHashMap<>());
    }

    String origin() {
        return "http://127.0.0.1:" + port;
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(origin() + "/api" + path))
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json");
    }

    HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> preflight(String origin) throws Exception {
        return send(request("/focusbuddy/auth/login").header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type,x-csrf-token")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
    }

    void assertNoCors(HttpResponse<?> response) {
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertThat(response.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
    }
}
