package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/** Callers must supply the trusted user ID from the service identity boundary. */
@Repository
public class UserPreferenceRepository {
    private final JdbcTemplate jdbc;
    private final String table;

    public UserPreferenceRepository(JdbcTemplate jdbc,
            @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        table = FocusBuddySql.table(schema, "user_preference");
    }

    /** Atomically insert or edit an explicit preference; concurrent edits use last-write-wins. */
    public UserPreference save(long userId, String key, String value) {
        return jdbc.queryForObject("INSERT INTO " + table
                        + " (user_id,pref_key,pref_value,source) VALUES (?,?,?,'USER')"
                        + " ON CONFLICT (user_id,pref_key) DO UPDATE SET pref_value=EXCLUDED.pref_value,"
                        + " source='USER', updated_at=clock_timestamp() RETURNING *",
                UserPreferenceRepository::map, userId, key, value);
    }

    public Optional<UserPreference> findByKey(long userId, String key) {
        return jdbc.query("SELECT * FROM " + table + " WHERE user_id=? AND pref_key=?",
                UserPreferenceRepository::map, userId, key).stream().findFirst();
    }

    public List<UserPreference> findAllByUserId(long userId) {
        return jdbc.query("SELECT * FROM " + table + " WHERE user_id=? ORDER BY pref_key",
                UserPreferenceRepository::map, userId);
    }

    public int deleteByKey(long userId, String key) {
        return jdbc.update("DELETE FROM " + table + " WHERE user_id=? AND pref_key=?", userId, key);
    }

    public int deleteAllByUserId(long userId) {
        return jdbc.update("DELETE FROM " + table + " WHERE user_id=?", userId);
    }

    private static UserPreference map(ResultSet row, int index) throws SQLException {
        return new UserPreference(row.getLong("id"), row.getLong("user_id"), row.getString("pref_key"),
                row.getString("pref_value"), row.getString("source"), row.getObject("updated_at", OffsetDateTime.class));
    }
}
