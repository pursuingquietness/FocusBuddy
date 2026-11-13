package com.sharkat.aiagent.focusbuddy.auth;

import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import com.sharkat.aiagent.focusbuddy.repository.WeChatRepository;
import com.sharkat.aiagent.focusbuddy.repository.WeChatRepository.Ticket;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
@Profile(AuthSecurity.PROFILE)
public class WeChatTickets {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32}");

    private final WeChatGateway wechat;
    private final WeChatRepository repository;
    private final AppUserRepository users;
    private final AuthRepository accounts;
    private final AuthLimits limits;
    private final TransactionTemplate transactions;

    public WeChatTickets(WeChatGateway wechat, WeChatRepository repository, AppUserRepository users,
            AuthRepository accounts, AuthLimits limits, PlatformTransactionManager manager) {
        this.wechat = wechat;
        this.repository = repository;
        this.users = users;
        this.accounts = accounts;
        this.limits = limits;
        this.transactions = new TransactionTemplate(manager);
    }

    public Created create(String sessionId, String remoteAddress, AuthPrincipal target) {
        requireEnabled();
        String browser = browserHash(sessionId);
        limits.take("wechat-create-ip", remoteAddress, 60, 300);
        limits.take("wechat-create-browser", browser, 6, 300);
        String scene = randomToken();
        var image = wechat.qrCode(scene);
        repository.cleanup();
        var ticket = transactions.execute(transaction -> {
            repository.lock("wechat-browser:" + browser);
            return repository.create(scene, wechat.appId(), browser, target == null ? null : target.userId(),
                    target == null ? null : target.version());
        });
        return new Created(scene, confirmationCode(scene), ticket.expiresAt(),
                "data:" + image.contentType() + ";base64," + Base64.getEncoder().encodeToString(image.bytes()));
    }

    public Scanned scan(String scene, String code, String remoteAddress) {
        requireEnabled();
        validateToken(scene);
        if (code == null || code.length() > 256 || code.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信登录凭证无效。");
        }
        limits.take("wechat-scan-ip", remoteAddress, 60, 300);
        var ticket = repository.waiting(scene, wechat.appId()).orElseThrow(WeChatTickets::unavailableTicket);
        limits.take("wechat-scan-ticket", scene, 8, 300);
        // Reserve before calling WeChat. A timeout can happen after WeChat has already used the code.
        if (!repository.takeCode(AuthLimits.hash(wechat.appId() + ":" + code))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "微信登录凭证已使用，请重新验证。");
        }
        String openId = wechat.openId(code);
        String proof = randomToken();
        if (!repository.markScanned(scene, openId, AuthLimits.hash(proof))) throw unavailableTicket();
        return new Scanned(proof, confirmationCode(scene), ticket.expiresAt(),
                ticket.targetUserId() == null ? "LOGIN" : "BIND");
    }

    public void decide(String scene, String proof, Boolean approve, String remoteAddress) {
        requireEnabled();
        validateToken(scene);
        validateToken(proof);
        if (approve == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择确认或取消。");
        limits.take("wechat-decision-ip", remoteAddress, 120, 300);
        if (!repository.decide(scene, wechat.appId(), AuthLimits.hash(proof), approve)) throw unavailableTicket();
    }

    public State status(String scene, String sessionId, AuthPrincipal principal) {
        String browser = browserHash(sessionId);
        var ticket = ownedTicket(scene, browser, principal, false);
        if (!repository.poll(scene, browser)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "查询过于频繁，请稍后重试。");
        }
        return new State(ticket.appId().equals(wechat.appId()) ? ticket.publicState() : "EXPIRED");
    }

    @Transactional
    public void cancel(String scene, String sessionId, AuthPrincipal principal) {
        var ticket = ownedTicket(scene, browserHash(sessionId), principal, true);
        repository.cancel(ticket.scene());
    }

    @Transactional
    public Consumed consume(String scene, String sessionId, AuthPrincipal principal) {
        requireEnabled();
        var ticket = ownedTicket(scene, browserHash(sessionId), principal, true);
        if (!"APPROVED".equals(ticket.publicState()) || !ticket.appId().equals(wechat.appId())) {
            throw unavailableTicket();
        }

        String appId = wechat.appId();
        // Lock even before the binding exists, so simultaneous first logins cannot create two users.
        repository.lock("wechat-identity:" + appId + ":" + ticket.openId());
        Long bound = repository.findUser(appId, ticket.openId()).orElse(null);
        if (ticket.targetUserId() != null) {
            long target = ticket.targetUserId();
            users.findActiveByIdForNoKeyUpdate(target).orElseThrow(AuthSession::unauthorized);
            if (accounts.activeVersion(target).orElseThrow(AuthSession::unauthorized) != principal.version()) {
                throw AuthSession.unauthorized();
            }
            boolean linked = bound == null ? repository.bind(appId, ticket.openId(), target) : bound == target;
            return finish(scene, linked ? "CONSUMED" : "CONFLICT", null);
        }

        long userId = bound == null ? accounts.createUser("微信用户") : bound;
        long version = accounts.activeVersion(userId).orElseThrow(AuthSession::unauthorized);
        if (bound == null && !repository.bind(appId, ticket.openId(), userId)) {
            throw unavailableTicket();
        }
        return finish(scene, "CONSUMED", new AuthPrincipal(userId, version, AuthPrincipal.Method.WECHAT, Instant.now()));
    }

    private Consumed finish(String scene, String state, AuthPrincipal principal) {
        // Recheck expiry after waiting on identity/account locks. Failure rolls back any account changes.
        if (!repository.finish(scene, state)) throw unavailableTicket();
        return new Consumed(state, principal);
    }

    private Ticket ownedTicket(String scene, String browser, AuthPrincipal principal, boolean lock) {
        validateToken(scene);
        var ticket = repository.byBrowser(scene, browser, lock).orElseThrow(WeChatTickets::notFound);
        if (ticket.targetUserId() == null) {
            if (principal != null) throw notFound();
        } else if (principal == null || ticket.targetUserId() != principal.userId()
                || ticket.targetVersion() != principal.version()) {
            throw notFound();
        }
        return ticket;
    }

    private void requireEnabled() {
        if (!wechat.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信扫码暂未开放。");
        }
    }

    private static String randomToken() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String browserHash(String sessionId) {
        if (sessionId == null) throw notFound();
        return AuthLimits.hash("browser:" + sessionId);
    }

    private static String confirmationCode(String scene) {
        return AuthLimits.hash("display:" + scene).substring(0, 6).toUpperCase(Locale.ROOT);
    }

    private static void validateToken(String value) {
        if (value == null || !TOKEN.matcher(value).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "扫码参数无效。");
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到当前浏览器的扫码请求。");
    }

    private static ResponseStatusException unavailableTicket() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "扫码请求未确认、已使用或已失效。");
    }

    public record Created(String scene, String confirmationCode, OffsetDateTime expiresAt, String image) {
        @Override public String toString() { return "Created[redacted]"; }
    }

    public record Scanned(String proof, String confirmationCode, OffsetDateTime expiresAt, String purpose) {
        @Override public String toString() { return "Scanned[redacted]"; }
    }
    public record State(String state) { }
    public record Consumed(String state, AuthPrincipal principal) { }
}
