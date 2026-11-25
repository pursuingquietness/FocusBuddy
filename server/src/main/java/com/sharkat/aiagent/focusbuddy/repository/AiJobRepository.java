package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class AiJobRepository {
    private final JdbcTemplate jdbc;
    private final String jobs;
    private final String requests;
    private final String admissions;
    private final String candidateSlots;

    public AiJobRepository(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        jobs = FocusBuddySql.table(schema, "ai_job");
        requests = FocusBuddySql.table(schema, "ai_job_request");
        admissions = FocusBuddySql.table(schema, "ai_job_user_admission");
        candidateSlots = FocusBuddySql.table(schema, "agent_candidate_slot");
    }

    public void insert(long userId, UUID jobId, Operation operation, byte[] inputDigest, boolean coalescible,
                       LocalDate scheduleDate, Long feedbackEventId, boolean userAdmissionRequired) {
        jdbc.update("""
                INSERT INTO %s (id, user_id, operation, status, input_digest, coalescible,
                    schedule_date, schedule_feedback_event_id, user_admission_required)
                VALUES (?, ?, ?, 'PENDING', ?, ?, ?, ?, ?)
                """.formatted(jobs), jobId, userId, operation.name(), inputDigest, coalescible,
                scheduleDate, feedbackEventId, userAdmissionRequired);
    }

    public void insertAgent(long userId, UUID jobId, byte[] inputDigest, UUID conversationId) {
        jdbc.update("""
                INSERT INTO %s (id, user_id, operation, status, input_digest, user_admission_required,
                    agent_conversation_id)
                VALUES (?, ?, 'AGENT_CHAT', 'PENDING', ?, TRUE, ?)
                """.formatted(jobs), jobId, userId, inputDigest, conversationId);
    }

    public UUID agentConversation(long userId, UUID jobId) {
        return jdbc.queryForObject("""
                SELECT agent_conversation_id FROM %s WHERE user_id = ? AND id = ? AND operation = 'AGENT_CHAT'
                """.formatted(jobs), UUID.class, userId, jobId);
    }

    public void insertUserAdmissionClaim(long userId, UUID jobId, Operation operation, UUID claimOwner, Duration claimTtl) {
        jdbc.update("""
                INSERT INTO %s (job_id, user_id, operation, claim_owner, status, expires_at)
                VALUES (?, ?, ?, ?, 'CLAIMED', clock_timestamp() + make_interval(secs => ?))
                """.formatted(admissions), jobId, userId, operation.name(), claimOwner, claimTtl.toMillis() / 1000.0);
    }

    public boolean approveUserAdmission(long userId, UUID jobId, UUID claimOwner, String redisRunId) {
        // Lock order: ai_job -> ai_job_user_admission, matching settleAbandoned and rejectUserAdmission.
        return jdbc.update("""
                WITH locked_job AS (
                    SELECT user_id, id, operation
                    FROM %1$s
                    WHERE user_id = ? AND id = ? AND status = 'PENDING' AND generation = 0
                        AND user_admission_required = TRUE AND user_admission_approved_at IS NULL
                    FOR UPDATE
                ), approved AS (
                    UPDATE %2$s a
                    SET status = 'APPROVED', approved_at = clock_timestamp(), redis_run_id = ?, updated_at = clock_timestamp()
                    FROM locked_job j
                    WHERE a.user_id = j.user_id AND a.job_id = j.id AND a.operation = j.operation
                        AND a.claim_owner = ? AND a.status = 'CLAIMED' AND a.expires_at > clock_timestamp()
                    RETURNING a.user_id, a.job_id, a.approved_at
                )
                UPDATE %1$s j
                SET user_admission_approved_at = approved.approved_at, updated_at = clock_timestamp()
                FROM approved
                WHERE j.user_id = approved.user_id AND j.id = approved.job_id
                """.formatted(jobs, admissions), userId, jobId, redisRunId, claimOwner) == 1;
    }

    public boolean rejectUserAdmission(long userId, UUID jobId, UUID claimOwner, ErrorCode error) {
        return jdbc.update("""
                WITH locked_job AS (
                    SELECT user_id, id, operation
                    FROM %1$s
                    WHERE user_id = ? AND id = ? AND status = 'PENDING' AND generation = 0
                    FOR UPDATE
                ), rejected AS (
                    UPDATE %2$s a
                    SET status = 'REJECTED', error_code = ?, updated_at = clock_timestamp()
                    FROM locked_job j
                    WHERE a.user_id = j.user_id AND a.job_id = j.id AND a.operation = j.operation
                        AND a.claim_owner = ? AND a.status = 'CLAIMED'
                    RETURNING a.user_id, a.job_id
                )
                UPDATE %1$s j
                SET status = 'REJECTED', error_code = ?, finished_at = clock_timestamp(), updated_at = clock_timestamp()
                FROM rejected
                WHERE j.user_id = rejected.user_id AND j.id = rejected.job_id
                """.formatted(jobs, admissions), userId, jobId, error.name(), claimOwner, error.name()) == 1;
    }

    public boolean attach(long userId, UUID requestId, UUID jobId, Operation operation, int digestVersion, byte[] digest) {
        return jdbc.update("""
                INSERT INTO %s (user_id, request_id, operation, request_digest, job_id, request_digest_version)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """.formatted(requests), userId, requestId, operation.name(), digest, jobId, digestVersion) == 1;
    }

    public boolean foreignScheduleKey(long userId, UUID requestId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM %s WHERE request_id = ? AND operation = 'SCHEDULE_GENERATE' AND user_id <> ?)
                """.formatted(requests), Boolean.class, requestId, userId));
    }

    public Optional<Execution> findActive(long userId, Operation operation, byte[] inputDigest, UUID hintedJob) {
        if (hintedJob != null) {
            var hinted = selectActive("""
                    AND j.id = ?
                    """, userId, operation.name(), inputDigest, hintedJob);
            if (hinted.isPresent()) return hinted;
        }
        return selectActive("", userId, operation.name(), inputDigest);
    }

    private Optional<Execution> selectActive(String additionalPredicate, Object... params) {
        return jdbc.query("""
                SELECT j.id, j.status, j.generation, j.input_digest, j.send_intent_generation,
                    COALESCE(j.lease_until <= statement_timestamp(), false) AS lease_expired,
                    (j.status = 'PENDING' AND (
                        j.created_at <= statement_timestamp() - INTERVAL '60 seconds'
                        OR (j.user_admission_required AND j.user_admission_approved_at IS NULL
                            AND a.expires_at <= statement_timestamp())
                    )) AS pending_expired
                FROM %1$s j
                LEFT JOIN %2$s a ON (a.user_id, a.job_id, a.operation) = (j.user_id, j.id, j.operation)
                WHERE j.user_id = ? AND j.operation = ? AND j.input_digest = ?
                    AND j.coalescible AND j.status IN ('PENDING', 'RUNNING') %3$s
                FOR UPDATE OF j
                """.formatted(jobs, admissions, additionalPredicate), (row, index) -> new Execution(
                    row.getObject("id", UUID.class), Status.valueOf(row.getString("status")),
                    row.getLong("generation"), row.getBytes("input_digest"),
                    row.getObject("send_intent_generation", Long.class) != null,
                    row.getBoolean("lease_expired"), row.getBoolean("pending_expired")),
                params).stream().findFirst();
    }

    public Optional<Job> find(long userId, UUID requestId) {
        return jdbc.query("""
                SELECT j.id, j.status, j.generation, j.error_code, r.request_digest, r.request_digest_version,
                    j.input_digest, j.send_intent_generation, j.operation, j.schedule_date, j.schedule_feedback_event_id,
                    j.provider_outcome,
                    COALESCE(j.lease_until <= statement_timestamp(), false) AS lease_expired,
                    COALESCE(j.result_expires_at <= statement_timestamp(), false) AS expired,
                    CASE WHEN j.result_expires_at > statement_timestamp() THEN j.result::text END AS result_json,
                    (j.status = 'PENDING' AND (
                        j.created_at <= statement_timestamp() - INTERVAL '60 seconds'
                        OR (j.user_admission_required AND j.user_admission_approved_at IS NULL
                            AND a.expires_at <= statement_timestamp())
                    )) AS pending_expired,
                    (j.status = 'PENDING' AND (
                        j.created_at <= statement_timestamp() - INTERVAL '60 seconds'
                        OR (j.user_admission_required AND j.user_admission_approved_at IS NULL
                            AND a.expires_at <= statement_timestamp())
                    )
                     OR j.status = 'RUNNING' AND j.lease_until <= statement_timestamp()) AS abandoned
                FROM %1$s r
                JOIN %2$s j ON (j.user_id, j.id, j.operation) = (r.user_id, r.job_id, r.operation)
                LEFT JOIN %3$s a ON (a.user_id, a.job_id, a.operation) = (j.user_id, j.id, j.operation)
                WHERE r.user_id = ? AND r.request_id = ?
                """.formatted(requests, jobs, admissions), (row, index) -> {
            String error = row.getString("error_code");
            var execution = new Execution(row.getObject("id", UUID.class), Status.valueOf(row.getString("status")),
                    row.getLong("generation"), row.getBytes("input_digest"),
                    row.getObject("send_intent_generation", Long.class) != null,
                    row.getBoolean("lease_expired"), row.getBoolean("pending_expired"));
            String outcome = row.getString("provider_outcome");
            return new Job(execution, Operation.valueOf(row.getString("operation")), row.getString("result_json"),
                    error == null ? null : ErrorCode.valueOf(error), row.getBytes("request_digest"),
                    row.getInt("request_digest_version"), row.getBoolean("expired"), row.getBoolean("abandoned"),
                    row.getObject("schedule_date", LocalDate.class), row.getObject("schedule_feedback_event_id", Long.class),
                    outcome == null ? null : ProviderOutcome.valueOf(outcome));
        }, userId, requestId).stream().findFirst();
    }

    public boolean claim(long userId, UUID jobId, long generation) {
        return jdbc.update("""
                UPDATE %1$s j SET status = 'RUNNING', generation = generation + 1,
                    lease_until = clock_timestamp() + INTERVAL '60 seconds', updated_at = clock_timestamp()
                WHERE j.user_id = ? AND j.id = ? AND j.status = 'PENDING' AND j.generation = ?
                    AND j.created_at > clock_timestamp() - INTERVAL '60 seconds'
                    AND (NOT j.user_admission_required OR (
                        j.user_admission_approved_at IS NOT NULL
                        AND EXISTS (
                            SELECT 1 FROM %2$s a
                            WHERE a.user_id = j.user_id AND a.job_id = j.id
                                AND a.operation = j.operation AND a.status = 'APPROVED'
                        )
                    ))
                """.formatted(jobs, admissions), userId, jobId, generation) == 1;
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

    /** Each Agent attempt rechecks ownership. A previous intent in this generation is compatible. */
    public Optional<Long> renewAgentSendIntent(long userId, UUID jobId, long generation) {
        return jdbc.query("""
                WITH renewed AS (
                    UPDATE %s SET send_intent_generation = generation, send_intent_at = clock_timestamp(),
                        lease_until = clock_timestamp() + INTERVAL '60 seconds', updated_at = clock_timestamp()
                    WHERE user_id = ? AND id = ? AND operation = 'AGENT_CHAT' AND status = 'RUNNING'
                        AND generation = ? AND (send_intent_generation IS NULL OR send_intent_generation = generation)
                        AND lease_until > clock_timestamp()
                    RETURNING lease_until
                )
                SELECT floor(extract(epoch FROM (lease_until - clock_timestamp())) * 1000)::bigint FROM renewed
                """.formatted(jobs), (row, index) -> row.getLong(1), userId, jobId, generation).stream().findFirst();
    }

    public Optional<AgentRun> lockAgentRun(long userId, UUID jobId, long generation) {
        // Read the clock only after acquiring the row lock. The lock wait itself may outlive the lease.
        String locked = """
                WITH locked AS MATERIALIZED (
                    SELECT generation, send_intent_generation, lease_until, agent_tool_checkpoint
                    FROM %s
                    WHERE user_id = ? AND id = ? AND operation = 'AGENT_CHAT'
                        AND status = 'RUNNING' AND generation = ?
                    FOR UPDATE
                )
                SELECT COALESCE(send_intent_generation = generation, FALSE) AS has_intent, lease_until <= clock_timestamp() AS expired,
                    agent_tool_checkpoint::text AS checkpoint
                FROM locked
                """;
        return jdbc.query(locked.formatted(jobs), (row, index) -> new AgentRun(row.getBoolean("has_intent"),
                row.getBoolean("expired"), row.getString("checkpoint")), userId, jobId, generation).stream().findFirst();
    }

    public boolean checkpointAgentTool(long userId, UUID jobId, long generation, String checkpointJson) {
        return jdbc.update("""
                UPDATE %s SET agent_tool_checkpoint = CAST(? AS jsonb), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND operation = 'AGENT_CHAT' AND status = 'RUNNING'
                    AND generation = ? AND send_intent_generation = ? AND lease_until > clock_timestamp()
                """.formatted(jobs), checkpointJson, userId, jobId, generation, generation) == 1;
    }

    public boolean finishAgent(long userId, UUID jobId, long generation, Status status, ErrorCode error,
                               String resultJson, boolean abandoned) {
        return jdbc.update("""
                UPDATE %s SET status = ?, error_code = ?, result = CAST(? AS jsonb), agent_tool_checkpoint = NULL,
                    lease_until = NULL, finished_at = clock_timestamp(), updated_at = clock_timestamp(),
                    result_expires_at = CASE WHEN ? THEN clock_timestamp() + INTERVAL '7 days' END
                WHERE user_id = ? AND id = ? AND operation = 'AGENT_CHAT' AND status = 'RUNNING' AND generation = ?
                    AND ((? AND lease_until <= clock_timestamp()) OR (NOT ? AND lease_until > clock_timestamp()))
                    AND (agent_tool_checkpoint IS NULL OR ? IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED'))
                    AND (? <> 'PARTIALLY_SUCCEEDED' OR agent_tool_checkpoint IS NOT NULL)
                """.formatted(jobs), status.name(), error == null ? null : error.name(), resultJson, resultJson != null,
                userId, jobId, generation, abandoned, abandoned, status.name(), status.name()) == 1;
    }

    public record AgentRun(boolean hasSendIntent, boolean expired, String checkpointJson) {}

    public void insertAgentCandidateSlot(long userId, UUID jobId, long generation, int slotNo, UUID batchId,
                                         int callIndex, UUID confirmationKey, String snapshotJson) {
        jdbc.update("""
                INSERT INTO %s (user_id, job_id, source_generation, slot_no, source_batch_id, source_call_index,
                    confirmation_key, candidate_snapshot)
                VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """.formatted(candidateSlots), userId, jobId, generation, slotNo, batchId, callIndex,
                confirmationKey, snapshotJson);
    }

    public List<AgentCandidateSlot> findAgentCandidateSlots(long userId, UUID jobId) {
        return jdbc.query("""
                SELECT confirmation_key, candidate_snapshot::text FROM %s
                WHERE user_id = ? AND job_id = ? ORDER BY slot_no
                """.formatted(candidateSlots), (row, index) -> new AgentCandidateSlot(row.getObject(1, UUID.class),
                row.getString(2)), userId, jobId);
    }

    public record AgentCandidateSlot(UUID confirmationKey, String snapshotJson) {}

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

    public boolean rejectScheduleTakeover(long userId, UUID jobId, long generation) {
        return jdbc.update("""
                UPDATE %s SET status = 'REJECTED', error_code = 'MODEL_BUSY', lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND operation = 'SCHEDULE_GENERATE'
                    AND status = 'RUNNING' AND generation = ? AND generation > 1
                    AND send_intent_generation IS NULL AND lease_until > clock_timestamp()
                """.formatted(jobs), userId, jobId, generation) == 1;
    }

    /** Store the supplier observation independently of a subsequent draft transaction. */
    public void recordScheduleOutcome(long userId, UUID jobId, long generation, ProviderOutcome outcome) {
        jdbc.update("""
                UPDATE %s SET provider_outcome = ?, updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND operation = 'SCHEDULE_GENERATE'
                    AND generation = ? AND send_intent_generation = generation AND provider_outcome IS NULL
                    AND (status = 'RUNNING' OR (status = 'FAILED' AND error_code = 'PROVIDER_OUTCOME_UNKNOWN'))
                """.formatted(jobs), outcome.name(), userId, jobId, generation);
    }

    public boolean succeedSchedule(long userId, UUID jobId, long generation, String resultJson, long version, String source) {
        return jdbc.update("""
                UPDATE %s SET status = 'SUCCEEDED', result = CAST(? AS jsonb), lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp(),
                    result_expires_at = clock_timestamp() + INTERVAL '7 days',
                    schedule_result_version = ?, result_source = ?
                WHERE user_id = ? AND id = ? AND operation = 'SCHEDULE_GENERATE'
                    AND status = 'RUNNING' AND generation = ? AND send_intent_generation = generation
                    AND provider_outcome IS NOT NULL AND lease_until > clock_timestamp()
                """.formatted(jobs), resultJson, version, source, userId, jobId, generation) == 1;
    }

    public boolean isScheduleJobVersion(long userId, LocalDate date, long version) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM %s WHERE user_id = ? AND schedule_date = ? AND schedule_result_version = ?
                    AND operation = 'SCHEDULE_GENERATE' AND status = 'SUCCEEDED')
                """.formatted(jobs), Boolean.class, userId, date, version));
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
        if (job.status() == Status.PENDING) {
            jdbc.update("""
                    WITH settled AS (
                        UPDATE %1$s j
                        SET status = 'REJECTED', error_code = 'ADMISSION_EXPIRED', lease_until = NULL,
                            finished_at = clock_timestamp(), updated_at = clock_timestamp()
                        WHERE j.user_id = ? AND j.id = ? AND j.status = 'PENDING' AND j.generation = ?
                            AND (
                                j.created_at <= clock_timestamp() - INTERVAL '60 seconds'
                                OR (j.user_admission_required AND j.user_admission_approved_at IS NULL
                                    AND EXISTS (
                                        SELECT 1 FROM %2$s a
                                        WHERE a.user_id = j.user_id AND a.job_id = j.id
                                            AND a.operation = j.operation AND a.status = 'CLAIMED'
                                            AND a.expires_at <= clock_timestamp()
                                    ))
                            )
                        RETURNING j.user_id, j.id, j.operation
                    )
                    UPDATE %2$s a
                    SET status = 'REJECTED', error_code = 'ADMISSION_EXPIRED', updated_at = clock_timestamp()
                    FROM settled s
                    WHERE a.user_id = s.user_id AND a.job_id = s.id AND a.operation = s.operation
                        AND a.status = 'CLAIMED'
                    """.formatted(jobs, admissions), userId, job.id(), job.generation());
            return;
        }
        jdbc.update("""
                UPDATE %s SET status = 'FAILED', error_code = 'PROVIDER_OUTCOME_UNKNOWN', lease_until = NULL,
                    finished_at = clock_timestamp(), updated_at = clock_timestamp()
                WHERE user_id = ? AND id = ? AND status = 'RUNNING' AND generation = ?
                    AND operation <> 'AGENT_CHAT' AND lease_until <= clock_timestamp()
                    AND (input_digest IS NULL OR send_intent_generation IS NOT NULL)
                """.formatted(jobs), userId, job.id(), job.generation());
    }

    /** Explicit maintenance batches preserve the row and every idempotency mapping. */
    public int purgeExpiredResults(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid purge batch size");
        return jdbc.queryForObject("""
                WITH expired AS (
                    SELECT id FROM %1$s WHERE status IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED') AND result_purged_at IS NULL
                        AND result_expires_at <= statement_timestamp()
                    ORDER BY result_expires_at, id LIMIT ? FOR UPDATE SKIP LOCKED
                ), purged AS (
                    UPDATE %1$s j SET result = NULL, result_purged_at = clock_timestamp(), updated_at = clock_timestamp()
                    FROM expired WHERE j.id = expired.id
                    RETURNING j.user_id, j.id, j.result_purged_at
                ), cleared AS (
                    UPDATE %2$s s SET candidate_snapshot = NULL, snapshot_purged_at = p.result_purged_at
                    FROM purged p WHERE s.user_id = p.user_id AND s.job_id = p.id AND s.candidate_snapshot IS NOT NULL
                )
                SELECT count(*)::integer FROM purged
                """.formatted(jobs, candidateSlots), Integer.class, limit);
    }

    public record Execution(UUID id, Status status, long generation, byte[] inputDigest,
                            boolean hasSendIntent, boolean leaseExpired, boolean pendingExpired) {
        public boolean canTakeOver() {
            return status == Status.RUNNING && leaseExpired && inputDigest != null && !hasSendIntent;
        }
    }

    public enum Operation { TASK_SUGGESTION, SCHEDULE_GENERATE, AGENT_CHAT }

    public record Job(Execution execution, Operation operation, String resultJson, ErrorCode error, byte[] digest,
                      int digestVersion, boolean expired, boolean abandoned, LocalDate scheduleDate,
                      Long feedbackEventId, ProviderOutcome providerOutcome) {}
}
