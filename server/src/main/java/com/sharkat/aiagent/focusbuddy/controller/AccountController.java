package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.auth.AuthLimits;
import com.sharkat.aiagent.focusbuddy.auth.AuthSecurity;
import com.sharkat.aiagent.focusbuddy.auth.AuthSession;
import com.sharkat.aiagent.focusbuddy.auth.PasswordAccounts;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import com.sharkat.aiagent.focusbuddy.repository.WeChatRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(AuthSecurity.PROFILE)
public class AccountController {
    private final CurrentUserProvider currentUser;
    private final PasswordAccounts accounts;
    private final AuthRepository repository;
    private final AuthLimits limits;
    private final AuthSession sessions;
    private final WeChatRepository wechat;

    public AccountController(CurrentUserProvider currentUser, PasswordAccounts accounts, AuthRepository repository,
            AuthLimits limits, AuthSession sessions, WeChatRepository wechat) {
        this.currentUser = currentUser;
        this.accounts = accounts;
        this.repository = repository;
        this.limits = limits;
        this.sessions = sessions;
        this.wechat = wechat;
    }

    @GetMapping(AuthSecurity.API + "/csrf")
    public CsrfResponse csrf(CsrfToken token, HttpServletRequest request) {
        if (request.getSession(false) == null) {
            limits.take("csrf-session-ip", request.getRemoteAddr(), 120, 300);
        }
        return new CsrfResponse(token.getHeaderName(), token.getToken());
    }

    @GetMapping("/focusbuddy/me")
    public Account me() {
        var user = currentUser.currentUser();
        var credential = repository.byUser(user.id());
        return new Account(user.id(), user.displayName(), "AUTHENTICATED",
                credential.map(AuthRepository.Credential::username).orElse(null), credential.isPresent(),
                wechat.hasBinding(user.id()));
    }

    @PostMapping(AuthSecurity.API + "/register")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void register(@RequestBody PasswordRequest body, HttpServletRequest request, HttpServletResponse response) {
        AuthSession.requireAnonymous();
        limits.take("register", request.getRemoteAddr(), 10, 900);
        sessions.establish(accounts.register(body.username(), body.password()), request, response);
    }

    @PostMapping(AuthSecurity.API + "/login")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void login(@RequestBody PasswordRequest body, HttpServletRequest request, HttpServletResponse response) {
        AuthSession.requireAnonymous();
        limits.take("login-ip", request.getRemoteAddr(), 60, 900);
        limits.take("login-user", PasswordAccounts.username(body.username()), 12, 900);
        sessions.establish(accounts.login(body.username(), body.password()), request, response);
    }

    @PutMapping(AuthSecurity.API + "/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(@RequestBody ChangePasswordRequest body, HttpServletRequest request,
            HttpServletResponse response) {
        var principal = AuthSession.requirePrincipal();
        limits.take("change-password", principal.getName(), 8, 900);
        sessions.establish(accounts.changePassword(principal, body.currentPassword(), body.newPassword()),
                request, response);
    }

    @PostMapping(AuthSecurity.API + "/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void addPassword(@RequestBody PasswordRequest body, HttpServletRequest request, HttpServletResponse response) {
        var principal = AuthSession.requirePrincipal();
        limits.take("add-password", principal.getName(), 8, 900);
        sessions.establish(accounts.addPassword(principal, body.username(), body.password()), request, response);
    }

    public record CsrfResponse(String headerName, String token) {
        @Override public String toString() { return "CsrfResponse[redacted]"; }
    }

    public record PasswordRequest(String username, String password) {
        @Override public String toString() { return "PasswordRequest[redacted]"; }
    }

    public record ChangePasswordRequest(String currentPassword, String newPassword) {
        @Override public String toString() { return "ChangePasswordRequest[redacted]"; }
    }
    public record Account(long id, String displayName, String identityMode, String username,
            boolean passwordEnabled, boolean wechatBound) { }
}
