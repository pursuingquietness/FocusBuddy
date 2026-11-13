package com.sharkat.aiagent.focusbuddy.auth;

import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
@Profile(AuthSecurity.PROFILE)
public class PasswordAccounts {
    private static final Pattern USERNAME = Pattern.compile("[a-zA-Z0-9_]{3,32}");
    private final AuthRepository repository;
    private final AppUserRepository users;
    private final PasswordEncoder encoder;
    private final String dummyHash;

    public PasswordAccounts(AuthRepository repository, AppUserRepository users, PasswordEncoder encoder) {
        this.repository = repository;
        this.users = users;
        this.encoder = encoder;
        dummyHash = encoder.encode("invalid-credential-placeholder");
    }

    @Transactional
    public AuthPrincipal register(String name, String password) {
        String username = username(name);
        checkNewPassword(password);
        String hash = encoder.encode(password);
        try {
            long userId = repository.createUser(username);
            repository.addCredential(userId, username, hash);
            return principal(userId, 0);
        } catch (DuplicateKeyException failure) {
            throw usernameUnavailable();
        }
    }

    public AuthPrincipal login(String name, String password) {
        var credential = repository.byUsername(username(name)).orElse(null);
        String hash = credential == null ? dummyHash : credential.passwordHash();
        boolean matches = acceptableLength(password) && encoder.matches(password, hash);
        if (!matches || credential == null || !credential.active()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误。");
        }
        return principal(credential.userId(), credential.version());
    }

    public AuthRepository.Credential requirePassword(AuthPrincipal principal, String password) {
        var credential = repository.byUser(principal.userId()).orElse(null);
        if (credential == null || !credential.active() || credential.version() != principal.version()
                || !acceptableLength(password) || !encoder.matches(password, credential.passwordHash())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前密码验证失败。");
        }
        return credential;
    }

    @Transactional
    public AuthPrincipal changePassword(AuthPrincipal principal, String current, String next) {
        checkNewPassword(next);
        var credential = requirePassword(principal, current);
        String hash = encoder.encode(next);
        users.findActiveByIdForNoKeyUpdate(principal.userId()).orElseThrow(AuthSession::unauthorized);
        if (!repository.replacePassword(principal.userId(), credential.passwordHash(), hash)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "密码已变更，请重新登录。");
        }
        return principal(principal.userId(), repository.advanceVersion(principal.userId()));
    }

    @Transactional
    public AuthPrincipal addPassword(AuthPrincipal principal, String name, String password) {
        if (principal.method() != AuthPrincipal.Method.WECHAT
                || principal.authenticatedAt().isBefore(Instant.now().minusSeconds(300))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请重新通过微信登录后添加密码。");
        }
        String username = username(name);
        checkNewPassword(password);
        String hash = encoder.encode(password);
        users.findActiveByIdForNoKeyUpdate(principal.userId()).orElseThrow(AuthSession::unauthorized);
        if (repository.activeVersion(principal.userId()).orElseThrow(AuthSession::unauthorized) != principal.version()) {
            throw AuthSession.unauthorized();
        }
        try {
            repository.addCredential(principal.userId(), username, hash);
            return principal(principal.userId(), repository.advanceVersion(principal.userId()));
        } catch (DuplicateKeyException failure) {
            throw usernameUnavailable();
        }
    }

    public static String username(String name) {
        if (name == null || !USERNAME.matcher(name).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用户名须为 3–32 位字母、数字或下划线。");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    static void checkNewPassword(String password) {
        if (!acceptableLength(password) || password.codePointCount(0, password.length()) < 8 || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "密码至少 8 个字符，UTF-8 编码最多 72 字节。");
        }
    }

    private static boolean acceptableLength(String password) {
        return password != null && password.length() <= 72
                && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private static AuthPrincipal principal(long userId, long version) {
        return new AuthPrincipal(userId, version, AuthPrincipal.Method.PASSWORD, Instant.now());
    }

    private static ResponseStatusException usernameUnavailable() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "用户名不可用，或该账户已设置密码。");
    }
}
