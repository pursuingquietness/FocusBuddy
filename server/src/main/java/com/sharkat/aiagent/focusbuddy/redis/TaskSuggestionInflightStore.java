package com.sharkat.aiagent.focusbuddy.redis;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.types.Expiration;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Redis hints never grant a lease or replace an owner-scoped PostgreSQL lookup. */
public final class TaskSuggestionInflightStore {
    private static final DefaultRedisScript<Long> RENEW = script("compare-and-expire.lua");
    private static final DefaultRedisScript<Long> RELEASE = script("compare-and-delete.lua");
    private final StringRedisTemplate redis;
    private final String scope;
    private final Duration ttl;

    public TaskSuggestionInflightStore(StringRedisTemplate redis, String scope, Duration ttl) {
        if (!scope.matches("[a-z0-9][a-z0-9_-]{0,31}") || ttl.toMillis() < 1 || ttl.compareTo(Duration.ofSeconds(60)) > 0) {
            throw new IllegalArgumentException("Invalid task suggestion marker scope or TTL");
        }
        this.redis = redis;
        this.scope = scope;
        this.ttl = Duration.ofMillis(ttl.toMillis());
    }

    public UUID findHint(long userId, UUID requestId, byte[] inputDigest, boolean coalescible) {
        if (redis == null) return null;
        try {
            var values = redis.opsForValue().multiGet(keys(userId, requestId, inputDigest, coalescible));
            if (values != null) {
                for (String value : values) {
                    UUID candidate = hintedJobId(value);
                    if (candidate != null) return candidate;
                }
            }
        } catch (DataAccessException | IllegalStateException unavailable) {
            // A missing or ambiguous hint is equivalent to a cache miss.
        }
        return null;
    }

    public Marker marker(long userId, UUID requestId, byte[] inputDigest, boolean coalescible, UUID jobId, long generation) {
        return new Marker(keys(userId, requestId, inputDigest, coalescible),
                "v1|" + jobId + "|" + generation + "|" + UUID.randomUUID());
    }

    public void tryMark(Marker marker) {
        forEachKey(marker, key -> redis.execute((RedisCallback<Boolean>) connection -> connection.stringCommands()
                .set(key.getBytes(StandardCharsets.UTF_8), marker.owner().getBytes(StandardCharsets.UTF_8),
                        Expiration.milliseconds(ttl.toMillis()), SetOption.ifAbsent())));
    }

    public void renew(Marker marker) {
        forEachKey(marker, key -> redis.execute(RENEW, List.of(key), marker.owner(), Long.toString(ttl.toMillis())));
    }

    public void release(Marker marker) {
        forEachKey(marker, key -> redis.execute(RELEASE, List.of(key), marker.owner()));
    }

    private void forEachKey(Marker marker, java.util.function.Consumer<String> action) {
        if (redis == null) return;
        for (String key : marker.keys()) {
            try {
                action.accept(key);
            } catch (DataAccessException | IllegalStateException unavailable) {
                // Redis command execution may be unknown. PostgreSQL remains authoritative and the hint expires.
                return;
            }
        }
    }

    private List<String> keys(long userId, UUID requestId, byte[] inputDigest, boolean coalescible) {
        String request = "fb:ai:inflight:request:" + scope + ":" + userId + ":" + requestId;
        if (!coalescible) return List.of(request);
        return List.of(request, "fb:ai:inflight:work:" + scope + ":" + userId + ":" + HexFormat.of().formatHex(inputDigest));
    }

    private static UUID hintedJobId(String value) {
        if (value == null || value.length() > 100) return null;
        String[] fields = value.split("\\|", -1);
        if (fields.length != 4 || !"v1".equals(fields[0])) return null;
        try {
            UUID.fromString(fields[3]);
            return Long.parseLong(fields[2]) > 0 ? UUID.fromString(fields[1]) : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static DefaultRedisScript<Long> script(String name) {
        var script = new DefaultRedisScript<Long>();
        script.setLocation(new ClassPathResource("redis/focusbuddy/" + name));
        script.setResultType(Long.class);
        return script;
    }

    public record Marker(List<String> keys, String owner) {}
}
