package com.sharkat.aiagent.focusbuddy.auth;

import java.io.Serializable;
import java.security.Principal;
import java.time.Instant;

public record AuthPrincipal(long userId, long version, Method method, Instant authenticatedAt)
        implements Principal, Serializable {
    public enum Method { PASSWORD, WECHAT }

    @Override
    public String getName() {
        return Long.toString(userId);
    }
}
