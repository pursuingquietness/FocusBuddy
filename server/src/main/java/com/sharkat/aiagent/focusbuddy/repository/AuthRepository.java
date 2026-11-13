package com.sharkat.aiagent.focusbuddy.repository;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class AuthRepository {
    private final JdbcTemplate jdbc;
    private final String users;
    private final String credentials;
    private final String limits;

    public AuthRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        users = FocusBuddySql.table(schema, "app_user");
        credentials = FocusBuddySql.table(schema, "password_credential");
        limits = FocusBuddySql.table(schema, "auth_rate_limit");
    }

    public long createUser(String displayName) {
        return jdbc.queryForObject("INSERT INTO " + users + " (display_name) VALUES (?) RETURNING id",
                Long.class, displayName);
    }

    public void addCredential(long userId, String username, String hash) {
        jdbc.update("INSERT INTO " + credentials + " (user_id, username, password_hash) VALUES (?, ?, ?)",
                userId, username, hash);
    }

    public Optional<Credential> byUsername(String username) {
        return credential("c.username = ?", username);
    }

    public Optional<Credential> byUser(long userId) {
        return credential("c.user_id = ?", userId);
    }

    private Optional<Credential> credential(String condition, Object value) {
        return jdbc.query("SELECT c.user_id, c.username, c.password_hash, u.auth_version, u.status FROM "
                        + credentials + " c JOIN " + users + " u ON u.id = c.user_id WHERE " + condition,
                (row, i) -> new Credential(row.getLong(1), row.getString(2), row.getString(3), row.getLong(4),
                        "ACTIVE".equals(row.getString(5))), value).stream().findFirst();
    }

    public Optional<Long> activeVersion(long userId) {
        return jdbc.query("SELECT auth_version FROM " + users + " WHERE id = ? AND status = 'ACTIVE'",
                (row, i) -> row.getLong(1), userId).stream().findFirst();
    }

    public boolean replacePassword(long userId, String expectedHash, String hash) {
        return jdbc.update("UPDATE " + credentials + " SET password_hash = ? WHERE user_id = ? AND password_hash = ?",
                hash, userId, expectedHash) == 1;
    }

    public long advanceVersion(long userId) {
        return jdbc.queryForObject("UPDATE " + users + " SET auth_version = auth_version + 1"
                + " WHERE id = ? RETURNING auth_version", Long.class, userId);
    }

    public boolean takeRateLimit(String key, int limit, int seconds) {
        return !jdbc.query("""
                INSERT INTO %s AS bucket (bucket, hits, expires_at)
                VALUES (?, 1, statement_timestamp() + make_interval(secs => ?))
                ON CONFLICT (bucket) DO UPDATE
                SET hits = CASE WHEN bucket.expires_at <= statement_timestamp() THEN 1 ELSE bucket.hits + 1 END,
                    expires_at = CASE WHEN bucket.expires_at <= statement_timestamp()
                                      THEN EXCLUDED.expires_at ELSE bucket.expires_at END
                WHERE bucket.expires_at <= statement_timestamp() OR bucket.hits < ?
                RETURNING hits
                """.formatted(limits), (row, i) -> row.getInt(1), key, seconds, limit).isEmpty();
    }

    public void clearExpiredLimits() {
        jdbc.update("DELETE FROM " + limits + " WHERE expires_at <= statement_timestamp()");
    }

    public record Credential(long userId, String username, String passwordHash, long version, boolean active) { }
}
