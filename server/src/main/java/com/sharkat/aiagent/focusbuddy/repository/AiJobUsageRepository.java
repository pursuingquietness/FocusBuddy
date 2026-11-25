package com.sharkat.aiagent.focusbuddy.repository;

import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Stores observational token usage summaries isolated by owner and job. Never stores prompt or output text. */
public final class AiJobUsageRepository {
    private final JdbcTemplate jdbc;
    private final String jobs;
    private final String rounds;
    private final String summaries;

    public AiJobUsageRepository(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        this.jobs = FocusBuddySql.table(schema, "ai_job");
        this.rounds = FocusBuddySql.table(schema, "ai_job_usage_round");
        this.summaries = FocusBuddySql.table(schema, "ai_job_usage_summary");
    }

    /** Lock order: ai_job -> ai_job_usage_round -> ai_job_usage_summary. */
    public boolean lockOwnedJob(long userId, UUID jobId, Operation operation) {
        return !jdbc.query("""
                SELECT 1 FROM %s WHERE user_id = ? AND id = ? AND operation = ? FOR UPDATE
                """.formatted(jobs), (row, index) -> 1, userId, jobId, operation.name()).isEmpty();
    }

    /**
     * Idempotent round upsert:
     * - An existing ACTUAL round is never downgraded or overwritten.
     * - A late ACTUAL receipt upgrades MISSING/PARTIAL/NOT_SENT to ACTUAL.
     * - A MISSING/PARTIAL round can upgrade an earlier NOT_SENT round.
     */
    public void upsertRound(long userId, UUID jobId, Operation operation, RoundRecord round) {
        jdbc.update("""
                INSERT INTO %s (job_id, round, user_id, operation, model, provider_outcome, usage_status,
                    estimable_missing, prompt_tokens, completion_tokens, total_tokens, failure_category)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (job_id, round) DO UPDATE SET
                    model = COALESCE(EXCLUDED.model, %1$s.model),
                    provider_outcome = EXCLUDED.provider_outcome,
                    usage_status = EXCLUDED.usage_status,
                    estimable_missing = EXCLUDED.estimable_missing,
                    prompt_tokens = EXCLUDED.prompt_tokens,
                    completion_tokens = EXCLUDED.completion_tokens,
                    total_tokens = EXCLUDED.total_tokens,
                    failure_category = EXCLUDED.failure_category,
                    updated_at = clock_timestamp()
                WHERE %1$s.user_id = EXCLUDED.user_id
                    AND %1$s.operation = EXCLUDED.operation
                    AND %1$s.usage_status <> 'ACTUAL'
                    AND (EXCLUDED.usage_status = 'ACTUAL'
                         OR (%1$s.usage_status = 'NOT_SENT' AND EXCLUDED.usage_status <> 'NOT_SENT')
                         OR (%1$s.usage_status = 'MISSING' AND EXCLUDED.usage_status = 'PARTIAL'))
                """.formatted(rounds),
                jobId, round.round(), userId, operation.name(), round.model(), round.providerOutcome().name(),
                round.usageStatus().name(), round.estimableMissing(), round.promptTokens(),
                round.completionTokens(), round.totalTokens(), round.failureCategory());
    }

    public List<RoundRecord> findRounds(long userId, UUID jobId) {
        return jdbc.query("""
                SELECT round, model, provider_outcome, usage_status, estimable_missing,
                    prompt_tokens, completion_tokens, total_tokens, failure_category
                FROM %s
                WHERE user_id = ? AND job_id = ?
                ORDER BY round ASC
                """.formatted(rounds), (row, index) -> new RoundRecord(
                row.getInt("round"),
                row.getString("model"),
                ProviderOutcome.valueOf(row.getString("provider_outcome")),
                RoundStatus.valueOf(row.getString("usage_status")),
                row.getBoolean("estimable_missing"),
                row.getObject("prompt_tokens", Integer.class),
                row.getObject("completion_tokens", Integer.class),
                row.getObject("total_tokens", Integer.class),
                row.getString("failure_category")
        ), userId, jobId);
    }

    /**
     * Computes average actual total tokens strictly from this user's recent complete actual jobs of the same operation.
     * Estimated, unknown, not-sent, and partially interrupted jobs (actual_rounds <> total_rounds) are excluded.
     */
    public Optional<HistoricalAverage> findHistoricalActualAverage(
            long userId, Operation operation, UUID excludeJobId, int windowDays, int limit) {
        return jdbc.query("""
                WITH recent AS (
                    SELECT actual_total_tokens
                    FROM %s s
                    WHERE user_id = ? AND operation = ? AND job_id <> ?
                        AND (s.operation <> 'AGENT_CHAT' OR EXISTS (
                            SELECT 1 FROM %s j WHERE j.id = s.job_id AND j.status = 'SUCCEEDED'
                        ))
                        AND usage_status = 'ACTUAL' AND missing_rounds = 0
                        AND actual_rounds > 0 AND actual_rounds = total_rounds
                        AND finalized_at >= clock_timestamp() - make_interval(days => ?)
                    ORDER BY finalized_at DESC, job_id DESC
                    LIMIT ?
                )
                SELECT ROUND(AVG(actual_total_tokens))::integer AS avg_tokens, COUNT(*)::integer AS sample_count
                FROM recent
                HAVING COUNT(*) > 0
                """.formatted(summaries, jobs),
                (row, index) -> new HistoricalAverage(row.getInt("avg_tokens"), row.getInt("sample_count")),
                userId, operation.name(), excludeJobId, windowDays, limit).stream().findFirst();
    }

    public Optional<SummaryRecord> findSummary(long userId, UUID jobId) {
        return jdbc.query("""
                SELECT job_id, user_id, operation, usage_status,
                    actual_prompt_tokens, actual_completion_tokens, actual_total_tokens,
                    estimated_total_tokens, estimate_baseline_tokens, estimate_sample_count,
                    total_rounds, actual_rounds, missing_rounds,
                    estimated_at IS NOT NULL AS estimated_before,
                    estimate_replaced_at IS NOT NULL AS estimate_replaced
                FROM %s
                WHERE user_id = ? AND job_id = ?
                """.formatted(summaries), (row, index) -> new SummaryRecord(
                row.getObject("job_id", UUID.class),
                row.getLong("user_id"),
                Operation.valueOf(row.getString("operation")),
                SummaryStatus.valueOf(row.getString("usage_status")),
                row.getInt("actual_prompt_tokens"),
                row.getInt("actual_completion_tokens"),
                row.getInt("actual_total_tokens"),
                row.getInt("estimated_total_tokens"),
                row.getObject("estimate_baseline_tokens", Integer.class),
                row.getInt("estimate_sample_count"),
                row.getInt("total_rounds"),
                row.getInt("actual_rounds"),
                row.getInt("missing_rounds"),
                row.getBoolean("estimated_before"),
                row.getBoolean("estimate_replaced")
        ), userId, jobId).stream().findFirst();
    }

    public void upsertSummary(SummaryRecord summary) {
        jdbc.update("""
                INSERT INTO %1$s (
                    job_id, user_id, operation, usage_status,
                    actual_prompt_tokens, actual_completion_tokens, actual_total_tokens,
                    estimated_total_tokens, estimate_baseline_tokens, estimate_sample_count,
                    total_rounds, actual_rounds, missing_rounds,
                    estimated_at, estimate_replaced_at
                )
                VALUES (
                    ?, ?, ?, ?,
                    ?, ?, ?,
                    ?, ?, ?,
                    ?, ?, ?,
                    CASE WHEN ? THEN clock_timestamp() ELSE NULL END,
                    CASE WHEN ? THEN clock_timestamp() ELSE NULL END
                )
                ON CONFLICT (job_id) DO UPDATE SET
                    usage_status = EXCLUDED.usage_status,
                    actual_prompt_tokens = EXCLUDED.actual_prompt_tokens,
                    actual_completion_tokens = EXCLUDED.actual_completion_tokens,
                    actual_total_tokens = EXCLUDED.actual_total_tokens,
                    estimated_total_tokens = EXCLUDED.estimated_total_tokens,
                    estimate_baseline_tokens = EXCLUDED.estimate_baseline_tokens,
                    estimate_sample_count = EXCLUDED.estimate_sample_count,
                    total_rounds = EXCLUDED.total_rounds,
                    actual_rounds = EXCLUDED.actual_rounds,
                    missing_rounds = EXCLUDED.missing_rounds,
                    estimated_at = CASE
                        WHEN ? THEN COALESCE(%1$s.estimated_at, clock_timestamp())
                        ELSE NULL
                    END,
                    estimate_replaced_at = CASE
                        WHEN ? THEN COALESCE(%1$s.estimate_replaced_at, clock_timestamp())
                        ELSE NULL
                    END,
                    updated_at = clock_timestamp()
                WHERE %1$s.user_id = EXCLUDED.user_id AND %1$s.operation = EXCLUDED.operation
                """.formatted(summaries),
                summary.jobId(), summary.userId(), summary.operation().name(), summary.usageStatus().name(),
                summary.actualPromptTokens(), summary.actualCompletionTokens(), summary.actualTotalTokens(),
                summary.estimatedTotalTokens(), summary.estimateBaselineTokens(), summary.estimateSampleCount(),
                summary.totalRounds(), summary.actualRounds(), summary.missingRounds(),
                summary.estimatedBefore(), summary.estimateReplaced(),
                summary.estimatedBefore(), summary.estimateReplaced());
    }

    public enum RoundStatus { ACTUAL, PARTIAL, MISSING, NOT_SENT }

    public enum SummaryStatus { ACTUAL, ESTIMATED, UNKNOWN, NOT_SENT }

    public record RoundRecord(int round, String model, ProviderOutcome providerOutcome, RoundStatus usageStatus,
                              boolean estimableMissing, Integer promptTokens, Integer completionTokens,
                              Integer totalTokens, String failureCategory) {}

    public record HistoricalAverage(int averageTotalTokens, int sampleCount) {}

    public record SummaryRecord(UUID jobId, long userId, Operation operation, SummaryStatus usageStatus,
                                int actualPromptTokens, int actualCompletionTokens, int actualTotalTokens,
                                int estimatedTotalTokens, Integer estimateBaselineTokens, int estimateSampleCount,
                                int totalRounds, int actualRounds, int missingRounds,
                                boolean estimatedBefore, boolean estimateReplaced) {}
}
