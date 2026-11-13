package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;

import com.sharkat.aiagent.focusbuddy.dto.CreateSessionCommand;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Parameterised SQL for focus sessions. Every statement is scoped by the trusted owner ID;
 * state transitions use conditional updates so a lost race never overwrites a newer state.
 */
@Repository
public class FocusSessionRepository {
    private final JdbcTemplate jdbc;
    private final String table;

    public FocusSessionRepository(JdbcTemplate jdbc, @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        table = FocusBuddySql.table(schema, "focus_session");
    }

    public FocusSession insertCreated(long userId, CreateSessionCommand command) {
        return jdbc.queryForObject("INSERT INTO " + table
                        + " (user_id,task_id,step_id,status,duration_seconds,remaining_seconds) VALUES (?,?,?,'CREATED',?,?) RETURNING *",
                FocusSessionRepository::map, userId, command.taskId(), command.stepId(), command.durationSeconds(), command.durationSeconds());
    }

    public Optional<FocusSession> findById(long userId, long sessionId) {
        return one("SELECT * FROM " + table + " WHERE id=? AND user_id=?", sessionId, userId);
    }

    /** Row lock for read-modify-write transitions; the lock also serialises concurrent starts. */
    public Optional<FocusSession> findByIdForUpdate(long userId, long sessionId) {
        return one("SELECT * FROM " + table + " WHERE id=? AND user_id=? FOR UPDATE", sessionId, userId);
    }

    public Optional<FocusSession> findByStartRequestId(long userId, UUID requestId) {
        return one("SELECT * FROM " + table + " WHERE user_id=? AND start_request_id=?", userId, requestId);
    }

    public Optional<FocusSession> findActive(long userId) {
        return one("SELECT * FROM " + table
                + " WHERE user_id=? AND status IN ('RUNNING','PAUSED') ORDER BY id LIMIT 1", userId);
    }

    /**
     * Bounded system scan across users: due RUNNING rows only, oldest deadline first. Callers settle
     * each row through the single-session expiry path, so this query never writes by itself.
     */
    public List<FocusSession> findDueRunning(OffsetDateTime now, int limit) {
        return jdbc.query("SELECT * FROM " + table
                        + " WHERE status='RUNNING' AND due_at IS NOT NULL AND due_at <= ?"
                        + " ORDER BY due_at, id LIMIT ?",
                FocusSessionRepository::map, now, limit);
    }

    public Optional<FocusSession> start(long userId, long sessionId, long version, OffsetDateTime startAt,
                                        OffsetDateTime dueAt, UUID requestId, String fingerprint) {
        return one("UPDATE " + table + " SET status='RUNNING', start_at=?, due_at=?, remaining_seconds=NULL,"
                        + " start_request_id=?, start_request_fingerprint=?, version=version+1,"
                        + " updated_at=CURRENT_TIMESTAMP"
                        + " WHERE id=? AND user_id=? AND status='CREATED' AND version=? RETURNING *",
                startAt, dueAt, requestId, fingerprint, sessionId, userId, version);
    }

    public Optional<FocusSession> pause(long userId, long sessionId, long version, int remainingSeconds) {
        return one("UPDATE " + table + " SET status='PAUSED', due_at=NULL, remaining_seconds=?,"
                        + " version=version+1, updated_at=CURRENT_TIMESTAMP"
                        + " WHERE id=? AND user_id=? AND status='RUNNING' AND version=? RETURNING *",
                remainingSeconds, sessionId, userId, version);
    }

    public Optional<FocusSession> resume(long userId, long sessionId, long version, OffsetDateTime dueAt) {
        return one("UPDATE " + table + " SET status='RUNNING', due_at=?, remaining_seconds=NULL,"
                        + " version=version+1, updated_at=CURRENT_TIMESTAMP"
                        + " WHERE id=? AND user_id=? AND status='PAUSED' AND version=? RETURNING *",
                dueAt, sessionId, userId, version);
    }

    /** Terminal transition shared by natural expiry, manual end and cancellation. */
    public Optional<FocusSession> finish(long userId, long sessionId, long version, SessionStatus status,
                                         int remainingSeconds, OffsetDateTime endedAt, String endReason) {
        return one("UPDATE " + table + " SET status=?, due_at=NULL, remaining_seconds=?, ended_at=?, end_reason=?,"
                        + " version=version+1, updated_at=CURRENT_TIMESTAMP"
                        + " WHERE id=? AND user_id=? AND status IN ('CREATED','RUNNING','PAUSED') AND version=?"
                        + " RETURNING *",
                status.name(), remainingSeconds, endedAt, endReason, sessionId, userId, version);
    }

    /** ended_at is the business expiry time for EXPIRED, not the later processing time. */
    public StatisticsResponse.Sessions countEnded(long userId, StatisticsRange range) {
        return jdbc.queryForObject("SELECT count(*) FILTER (WHERE end_reason='EXPIRED') AS expired,"
                        + " count(*) FILTER (WHERE end_reason='USER_ENDED') AS user_ended FROM " + table
                        + " WHERE user_id=? AND status='ENDED' AND ended_at>=? AND ended_at<?",
                (row, index) -> new StatisticsResponse.Sessions(row.getLong("expired"), row.getLong("user_ended")),
                userId, range.from(), range.to());
    }

    private Optional<FocusSession> one(String sql, Object... arguments) {
        return jdbc.query(sql, FocusSessionRepository::map, arguments).stream().findFirst();
    }

    private static FocusSession map(ResultSet row, int index) throws SQLException {
        return new FocusSession(row.getLong("id"), row.getLong("task_id"), row.getLong("user_id"),
                row.getObject("step_id", Long.class), SessionStatus.valueOf(row.getString("status")),
                row.getInt("duration_seconds"), row.getObject("start_at", OffsetDateTime.class),
                row.getObject("due_at", OffsetDateTime.class), row.getObject("remaining_seconds", Integer.class),
                row.getObject("ended_at", OffsetDateTime.class), row.getString("end_reason"),
                row.getObject("start_request_id", UUID.class), row.getString("start_request_fingerprint"),
                row.getLong("version"), row.getObject("created_at", OffsetDateTime.class), row.getObject("updated_at", OffsetDateTime.class));
    }
}
