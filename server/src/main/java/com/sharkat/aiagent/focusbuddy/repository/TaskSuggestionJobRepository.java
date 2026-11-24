package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;
import java.util.UUID;

public final class TaskSuggestionJobRepository {
    private final JdbcTemplate jdbc;
    private final String jobs;
    private final String requests;

    public TaskSuggestionJobRepository(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        jobs = FocusBuddySql.table(schema, "ai_job");
        requests = FocusBuddySql.table(schema, "ai_job_request");
    }

    public void insert(long userId, UUID requestId, UUID jobId, byte[] digest) {
        jdbc.update("""
                INSERT INTO %s (id, user_id, operation, status)
                VALUES (?, ?, 'TASK_SUGGESTION', 'PENDING')
                """.formatted(jobs), jobId, userId);
        jdbc.update("""
                INSERT INTO %s (user_id, request_id, operation, request_digest, job_id)
                VALUES (?, ?, 'TASK_SUGGESTION', ?, ?)
                """.formatted(requests), userId, requestId, digest, jobId);
    }

    public Optional<Job> find(long userId, UUID requestId) {
        return jdbc.query("""
                SELECT j.id, j.status, j.generation, j.error_code, r.request_digest,
                    COALESCE(j.result_expires_at <= statement_timestamp(), false) AS expired,
                    CASE WHEN j.result_expires_at > statement_timestamp() THEN j.result::text END AS result_json,
                    (j.status = 'PENDING' AND j.created_at <= statement_timestamp() - INTERVAL '60 seconds'
                     OR j.status = 'RUNNING' AND j.lease_until <= statement_timestamp()) AS abandoned
                FROM %s r JOIN %s j ON (j.user_id, j.id, j.operation) = (r.user_id, r.job_id, r.operation)
                WHERE r.user_id = ? AND r.request_id = ? AND r.operation = 'TASK_SUGGESTION'
                """.formatted(requests, jobs), (row, index) -> {
            String error = row.getString("error_code");
            return new Job(row.getObject("id", UUID.class), Status.valueOf(row.getString("status")),
                    row.getLong("generation"), row.getString("result_json"),
                    error == null ? null : ErrorCode.valueOf(error), row.getBytes("request_digest"),
                    row.getBoolean("expired"), row.getBoolean("abandoned"));
        }, userId, requestId).stream().findFirst();
    }

    public boolean claim(long userId, UUID jobId, long generation) {
        return jdbc.update("""
                UPDATE %s SET status = 'RUNNING', generation = generation + 1,
                    lease_until = clock_timestamp() + INTERVAL '60 seconds', updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = 'PENDING' AND generation = ?
                    AND created_at > clock_timestamp() - INTERVAL '60 seconds'
                """.formatted(jobs), userId, jobId, generation) == 1;
    }

    public boolean reject(long userId, UUID jobId, ErrorCode error) {
        return jdbc.update("""
                UPDATE %s SET status = 'REJECTED', error_code = ?,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = 'PENDING' AND generation = 0
                """.formatted(jobs), error.name(), userId, jobId) == 1;
    }

    public boolean succeed(long userId, UUID jobId, long generation, String resultJson) {
        return jdbc.update("""
                UPDATE %s SET status = 'SUCCEEDED', result = CAST(? AS jsonb), lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp(),
                    result_expires_at = clock_timestamp() + INTERVAL '7 days'
                WHERE user_id = ? AND id = ? AND status = 'RUNNING' AND generation = ?
                    AND lease_until > clock_timestamp()
                """.formatted(jobs), resultJson, userId, jobId, generation) == 1;
    }

    public boolean fail(long userId, UUID jobId, long generation, ErrorCode error) {
        return jdbc.update("""
                UPDATE %s SET status = 'FAILED', error_code = ?, lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = 'RUNNING' AND generation = ?
                    AND lease_until > clock_timestamp()
                """.formatted(jobs), error.name(), userId, jobId, generation) == 1;
    }

    public void settleAbandoned(long userId, Job job) {
        jdbc.update("""
                UPDATE %s SET status = ?, error_code = ?, lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = ? AND generation = ?
                    AND (status = 'PENDING' AND created_at <= clock_timestamp() - INTERVAL '60 seconds'
                         OR status = 'RUNNING' AND lease_until <= clock_timestamp())
                """.formatted(jobs), job.status() == Status.PENDING ? "REJECTED" : "FAILED",
                job.status() == Status.PENDING ? "ADMISSION_EXPIRED" : "PROVIDER_OUTCOME_UNKNOWN",
                userId, job.id(), job.status().name(), job.generation());
    }

    /** Explicit maintenance batches preserve the row and every idempotency mapping. */
    public int purgeExpiredResults(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid purge batch size");
        return jdbc.update("""
                WITH expired AS (
                    SELECT id FROM %1$s WHERE status = 'SUCCEEDED' AND result_purged_at IS NULL
                        AND result_expires_at <= statement_timestamp()
                    ORDER BY result_expires_at, id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE %1$s j SET result = NULL, result_purged_at = clock_timestamp(), updated_at = clock_timestamp()
                FROM expired WHERE j.id = expired.id
                """.formatted(jobs), limit);
    }

    public record Job(UUID id, Status status, long generation, String resultJson, ErrorCode error,
                      byte[] digest, boolean expired, boolean abandoned) {}
}
