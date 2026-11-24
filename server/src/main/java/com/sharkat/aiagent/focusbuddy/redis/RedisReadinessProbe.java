package com.sharkat.aiagent.focusbuddy.redis;

import io.lettuce.core.RedisCommandTimeoutException;
import io.netty.channel.ConnectTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RedisReadinessProbe {
    private static final Logger log = LoggerFactory.getLogger(RedisReadinessProbe.class);

    public enum Status { DISABLED, UP, CONNECTION_FAILED, CONNECTION_TIMEOUT, COMMAND_TIMEOUT, COMMAND_FAILED }

    private final ObjectProvider<RedisConnectionFactory> factories;
    private Status lastReported;

    RedisReadinessProbe(ObjectProvider<RedisConnectionFactory> factories) {
        this.factories = factories;
    }

    public Status check() {
        var factory = factories.getIfAvailable();
        if (factory == null) return Status.DISABLED;
        try (var connection = factory.getConnection()) {
            return "PONG".equals(connection.ping()) ? Status.UP : Status.COMMAND_FAILED;
        } catch (DataAccessException failure) {
            return classify(failure);
        }
    }

    static Status classify(DataAccessException failure) {
        boolean timeout = failure instanceof QueryTimeoutException;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectTimeoutException) return Status.CONNECTION_TIMEOUT;
            if (cause instanceof RedisCommandTimeoutException) timeout = true;
        }
        if (failure instanceof RedisConnectionFailureException) {
            return timeout ? Status.CONNECTION_TIMEOUT : Status.CONNECTION_FAILED;
        }
        return timeout ? Status.COMMAND_TIMEOUT : Status.COMMAND_FAILED;
    }

    @Scheduled(initialDelay = 1000, fixedDelay = 15000)
    void reportStatusChange() {
        Status status = check();
        if (status == lastReported) return;
        lastReported = status;
        if (status == Status.UP || status == Status.DISABLED) {
            log.info("redis_status={} paid_ai_upgrade_ready=false", status);
        } else {
            log.warn("redis_status={} paid_ai_upgrade_ready=false", status);
        }
    }
}
