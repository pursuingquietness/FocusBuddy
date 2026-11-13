package com.sharkat.aiagent.focusbuddy.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Component
@Profile(AuthSecurity.PROFILE)
public class AuthSession {
    private final HttpSessionSecurityContextRepository contexts;

    public AuthSession(HttpSessionSecurityContextRepository contexts) {
        this.contexts = contexts;
    }

    public void establish(AuthPrincipal principal, HttpServletRequest request, HttpServletResponse response) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of());
        // An in-flight JDBC session write can restore the old ID of a row rotated in place.
        // Delete the old row (including its CSRF token) and save authentication in a new session.
        var previous = request.getSession(false);
        if (previous != null) previous.invalidate();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
    }

    public static AuthPrincipal principal() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal
                ? principal : null;
    }

    public static AuthPrincipal requirePrincipal() {
        var principal = principal();
        if (principal == null) throw unauthorized();
        return principal;
    }

    public static void requireAnonymous() {
        if (principal() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先退出当前账户。");
        }
    }

    static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录。");
    }
}
