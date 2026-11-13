package com.sharkat.aiagent.focusbuddy.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@Profile(AuthSecurity.PROFILE)
final class WeChatHttpGateway implements WeChatGateway {
    private static final String HOST = "https://api.weixin.qq.com";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final boolean enabled;
    private final String appId;
    private final String secret;
    private final String environment;
    private CachedToken token;

    WeChatHttpGateway(ObjectMapper json, @Value("${focusbuddy.wechat.enabled:false}") boolean enabled,
            @Value("${focusbuddy.wechat.app-id:}") String appId, @Value("${focusbuddy.wechat.app-secret:}") String secret,
            @Value("${focusbuddy.wechat.environment:release}") String environment) {
        if (enabled && (!appId.matches("wx[a-zA-Z0-9]{16}") || secret.isBlank()
                || !Set.of("release", "trial", "develop").contains(environment))) {
            throw new IllegalArgumentException("WeChat requires a valid AppID, AppSecret and environment");
        }
        this.json = json;
        this.enabled = enabled;
        this.appId = appId;
        this.secret = secret;
        this.environment = environment;
    }

    @Override public boolean enabled() { return enabled; }
    @Override public String appId() { return appId; }

    @Override
    public String openId(String code) {
        JsonNode payload = read(exchange(request("/sns/jscode2session?appid=" + encode(appId)
                + "&secret=" + encode(secret) + "&js_code=" + encode(code) + "&grant_type=authorization_code").GET().build()));
        int error = errorCode(payload);
        if (error == 40029 || error == 40163) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信登录凭证已失效，请重新验证。");
        }
        String openId = payload.path("openid").textValue();
        if (error != 0 || openId == null || !openId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw WeChatGateway.unavailable();
        }
        return openId;
    }

    @Override
    public Image qrCode(String scene) {
        String accessToken = accessToken();
        byte[] bytes = exchange(post("/wxa/getwxacodeunlimit?access_token=" + encode(accessToken),
                Map.of("scene", scene, "page", "pages/confirm/index", "width", 300,
                        "check_path", environment.equals("release"), "env_version", environment)));
        if (bytes.length >= 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8 && bytes[2] == (byte) 0xff) {
            return new Image("image/jpeg", bytes);
        }
        if (bytes.length >= 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return new Image("image/png", bytes);
        }
        int error = errorCode(read(bytes));
        if (error == 40001 || error == 40014 || error == 42001) invalidateToken(accessToken);
        throw WeChatGateway.unavailable();
    }

    private synchronized String accessToken() {
        if (token != null && token.refreshAt().isAfter(Instant.now())) return token.value();
        var body = read(exchange(post("/cgi-bin/stable_token",
                Map.of("appid", appId, "secret", secret, "grant_type", "client_credential"))));
        String value = body.path("access_token").textValue();
        int seconds = body.path("expires_in").asInt();
        if (errorCode(body) != 0 || value == null || value.isBlank() || value.length() > 4096 || seconds <= 0) {
            throw WeChatGateway.unavailable();
        }
        token = new CachedToken(value, Instant.now().plusSeconds(Math.max(1, Math.min(seconds, 7200) - 60)));
        return value;
    }

    private synchronized void invalidateToken(String used) {
        if (token != null && token.value().equals(used)) token = null;
    }

    private HttpRequest post(String path, Map<String, ?> data) {
        try {
            return request(path).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(data))).build();
        } catch (IOException failure) {
            throw WeChatGateway.unavailable();
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(HOST + path)).timeout(TIMEOUT);
    }

    private byte[] exchange(HttpRequest request) {
        var body = new ByteArrayOutputStream();
        var operation = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk ->
                chunk.ifPresent(bytes -> {
                    if (bytes.length > MAX_RESPONSE_BYTES - body.size()) throw WeChatGateway.unavailable();
                    body.writeBytes(bytes);
                })));
        try {
            var response = operation.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                throw WeChatGateway.unavailable();
            }
            return body.toByteArray();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw WeChatGateway.unavailable();
        } catch (ExecutionException | TimeoutException failure) {
            // Never propagate transport errors that can contain credentials in the request URI.
            throw WeChatGateway.unavailable();
        } finally {
            if (!operation.isDone()) operation.cancel(true);
        }
    }

    private JsonNode read(byte[] body) {
        try {
            JsonNode payload = json.readTree(body);
            if (payload != null && payload.isObject()) return payload;
        } catch (IOException ignored) {
            // An invalid upstream body is reported without echoing its contents.
        }
        throw WeChatGateway.unavailable();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static int errorCode(JsonNode body) {
        JsonNode value = body.get("errcode");
        if (value == null) return 0;
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw WeChatGateway.unavailable();
        return value.intValue();
    }

    private record CachedToken(String value, Instant refreshAt) { }
}
