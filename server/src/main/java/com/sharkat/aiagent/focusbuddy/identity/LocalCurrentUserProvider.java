package com.sharkat.aiagent.focusbuddy.identity;

import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.function.Supplier;

public final class LocalCurrentUserProvider implements CurrentUserProvider {
    private final AppUserRepository users;
    private final long userId;
    private final Supplier<HttpServletRequest> requests;

    public LocalCurrentUserProvider(AppUserRepository users, long userId,
            Supplier<HttpServletRequest> requests) {
        if (userId <= 0) {
            throw new IllegalArgumentException("A positive development user ID is required");
        }
        this.users = users;
        this.userId = userId;
        this.requests = requests;
    }

    @Override
    public AppUser currentUser() {
        HttpServletRequest request = requests.get();
        if (request == null || !isLoopback(request.getRemoteAddr())
                || !"127.0.0.1".equals(request.getLocalAddr())
                || request.getHeader("Forwarded") != null
                || request.getHeader("X-Forwarded-For") != null
                || request.getHeader("X-Real-IP") != null) {
            throw forbidden();
        }
        // Do not cache ACTIVE: disabling or deleting the user must affect the next request.
        return users.findById(userId).filter(user -> user.status() == UserStatus.ACTIVE)
                .orElseThrow(LocalCurrentUserProvider::forbidden);
    }

    private static boolean isLoopback(String address) {
        return "127.0.0.1".equals(address) || "::1".equals(address)
                || "0:0:0:0:0:0:0:1".equals(address);
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Local development identity is unavailable");
    }
}
