package com.sharkat.aiagent.focusbuddy.auth;

import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;

@Component
@Profile(AuthSecurity.PROFILE)
public class AuthLimits {
    private final AuthRepository repository;

    public AuthLimits(AuthRepository repository) {
        this.repository = repository;
    }

    public void take(String scope, String subject, int max, int seconds) {
        if (ThreadLocalRandom.current().nextInt(64) == 0) {
            repository.clearExpiredLimits();
        }
        if (!repository.takeRateLimit(hash(scope + ":" + subject), max, seconds)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "操作过于频繁，请稍后重试。");
        }
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }
}
