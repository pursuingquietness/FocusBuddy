package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;
import com.sharkat.aiagent.focusbuddy.redis.AiJobInflightStore;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Execution;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Job;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** The database owns execution rights. Only call Redis between transactions. */
public final class AiJobCoordinator {
    private static final int REQUEST_DIGEST_VERSION = 2;
    private static final long SEND_MARGIN_MILLIS = 500;
    private final AiJobRepository jobs;
    private final AppUserRepository users;
    private final AiJobInflightStore inflight;
    private final AiJobAdmission admission;
    private final TransactionTemplate tx;
    private final Duration claimTtl;

    AiJobCoordinator(AiJobRepository jobs, AppUserRepository users, AiJobInflightStore inflight,
                     AiJobAdmission admission, TransactionTemplate tx, Duration claimTtl) {
        if (claimTtl == null || claimTtl.toMillis() < 1000 || claimTtl.compareTo(Duration.ofSeconds(60)) > 0) {
            throw new IllegalArgumentException("Invalid admission claim TTL: must be between 1s and 60s");
        }
        this.jobs = jobs;
        this.users = users;
        this.inflight = inflight;
        this.admission = admission;
        this.tx = tx;
        this.claimTtl = Duration.ofMillis(claimTtl.toMillis());
    }

    public UUID findHint(long userId, UUID requestId, byte[] inputDigest, boolean coalescible) {
        return inflight.findHint(userId, requestId, inputDigest, coalescible);
    }

    /** The caller holds the owner row lock in the registration transaction. */
    public Registration register(Request request, UUID hint) {
        return register(request, hint, null);
    }

    public Registration registerAgent(Request request, UUID conversationId) {
        if (request.operation() != Operation.AGENT_CHAT || !request.forceNew() || conversationId == null) {
            throw new IllegalArgumentException("Invalid Agent registration");
        }
        return register(request, null, conversationId);
    }

    private Registration register(Request request, UUID hint, UUID conversationId) {
        if (!request.forceNew()) {
            var active = jobs.findActive(request.userId(), request.operation(), request.inputDigest(), hint);
            if (active.isPresent()) {
                if (active.get().pendingExpired()) {
                    jobs.settleAbandoned(request.userId(), active.get());
                } else {
                    attach(request, active.get().id());
                    return resumeIfSafe(request.userId(), active.get(), request.inputDigest());
                }
            }
        }
        UUID job = UUID.randomUUID();
        UUID claimOwner = UUID.randomUUID();
        if (conversationId == null) {
            jobs.insert(request.userId(), job, request.operation(), request.inputDigest(), !request.forceNew(),
                    request.date(), request.feedbackEventId(), true);
        } else {
            jobs.insertAgent(request.userId(), job, request.inputDigest(), conversationId);
        }
        jobs.insertUserAdmissionClaim(request.userId(), job, request.operation(), claimOwner, claimTtl);
        attach(request, job);
        return new Registration(job, 1, Start.NEW, claimOwner);
    }

    private void attach(Request request, UUID job) {
        if (!jobs.attach(request.userId(), request.requestId(), job, request.operation(),
                REQUEST_DIGEST_VERSION, request.requestDigest())) throw new RequestKeyUnavailable();
    }

    public Registration resumeIfSafe(long userId, Execution job, byte[] inputDigest) {
        if (job.canTakeOver() && MessageDigest.isEqual(inputDigest, job.inputDigest())
                && jobs.takeOver(userId, job.id(), job.generation(), inputDigest)) {
            return new Registration(job.id(), job.generation() + 1, Start.TAKEOVER, null);
        }
        return new Registration(job.id(), job.generation(), Start.REPLAY, null);
    }

    public Optional<Job> current(long userId, UUID requestId, Operation operation) {
        var current = jobs.find(userId, requestId).filter(job -> job.operation() == operation);
        if (current.isPresent() && current.get().abandoned() && !current.get().execution().canTakeOver()) {
            var execution = current.get().execution();
            tx.executeWithoutResult(status -> jobs.settleAbandoned(userId, execution));
            return jobs.find(userId, requestId).filter(job -> job.operation() == operation);
        }
        return current;
    }

    public Attempt attempt(Request request, Registration registration) {
        var marker = inflight.marker(request.userId(), request.requestId(), request.inputDigest(), !request.forceNew(),
                registration.jobId(), registration.generation());
        return new Attempt(marker, new AtomicBoolean());
    }

    public boolean admit(Request request, Registration registration) {
        if (registration.start() != Start.NEW) return true;
        AiJobAdmission.Result outcome;
        try {
            outcome = admission.evaluate(request.userId(), registration.jobId());
            if (outcome == null || outcome.decision() == null) outcome = AiJobAdmission.Result.unavailable();
        } catch (RuntimeException unavailable) {
            outcome = AiJobAdmission.Result.unavailable();
        }
        if (outcome.decision() == AiJobAdmission.Decision.ALLOW) {
            String runId = outcome.redisRunId();
            boolean approved = Boolean.TRUE.equals(tx.execute(status ->
                    jobs.approveUserAdmission(request.userId(), registration.jobId(), registration.claimOwner(), runId)));
            if (approved) return true;
            tx.executeWithoutResult(status -> jobs.settleAbandoned(request.userId(),
                    new Execution(registration.jobId(), Status.PENDING, 0, request.inputDigest(), false, false, true)));
            return false;
        }
        ErrorCode denied = switch (outcome.decision()) {
            case RATE_LIMITED -> ErrorCode.USER_RATE_LIMITED;
            case DENY -> ErrorCode.ADMISSION_DENIED;
            case UNAVAILABLE -> ErrorCode.ADMISSION_UNAVAILABLE;
            case ALLOW -> throw new IllegalStateException();
        };
        tx.executeWithoutResult(status ->
                jobs.rejectUserAdmission(request.userId(), registration.jobId(), registration.claimOwner(), denied));
        return false;
    }

    public void reject(long userId, UUID jobId, ErrorCode error) {
        tx.executeWithoutResult(status -> jobs.reject(userId, jobId, error));
    }

    public DispatchPermit prepare(long userId, Registration registration, Attempt attempt) {
        UUID jobId = registration.jobId();
        long generation = registration.generation();
        if (registration.start() == Start.NEW) {
            boolean claimed = Boolean.TRUE.equals(tx.execute(status -> {
                if (users.findActiveByIdForShare(userId).isEmpty()) {
                    jobs.reject(userId, jobId, ErrorCode.ADMISSION_DENIED);
                    return false;
                }
                return jobs.claim(userId, jobId, 0);
            }));
            if (!claimed) throw new NotClaimed();
        }
        attempt.started().set(true);
        inflight.tryMark(attempt.marker());
        long startedNanos = System.nanoTime();
        var lease = tx.execute(status -> {
            if (users.findActiveByIdForShare(userId).isEmpty()) {
                jobs.failUnsent(userId, jobId, generation, ErrorCode.MODEL_NOT_SENT);
                return Optional.<Long>empty();
            }
            return jobs.recordSendIntentAndRenew(userId, jobId, generation);
        });
        if (lease.isEmpty()) throw new NotClaimed();
        long deadline = startedNanos + TimeUnit.MILLISECONDS.toNanos(lease.get() - SEND_MARGIN_MILLIS);
        inflight.renew(attempt.marker());
        return new DispatchPermit(deadline);
    }

    public void startAgent(long userId, Registration registration, Attempt attempt) {
        boolean claimed = Boolean.TRUE.equals(tx.execute(status -> {
            if (users.findActiveByIdForShare(userId).isEmpty()) {
                jobs.reject(userId, registration.jobId(), ErrorCode.ADMISSION_DENIED);
                return false;
            }
            return jobs.claim(userId, registration.jobId(), 0);
        }));
        if (!claimed) throw new NotClaimed();
        attempt.started().set(true);
        inflight.tryMark(attempt.marker());
    }

    public DispatchPermit prepareAgent(long userId, Registration registration) {
        long startedNanos = System.nanoTime();
        Optional<Long> lease = tx.execute(status -> {
            if (users.findActiveByIdForShare(userId).isEmpty()) return Optional.empty();
            if (jobs.lockAgentRun(userId, registration.jobId(), registration.generation())
                    .filter(run -> !run.expired()).isEmpty()) return Optional.empty();
            return jobs.renewAgentSendIntent(userId, registration.jobId(), registration.generation());
        });
        if (lease.isEmpty()) throw new NotClaimed();
        return new DispatchPermit(startedNanos + TimeUnit.MILLISECONDS.toNanos(lease.get() - SEND_MARGIN_MILLIS));
    }

    public void release(Attempt attempt) {
        if (attempt.started().get()) inflight.release(attempt.marker());
    }

    public static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    public enum Start { NEW, TAKEOVER, REPLAY }
    public record Registration(UUID jobId, long generation, Start start, UUID claimOwner) {
        public Registration(UUID jobId, long generation, Start start) {
            this(jobId, generation, start, null);
        }
    }
    public record Request(long userId, UUID requestId, Operation operation, byte[] requestDigest, byte[] inputDigest,
                          boolean forceNew, LocalDate date, Long feedbackEventId) {}
    public record Attempt(AiJobInflightStore.Marker marker, AtomicBoolean started) {}
    public record DispatchPermit(long sendBeforeNanos) {}
    public static final class NotClaimed extends RuntimeException {}
    public static final class RequestKeyUnavailable extends RuntimeException {}
}
