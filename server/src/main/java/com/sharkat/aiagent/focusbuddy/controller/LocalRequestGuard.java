package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.auth.AuthSession;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.Collections;

/** Guard browser origins as well as Host, including requests with no Origin after DNS rebinding. */
final class LocalRequestGuard {
    private LocalRequestGuard() { }

    static void requireLocalHostAndOrigin(HttpServletRequest request) {
        // Formal sessions are authenticated and CSRF-protected by the FocusBuddy filter chain.
        if (AuthSession.principal() != null) return;
        if (!"127.0.0.1".equals(request.getServerName()) && !"localhost".equalsIgnoreCase(request.getServerName())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        var origins = Collections.list(request.getHeaders("Origin"));
        if (origins.isEmpty()) return;
        if (origins.size() == 1) {
            try {
                var origin = URI.create(origins.getFirst());
                if (("http".equalsIgnoreCase(origin.getScheme()) || "https".equalsIgnoreCase(origin.getScheme()))
                        && ("127.0.0.1".equals(origin.getHost()) || "localhost".equalsIgnoreCase(origin.getHost()))
                        && origin.getUserInfo() == null && origin.getRawQuery() == null && origin.getRawFragment() == null
                        && (origin.getRawPath() == null || origin.getRawPath().isEmpty())) return;
            } catch (IllegalArgumentException ignored) {
                // Invalid origins receive the same denial as foreign origins.
            }
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
}
