package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.sql.ResultSet;
import java.sql.SQLException;

@Repository
public class AppUserRepository {
    private final JdbcTemplate jdbc;
    private final String table;

    public AppUserRepository(JdbcTemplate jdbc,
            @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        this.table = FocusBuddySql.table(schema, "app_user");
    }

    public Optional<AppUser> findById(long id) {
        return jdbc.query("SELECT id, display_name, status FROM " + table + " WHERE id = ?",
                AppUserRepository::map, id).stream().findFirst();
    }

    /** Keep disable/delete operations from racing a business write within its transaction. */
    public Optional<AppUser> findActiveByIdForShare(long id) {
        return jdbc.query("SELECT id, display_name, status FROM " + table + " WHERE id=? AND status='ACTIVE' FOR SHARE",
                AppUserRepository::map, id).stream().findFirst();
    }

    /** Serialize timer writes for one user before checking startup idempotency. */
    public Optional<AppUser> findActiveByIdForNoKeyUpdate(long id) {
        return jdbc.query("SELECT id, display_name, status FROM " + table
                        + " WHERE id=? AND status='ACTIVE' FOR NO KEY UPDATE",
                AppUserRepository::map, id).stream().findFirst();
    }

    public long taskOrderVersion(long id) {
        return jdbc.queryForObject("SELECT task_order_version FROM " + table + " WHERE id=?", Long.class, id);
    }

    public long advanceTaskOrderVersion(long id) {
        return jdbc.queryForObject("UPDATE " + table
                + " SET task_order_version=task_order_version+1 WHERE id=? RETURNING task_order_version", Long.class, id);
    }

    private static AppUser map(ResultSet row, int index) throws SQLException {
        return new AppUser(row.getLong("id"), row.getString("display_name"), UserStatus.valueOf(row.getString("status")));
    }
}
