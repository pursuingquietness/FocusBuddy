package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.Failure;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.HistoricalAverage;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.RoundRecord;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.RoundStatus;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.SummaryRecord;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.SummaryStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Observational token usage accounting and disconnect/timeout estimation.
 * Never affects request admission, rate limits, or business transaction commits.
 */
public final class AiJobUsageService {
    private static final Logger LOG = LoggerFactory.getLogger(AiJobUsageService.class);
    private static final Set<Failure> DISCONNECT_OR_TIMEOUT_FAILURES = Set.of(
            Failure.READ_IDLE_TIMEOUT, Failure.TRANSPORT_TIMEOUT, Failure.BUSINESS_DEADLINE, Failure.UPSTREAM_DISCONNECT);

    private final AiJobUsageRepository repository;
    private final TransactionTemplate tx;
    private final int sampleWindowDays;
    private final int sampleLimit;

    public AiJobUsageService(AiJobUsageRepository repository, TransactionTemplate tx,
                             int sampleWindowDays, int sampleLimit) {
        if (repository == null || tx == null) throw new IllegalArgumentException("Repository and transaction template required");
        if (sampleWindowDays < 1 || sampleWindowDays > 365) {
            throw new IllegalArgumentException("sampleWindowDays must be between 1 and 365");
        }
        if (sampleLimit < 1 || sampleLimit > 100) {
            throw new IllegalArgumentException("sampleLimit must be between 1 and 100");
        }
        this.repository = repository;
        this.tx = tx;
        this.sampleWindowDays = sampleWindowDays;
        this.sampleLimit = sampleLimit;
    }

    /** Business-path observational hook: isolated short transaction; failures are logged and never propagated. */
    public void observeSafely(long userId, UUID jobId, Operation operation, ModelCallLog.CallSummary call) {
        if (call == null || jobId == null || operation == null || userId <= 0) return;
        try {
            recordRoundAndFinalize(userId, jobId, operation, call);
        } catch (RuntimeException failure) {
            LOG.warn("event=focusbuddy_ai_job_usage_error jobId={} operation={} exceptionType={}",
                    jobId, operation, failure.getClass().getSimpleName());
        }
    }

    public void observeAgentRoundSafely(long userId, UUID jobId, ModelCallLog.CallSummary call) {
        try {
            recordRound(userId, jobId, Operation.AGENT_CHAT, call);
        } catch (RuntimeException failure) {
            logAgentUsageFailure(jobId, failure);
        }
    }

    public void finalizeAgentSafely(long userId, UUID jobId) {
        try {
            finalizeJob(userId, jobId, Operation.AGENT_CHAT);
        } catch (RuntimeException failure) {
            logAgentUsageFailure(jobId, failure);
        }
    }

    private static void logAgentUsageFailure(UUID jobId, RuntimeException failure) {
        LOG.warn("event=focusbuddy_ai_job_usage_error jobId={} operation=AGENT_CHAT exceptionType={}",
                jobId, failure.getClass().getSimpleName());
    }

    public Optional<SummaryRecord> recordRoundAndFinalize(
            long userId, UUID jobId, Operation operation, ModelCallLog.CallSummary call) {
        RoundRecord round = toRoundRecord(call, operation);
        return tx.execute(status -> {
            if (!repository.lockOwnedJob(userId, jobId, operation)) return Optional.empty();
            repository.upsertRound(userId, jobId, operation, round);
            return recomputeAndSave(userId, jobId, operation);
        });
    }

    public void recordRound(long userId, UUID jobId, Operation operation, ModelCallLog.CallSummary call) {
        RoundRecord round = toRoundRecord(call, operation);
        tx.executeWithoutResult(status -> {
            if (!repository.lockOwnedJob(userId, jobId, operation)) return;
            repository.upsertRound(userId, jobId, operation, round);
        });
    }

    public Optional<SummaryRecord> finalizeJob(long userId, UUID jobId, Operation operation) {
        return tx.execute(status -> {
            if (!repository.lockOwnedJob(userId, jobId, operation)) return Optional.empty();
            return recomputeAndSave(userId, jobId, operation);
        });
    }

    /**
     * Records a late actual provider receipt for a previously sent round and replaces/adjusts the job estimate.
     * Strictly validates non-negative integer counts and sum consistency before touching the database.
     */
    public Optional<SummaryRecord> recordLateActualUsage(
            long userId, UUID jobId, Operation operation, int round,
            int promptTokens, int completionTokens, int totalTokens) {
        if (userId <= 0 || jobId == null || operation == null) {
            throw new IllegalArgumentException("Valid userId, jobId, and operation are required");
        }
        if (round < 1 || round > 20) {
            throw new IllegalArgumentException("Round must be between 1 and 20");
        }
        if (promptTokens < 0 || completionTokens < 0 || totalTokens < 0
                || (long) promptTokens + (long) completionTokens != (long) totalTokens) {
            throw new IllegalArgumentException("Invalid token counts: must be non-negative and prompt + completion == total");
        }
        var actual = new RoundRecord(round, null, ProviderOutcome.RESPONSE_OBSERVED, RoundStatus.ACTUAL,
                false, promptTokens, completionTokens, totalTokens, null);
        return tx.execute(status -> {
            if (!repository.lockOwnedJob(userId, jobId, operation)) return Optional.empty();
            repository.upsertRound(userId, jobId, operation, actual);
            return recomputeAndSave(userId, jobId, operation);
        });
    }

    public Optional<SummaryRecord> findSummary(long userId, UUID jobId) {
        return repository.findSummary(userId, jobId);
    }

    private Optional<SummaryRecord> recomputeAndSave(long userId, UUID jobId, Operation operation) {
        List<RoundRecord> rounds = repository.findRounds(userId, jobId);
        if (rounds.isEmpty()) return Optional.empty();
        SummaryRecord existing = repository.findSummary(userId, jobId).orElse(null);
        SummaryRecord next = aggregate(userId, jobId, operation, rounds, existing, () ->
                repository.findHistoricalActualAverage(userId, operation, jobId, sampleWindowDays, sampleLimit));
        repository.upsertSummary(next);
        LOG.info("event=focusbuddy_ai_job_usage jobId={} operation={} usageStatus={} actualPromptTokens={} "
                        + "actualCompletionTokens={} actualTotalTokens={} estimatedTotalTokens={} "
                        + "estimateBaselineTokens={} estimateSampleCount={} totalRounds={} actualRounds={} "
                        + "missingRounds={} replacedEstimate={}",
                next.jobId(), next.operation(), next.usageStatus(), next.actualPromptTokens(),
                next.actualCompletionTokens(), next.actualTotalTokens(), next.estimatedTotalTokens(),
                next.estimateBaselineTokens() == null ? "unavailable" : next.estimateBaselineTokens(),
                next.estimateSampleCount(), next.totalRounds(), next.actualRounds(), next.missingRounds(),
                next.estimateReplaced());
        return Optional.of(next);
    }

    static RoundRecord toRoundRecord(ModelCallLog.CallSummary call) {
        return toRoundRecord(call, null);
    }

    private static RoundRecord toRoundRecord(ModelCallLog.CallSummary call, Operation operation) {
        if (call == null || call.round() < 1 || call.round() > 20 || call.providerOutcome() == null) {
            throw new IllegalArgumentException("Valid ModelCallLog.CallSummary is required");
        }
        String model = sanitizeModel(call.model());
        String failure = call.failure() == null || call.failure() == Failure.NONE ? null : call.failure().name();
        if (call.providerOutcome() == ProviderOutcome.NOT_SENT) {
            return new RoundRecord(call.round(), model, ProviderOutcome.NOT_SENT, RoundStatus.NOT_SENT,
                    false, null, null, null, failure);
        }
        Integer prompt = validToken(call.promptTokens());
        Integer completion = validToken(call.completionTokens());
        Integer total = validToken(call.totalTokens());
        if (prompt != null && completion != null && total != null) {
            return new RoundRecord(call.round(), model, call.providerOutcome(), RoundStatus.ACTUAL,
                    false, prompt, completion, total, failure);
        }
        boolean estimable = (operation != Operation.AGENT_CHAT && call.providerOutcome() == ProviderOutcome.UNKNOWN)
                || (call.failure() != null && DISCONNECT_OR_TIMEOUT_FAILURES.contains(call.failure()));
        RoundStatus status = (prompt != null || completion != null || total != null)
                ? RoundStatus.PARTIAL : RoundStatus.MISSING;
        return new RoundRecord(call.round(), model, call.providerOutcome(), status,
                estimable, prompt, completion, total, failure);
    }

    static SummaryRecord aggregate(long userId, UUID jobId, Operation operation, List<RoundRecord> rounds,
                                   SummaryRecord existing,
                                   java.util.function.Supplier<Optional<HistoricalAverage>> historyLookup) {
        int totalRounds = rounds.size();
        int actualRounds = 0;
        int missingRounds = 0;
        int sentRounds = 0;
        boolean hasEstimableMissing = false;
        long promptSum = 0;
        long completionSum = 0;
        long totalSum = 0;
        for (RoundRecord r : rounds) {
            if (r.providerOutcome() != ProviderOutcome.NOT_SENT) sentRounds++;
            switch (r.usageStatus()) {
                case ACTUAL -> {
                    actualRounds++;
                    promptSum += r.promptTokens();
                    completionSum += r.completionTokens();
                    totalSum += r.totalTokens();
                }
                case PARTIAL -> {
                    // Deterministic partial accounting: include known total (or prompt+completion fallback) in actualTotal,
                    // keep counted in missingRounds until complete ACTUAL receipt replaces this round row.
                    missingRounds++;
                    if (r.estimableMissing()) hasEstimableMissing = true;
                    long p = r.promptTokens() == null ? 0 : r.promptTokens();
                    long c = r.completionTokens() == null ? 0 : r.completionTokens();
                    promptSum += p;
                    completionSum += c;
                    totalSum += r.totalTokens() != null ? r.totalTokens() : (p + c);
                }
                case MISSING -> {
                    missingRounds++;
                    if (r.estimableMissing()) hasEstimableMissing = true;
                }
                case NOT_SENT -> {
                    // Counted in totalRounds (preventing incomplete jobs from entering historical average), never estimated.
                }
            }
        }
        int actualPrompt = clampInt(promptSum);
        int actualCompletion = clampInt(completionSum);
        int actualTotal = clampInt(totalSum);

        boolean hadEstimateBefore = existing != null && existing.estimatedBefore();
        Integer frozenBaseline = existing == null ? null : existing.estimateBaselineTokens();
        int frozenSamples = existing == null ? 0 : existing.estimateSampleCount();

        if (sentRounds == 0) {
            return new SummaryRecord(jobId, userId, operation, SummaryStatus.NOT_SENT,
                    0, 0, 0, 0, null, 0, totalRounds, 0, 0, false, false);
        }
        if (missingRounds == 0 && actualRounds > 0) {
            return new SummaryRecord(jobId, userId, operation, SummaryStatus.ACTUAL,
                    actualPrompt, actualCompletion, actualTotal, 0,
                    hadEstimateBefore ? frozenBaseline : null,
                    hadEstimateBefore ? frozenSamples : 0,
                    totalRounds, actualRounds, 0,
                    hadEstimateBefore, hadEstimateBefore);
        }
        if (missingRounds > 0 && hasEstimableMissing) {
            if (frozenBaseline != null && frozenSamples > 0) {
                int estimated = Math.max(0, frozenBaseline - actualTotal);
                return new SummaryRecord(jobId, userId, operation, SummaryStatus.ESTIMATED,
                        actualPrompt, actualCompletion, actualTotal, estimated,
                        frozenBaseline, frozenSamples, totalRounds, actualRounds, missingRounds,
                        true, false);
            }
            var history = historyLookup.get();
            if (history.isPresent() && history.get().sampleCount() > 0) {
                int baseline = history.get().averageTotalTokens();
                int estimated = Math.max(0, baseline - actualTotal);
                return new SummaryRecord(jobId, userId, operation, SummaryStatus.ESTIMATED,
                        actualPrompt, actualCompletion, actualTotal, estimated,
                        baseline, history.get().sampleCount(), totalRounds, actualRounds, missingRounds,
                        true, false);
            }
            return new SummaryRecord(jobId, userId, operation, SummaryStatus.UNKNOWN,
                    actualPrompt, actualCompletion, actualTotal, 0,
                    null, 0, totalRounds, actualRounds, missingRounds,
                    false, false);
        }
        // Remaining missing rounds are non-estimable (e.g., HTTP 429 or late actual resolved all estimable rounds).
        return new SummaryRecord(jobId, userId, operation, SummaryStatus.UNKNOWN,
                actualPrompt, actualCompletion, actualTotal, 0,
                hadEstimateBefore ? frozenBaseline : null,
                hadEstimateBefore ? frozenSamples : 0,
                totalRounds, actualRounds, missingRounds,
                hadEstimateBefore, hadEstimateBefore);
    }

    private static Integer validToken(Integer value) {
        return value != null && value >= 0 ? value : null;
    }

    private static String sanitizeModel(String model) {
        if (model == null || "unavailable".equals(model)) return null;
        return model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,79}") ? model : null;
    }

    private static int clampInt(long value) {
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, value);
    }
}
