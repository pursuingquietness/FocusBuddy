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

    public void insert(long userId, UUID jobId, byte[] inputDigest, boolean coalescible) {
        jdbc.update("""
                INSERT INTO %s (id, user_id, operation, status, input_digest, coalescible)
                VALUES (?, ?, 'TASK_SUGGESTION', 'PENDING', ?, ?)
                """.formatted(jobs), jobId, userId, inputDigest, coalescible);
    }

    public void attach(long userId, UUID requestId, UUID jobId, int digestVersion, byte[] digest) {
        jdbc.update("""
                INSERT INTO %s (user_id, request_id, operation, request_digest, job_id, request_digest_version)
                VALUES (?, ?, 'TASK_SUGGESTION', ?, ?, ?)
                """.formatted(requests), userId, requestId, digest, jobId, digestVersion);
    }

    public Optional<Execution> findActive(long userId, byte[] inputDigest, UUID hintedJob) {
        if (hintedJob != null) {
            var hinted = selectActive("""
                    AND id = ?
                    """, userId, inputDigest, hintedJob);
            if (hinted.isPresent()) return hinted;
        }
        return selectActive("", userId, inputDigest);
    }

    private Optional<Execution> selectActive(String additionalPredicate, Object... params) {
        return jdbc.query("""
                SELECT id, status, generation, input_digest, send_intent_generation,
                    COALESCE(lease_until <= statement_timestamp(), false) AS lease_expired
                FROM %s
                WHERE user_id = ? AND operation = 'TASK_SUGGESTION' AND input_digest = ?
                    AND coalescible AND status IN ('PENDING', 'RUNNING') %s
                FOR UPDATE
                """.formatted(jobs, additionalPredicate), (row, index) -> new Execution(
                    row.getObject("id", UUID.class), Status.valueOf(row.getString("status")),
                    row.getLong("generation"), row.getBytes("input_digest"),
                    row.getObject("send_intent_generation", Long.class) != null, row.getBoolean("lease_expired")),
                params).stream().findFirst();
    }

    public Optional<Job> find(long userId, UUID requestId) {
        return jdbc.query("""
                SELECT j.id, j.status, j.generation, j.error_code, r.request_digest, r.request_digest_version,
                    j.input_digest, j.send_intent_generation,
                    COALESCE(j.lease_until <= statement_timestamp(), false) AS lease_expired,
                    COALESCE(j.result_expires_at <= statement_timestamp(), false) AS expired,
                    CASE WHEN j.result_expires_at > statement_timestamp() THEN j.result::text END AS result_json,
                    (j.status = 'PENDING' AND j.created_at <= statement_timestamp() - INTERVAL '60 seconds'
                     OR j.status = 'RUNNING' AND j.lease_until <= statement_timestamp()) AS abandoned
                FROM %s r JOIN %s j ON (j.user_id, j.id, j.operation) = (r.user_id, r.job_id, r.operation)
                WHERE r.user_id = ? AND r.request_id = ? AND r.operation = 'TASK_SUGGESTION'
                """.formatted(requests, jobs), (row, index) -> {
            String error = row.getString("error_code");
            var execution = new Execution(row.getObject("id", UUID.class), Status.valueOf(row.getString("status")),
                    row.getLong("generation"), row.getBytes("input_digest"),
                    row.getObject("send_intent_generation", Long.class) != null, row.getBoolean("lease_expired"));
            return new Job(execution, row.getString("result_json"),
                    error == null ? null : ErrorCode.valueOf(error), row.getBytes("request_digest"),
                    row.getInt("request_digest_version"), row.getBoolean("expired"), row.getBoolean("abandoned"));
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

    public boolean takeOver(long userId, UUID jobId, long generation, byte[] inputDigest) {
        return jdbc.update("""
                UPDATE %s SET generation = generation + 1, lease_until = clock_timestamp() + INTERVAL '60 seconds',
                    updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = 'RUNNING' AND generation = ?
                    AND lease_until <= clock_timestamp() AND send_intent_generation IS NULL AND input_digest = ?
                """.formatted(jobs), userId, jobId, generation, inputDigest) == 1;
    }

    /** Return a relative lease duration. The caller anchors it to a monotonic clock before starting the transaction. */
    public Optional<Long> recordSendIntentAndRenew(long userId, UUID jobId, long generation) {
        return jdbc.query("""
                WITH renewed AS (
                    UPDATE %s SET send_intent_generation = generation, send_intent_at = clock_timestamp(),
                        lease_until = clock_timestamp() + INTERVAL '60 seconds', updated_at = clock_timestamp()
                    WHERE user_id = ? AND id = ? AND status = 'RUNNING' AND generation = ?
                        AND input_digest IS NOT NULL AND send_intent_generation IS NULL AND lease_until > clock_timestamp()
                    RETURNING lease_until
                )
                SELECT floor(extract(epoch FROM (lease_until - clock_timestamp())) * 1000)::bigint FROM renewed
                """.formatted(jobs), (row, index) -> row.getLong(1), userId, jobId, generation).stream().findFirst();
    }

    public boolean failUnsent(long userId, UUID jobId, long generation, ErrorCode error) {
        return jdbc.update("""
                UPDATE %s SET status = 'FAILED', error_code = ?, lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = 'RUNNING' AND generation = ?
                    AND input_digest IS NOT NULL AND send_intent_generation IS NULL
                    AND lease_until > clock_timestamp()
                """.formatted(jobs), error.name(), userId, jobId, generation) == 1;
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
                    AND send_intent_generation = generation AND lease_until > clock_timestamp()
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

    public void settleAbandoned(long userId, Execution job) {
        jdbc.update("""
                UPDATE %s SET status = ?, error_code = ?, lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = ? AND generation = ?
                    AND (status = 'PENDING' AND created_at <= clock_timestamp() - INTERVAL '60 seconds'
                         OR status = 'RUNNING' AND lease_until <= clock_timestamp()
                             AND (input_digest IS NULL OR send_intent_generation IS NOT NULL))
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

    public record Execution(UUID id, Status status, long generation, byte[] inputDigest,
                            boolean hasSendIntent, boolean leaseExpired) {
        public boolean canTakeOver() {
            return status == Status.RUNNING && leaseExpired && inputDigest != null && !hasSendIntent;
        }
    }

    public record Job(Execution execution, String resultJson, ErrorCode error, byte[] digest, int digestVersion,
                      boolean expired, boolean abandoned) {}
}
