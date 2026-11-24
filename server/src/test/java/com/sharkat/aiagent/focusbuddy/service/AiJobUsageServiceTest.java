package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.CallSummary;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.Failure;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.HistoricalAverage;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.RoundRecord;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.RoundStatus;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.SummaryRecord;
import com.sharkat.aiagent.focusbuddy.repository.AiJobUsageRepository.SummaryStatus;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AiJobUsageServiceTest {
    private static final UUID JOB_ID = UUID.randomUUID();

    @Test
    void classifiesNotSentActualPartialMissingAndEstimableFlagsDeterministically() {
        var notSent = AiJobUsageService.toRoundRecord(new CallSummary(
                1, "qwen3.8-flash", ProviderOutcome.NOT_SENT, Failure.WORKER_REJECTED, null, null, null, "unknown"));
        assertThat(notSent.usageStatus()).isEqualTo(RoundStatus.NOT_SENT);
        assertThat(notSent.estimableMissing()).isFalse();

        var actual = AiJobUsageService.toRoundRecord(new CallSummary(
                1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE, 100, 50, 150, "reported"));
        assertThat(actual.usageStatus()).isEqualTo(RoundStatus.ACTUAL);
        assertThat(actual.estimableMissing()).isFalse();

        var httpRateLimited = AiJobUsageService.toRoundRecord(new CallSummary(
                1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.HTTP_RATE_LIMITED, null, null, null, "unknown"));
        assertThat(httpRateLimited.usageStatus()).isEqualTo(RoundStatus.MISSING);
        assertThat(httpRateLimited.estimableMissing()).isFalse();

        var timeoutMissing = AiJobUsageService.toRoundRecord(new CallSummary(
                1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.READ_IDLE_TIMEOUT, null, null, null, "unknown"));
        assertThat(timeoutMissing.usageStatus()).isEqualTo(RoundStatus.MISSING);
        assertThat(timeoutMissing.estimableMissing()).isTrue();

        var partialPromptOnly = AiJobUsageService.toRoundRecord(new CallSummary(
                1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, 120, null, null, "partial"));
        assertThat(partialPromptOnly.usageStatus()).isEqualTo(RoundStatus.PARTIAL);
        assertThat(partialPromptOnly.estimableMissing()).isTrue();

        var partialTotalOnly = AiJobUsageService.toRoundRecord(new CallSummary(
                1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, Failure.UPSTREAM_DISCONNECT, null, null, 180, "partial"));
        assertThat(partialTotalOnly.usageStatus()).isEqualTo(RoundStatus.PARTIAL);
        assertThat(partialTotalOnly.estimableMissing()).isTrue();
    }

    @Test
    void aggregatesPartialRoundsClampsAtZeroAndTransitionsEstimatedToUnknownCleanly() {
        var partialPrompt = new RoundRecord(1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, RoundStatus.PARTIAL,
                true, 120, null, null, "UPSTREAM_DISCONNECT");
        var est1 = AiJobUsageService.aggregate(7L, JOB_ID, Operation.TASK_SUGGESTION, List.of(partialPrompt), null,
                () -> Optional.of(new HistoricalAverage(500, 3)));
        assertThat(est1.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(est1.actualPromptTokens()).isEqualTo(120);
        assertThat(est1.actualTotalTokens()).isEqualTo(120);
        assertThat(est1.estimatedTotalTokens()).isEqualTo(380);
        assertThat(est1.missingRounds()).isEqualTo(1);
        assertThat(est1.actualRounds()).isZero();

        // Only total_tokens known on a PARTIAL round uses total_tokens without double-counting when replaced later.
        var partialTotal = new RoundRecord(1, "qwen3.8-flash", ProviderOutcome.UNKNOWN, RoundStatus.PARTIAL,
                true, null, null, 180, "UPSTREAM_DISCONNECT");
        var est2 = AiJobUsageService.aggregate(7L, JOB_ID, Operation.TASK_SUGGESTION, List.of(partialTotal), null,
                () -> Optional.of(new HistoricalAverage(500, 3)));
        assertThat(est2.actualTotalTokens()).isEqualTo(180);
        assertThat(est2.estimatedTotalTokens()).isEqualTo(320);

        // Known actual exceeds history average -> estimated clamps at 0.
        var largeActual = new RoundRecord(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, RoundStatus.ACTUAL,
                false, 600, 600, 1200, null);
        var disconnectRound = new RoundRecord(2, "qwen3.8-flash", ProviderOutcome.UNKNOWN, RoundStatus.MISSING,
                true, null, null, null, "UPSTREAM_DISCONNECT");
        var clamped = AiJobUsageService.aggregate(7L, JOB_ID, Operation.TASK_SUGGESTION,
                List.of(largeActual, disconnectRound), null, () -> Optional.of(new HistoricalAverage(1000, 4)));
        assertThat(clamped.usageStatus()).isEqualTo(SummaryStatus.ESTIMATED);
        assertThat(clamped.actualTotalTokens()).isEqualTo(1200);
        assertThat(clamped.estimatedTotalTokens()).isZero();

        // Repeated finalize reuses frozen baseline without querying history again.
        var historyCalls = new AtomicInteger();
        var reFinalized = AiJobUsageService.aggregate(7L, JOB_ID, Operation.TASK_SUGGESTION,
                List.of(largeActual, disconnectRound), clamped, () -> {
                    historyCalls.incrementAndGet();
                    return Optional.of(new HistoricalAverage(9999, 10));
                });
        assertThat(historyCalls).hasValue(0);
        assertThat(reFinalized.estimateBaselineTokens()).isEqualTo(1000);

        // Mixed multi-round: ESTIMATED -> UNKNOWN when estimable round gets late actual while non-estimable round remains.
        var nonEstimableMissing = new RoundRecord(2, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, RoundStatus.MISSING,
                false, null, null, null, "HTTP_RATE_LIMITED");
        var round3Actual = new RoundRecord(3, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, RoundStatus.ACTUAL,
                false, 200, 300, 500, null);
        var priorEstimated = new SummaryRecord(JOB_ID, 7L, Operation.TASK_SUGGESTION, SummaryStatus.ESTIMATED,
                200, 0, 200, 800, 1000, 2, 3, 1, 2, true, false);
        var transitioned = AiJobUsageService.aggregate(7L, JOB_ID, Operation.TASK_SUGGESTION,
                List.of(new RoundRecord(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, RoundStatus.ACTUAL,
                        false, 100, 100, 200, null), nonEstimableMissing, round3Actual),
                priorEstimated, Optional::empty);
        assertThat(transitioned.usageStatus()).isEqualTo(SummaryStatus.UNKNOWN);
        assertThat(transitioned.actualTotalTokens()).isEqualTo(700);
        assertThat(transitioned.estimatedTotalTokens()).isZero();
        assertThat(transitioned.estimatedBefore()).isTrue();
        assertThat(transitioned.estimateReplaced()).isTrue();
        assertThat(transitioned.estimateBaselineTokens()).isEqualTo(1000);
        assertThat(transitioned.estimateSampleCount()).isEqualTo(2);
    }

    @Test
    void rejectsInvalidLateReceiptsAndInvalidBoundsAndObserveSafelySwallowsStorageErrors() {
        var repo = mock(AiJobUsageRepository.class);
        var tx = mock(TransactionTemplate.class);
        assertThatIllegalArgumentException().isThrownBy(() -> new AiJobUsageService(repo, tx, 0, 20));
        assertThatIllegalArgumentException().isThrownBy(() -> new AiJobUsageService(repo, tx, 366, 20));
        assertThatIllegalArgumentException().isThrownBy(() -> new AiJobUsageService(repo, tx, 30, 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new AiJobUsageService(repo, tx, 30, 101));

        var service = new AiJobUsageService(repo, tx, 30, 20);
        assertThatIllegalArgumentException().isThrownBy(() ->
                service.recordLateActualUsage(1L, JOB_ID, Operation.TASK_SUGGESTION, 0, 10, 10, 20));
        assertThatIllegalArgumentException().isThrownBy(() ->
                service.recordLateActualUsage(1L, JOB_ID, Operation.TASK_SUGGESTION, 21, 10, 10, 20));
        assertThatIllegalArgumentException().isThrownBy(() ->
                service.recordLateActualUsage(1L, JOB_ID, Operation.TASK_SUGGESTION, 1, -1, 10, 9));
        assertThatIllegalArgumentException().isThrownBy(() ->
                service.recordLateActualUsage(1L, JOB_ID, Operation.TASK_SUGGESTION, 1, 10, 20, 31));
        assertThatIllegalArgumentException().isThrownBy(() ->
                service.recordLateActualUsage(1L, JOB_ID, Operation.TASK_SUGGESTION, 1, Integer.MAX_VALUE, 1, Integer.MAX_VALUE));
        verifyNoInteractions(tx, repo);

        when(tx.execute(any())).thenThrow(new DataAccessResourceFailureException("simulated outage"));
        var summary = new CallSummary(1, "qwen3.8-flash", ProviderOutcome.RESPONSE_OBSERVED, Failure.NONE,
                10, 20, 30, "reported");
        service.observeSafely(1L, JOB_ID, Operation.TASK_SUGGESTION, summary);
        verify(tx, times(1)).execute(any());

        // Verify ModelCallLog.summary() exposes safe allowlisted metadata without throwing.
        var log = ModelCallLog.start(ModelCallLog.EntryPoint.TASK_SUGGESTION, JOB_ID.toString(), 1, ModelCallLog.Mode.SYNC);
        log.model("qwen3.8-flash");
        log.failed(Failure.WORKER_REJECTED, new RuntimeException("saturated"));
        var snap = log.summary();
        assertThat(snap.round()).isEqualTo(1);
        assertThat(snap.model()).isEqualTo("qwen3.8-flash");
        assertThat(snap.providerOutcome()).isEqualTo(ProviderOutcome.NOT_SENT);
        assertThat(snap.failure()).isEqualTo(Failure.WORKER_REJECTED);
        assertThat(snap.usageStatus()).isEqualTo("unknown");
    }
}
