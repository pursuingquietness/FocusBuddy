package com.sharkat.aiagent.focusbuddy.repository;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class AgentTaskConfirmationRepository {
    private static final RowMapper<Committed> COMMITTED = (row, index) -> new Committed(
            row.getObject("confirmation_key", UUID.class), row.getString("confirmed_command_fingerprint"),
            row.getString("operation_id"), row.getLong("original_task_id"),
            row.getObject("live_task_id", Long.class), row.getString("tool_result"));
    private final JdbcTemplate jdbc;
    private final String ledger;
    private final String slots;
    private final String jobs;

    public AgentTaskConfirmationRepository(JdbcTemplate jdbc,
            @Value("${focusbuddy.database.schema:focusbuddy}") String schema) {
        this.jdbc = jdbc;
        ledger = FocusBuddySql.table(schema, "agent_task_confirmation");
        slots = FocusBuddySql.table(schema, "agent_candidate_slot");
        jobs = FocusBuddySql.table(schema, "ai_job");
    }

    public boolean reserves(long userId, UUID key) {
        // Manual tasks also run on installations that have only the pre-Agent business migrations.
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, slots))) {
            return false;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM %s
                    WHERE user_id = ? AND action_type = 'CREATE_MICRO_TASK' AND confirmation_key = ?)
                """.formatted(slots), Boolean.class, userId, key));
    }

    public Optional<Committed> find(long userId, UUID key) {
        return jdbc.query("""
                SELECT * FROM %s WHERE user_id = ? AND action_type = 'CREATE_MICRO_TASK' AND confirmation_key = ?
                """.formatted(ledger), COMMITTED, userId, key).stream().findFirst();
    }

    public Optional<Committed> findOperation(long userId, String operationId) {
        return jdbc.query("SELECT * FROM " + ledger + " WHERE user_id = ? AND operation_id = ?",
                COMMITTED, userId, operationId).stream().findFirst();
    }

    public void boundLockWait() {
        jdbc.execute("SET LOCAL lock_timeout = '5s'");
    }

    public Optional<Slot> lockSource(long userId, UUID key) {
        // All confirmation writers hold the user row before locking the source job and then its slot.
        var jobId = jdbc.query("""
                SELECT j.id FROM %s s JOIN %s j ON (j.user_id, j.id, j.operation) = (s.user_id, s.job_id, s.job_operation)
                WHERE s.user_id = ? AND s.action_type = 'CREATE_MICRO_TASK' AND s.confirmation_key = ?
                FOR SHARE OF j
                """.formatted(slots, jobs), (row, index) -> row.getObject(1, UUID.class), userId, key)
                .stream().findFirst();
        if (jobId.isEmpty()) return Optional.empty();
        return jdbc.query("""
                WITH locked AS MATERIALIZED (
                    SELECT s.slot_no, s.source_generation, s.candidate_snapshot, j.status, j.generation,
                           j.result_expires_at, j.result_purged_at
                    FROM %s s JOIN %s j ON (j.user_id, j.id, j.operation) = (s.user_id, s.job_id, s.job_operation)
                    WHERE s.user_id = ? AND s.action_type = 'CREATE_MICRO_TASK'
                        AND s.confirmation_key = ? AND s.job_id = ?
                    FOR UPDATE OF s
                )
                SELECT slot_no, source_generation,
                       (status = 'SUCCEEDED' AND generation = source_generation AND candidate_snapshot IS NOT NULL
                        AND result_purged_at IS NULL AND result_expires_at > clock_timestamp()) IS TRUE AS available
                FROM locked
                """.formatted(slots, jobs), (row, index) -> new Slot(jobId.get(), row.getInt(1), row.getLong(2),
                row.getBoolean(3)), userId, key, jobId.get()).stream().findFirst();
    }

    public void insert(long userId, UUID key, Slot slot, String fingerprint, String operationId,
                       long taskId, String toolResult) {
        jdbc.update("""
                INSERT INTO %s (user_id, action_type, confirmation_key, source_job_id, source_slot_no, source_generation,
                               confirmed_command_fingerprint, operation_id, original_task_id, live_task_id, tool_result)
                VALUES (?, 'CREATE_MICRO_TASK', ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """.formatted(ledger), userId, key, slot.jobId(), slot.number(), slot.generation(), fingerprint,
                operationId, taskId, taskId, toolResult);
    }

    public record Slot(UUID jobId, int number, long generation, boolean available) { }
    public record Committed(UUID key, String fingerprint, String operationId, long originalTaskId,
                            Long liveTaskId, String toolResultJson) { }
}
