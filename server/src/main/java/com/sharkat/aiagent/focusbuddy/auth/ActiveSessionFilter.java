package com.sharkat.aiagent.focusbuddy.auth;

import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

final class ActiveSessionFilter extends OncePerRequestFilter {
    private final AuthRepository repository;

    ActiveSessionFilter(AuthRepository repository) {
        this.repository = repository;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            boolean valid;
            try {
                valid = repository.activeVersion(principal.userId())
                        .filter(version -> version == principal.version()).isPresent();
            } catch (DataAccessException failure) {
                response.sendError(503);
                return;
            }
            if (!valid) {
                var session = request.getSession(false);
                if (session != null) session.invalidate();
                SecurityContextHolder.clearContext();
                response.sendError(401);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
