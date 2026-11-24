package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskSuggestionJobRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskSuggestionJobRepository.Job;
import com.sharkat.aiagent.focusbuddy.repository.TaskSuggestionJobRepository.Execution;
import com.sharkat.aiagent.focusbuddy.redis.TaskSuggestionInflightStore;
import com.sharkat.aiagent.focusbuddy.redis.TaskSuggestionInflightStore.Marker;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status.*;
import static com.sharkat.aiagent.focusbuddy.service.TaskSuggestionJobService.RequestFailure.Reason.*;

public final class TaskSuggestionJobService {
    private static final long PENDING_GENERATION = 0;
    private static final int REQUEST_DIGEST_VERSION = 2;
    private static final long SEND_MARGIN_MILLIS = 500;
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskSuggestionJobRepository jobs;
    private final TransactionTemplate transactions;
    private final TaskSuggestionAdmission admission;
    private final TaskSuggestionService suggestions;
    private final TaskSuggestionInflightStore inflight;
    private final ArrayNode provider;
    private final ObjectMapper json;

    TaskSuggestionJobService(CurrentUserProvider identity, AppUserRepository users, TaskSuggestionJobRepository jobs,
            TransactionTemplate transactions, TaskSuggestionAdmission admission, TaskSuggestionService suggestions,
            TaskSuggestionInflightStore inflight, ArrayNode provider, ObjectMapper json) {
        this.identity = identity;
        this.users = users;
        this.jobs = jobs;
        this.transactions = transactions;
        this.admission = admission;
        this.suggestions = suggestions;
        this.inflight = inflight;
        this.provider = provider;
        this.json = json;
    }

    public TaskSuggestionJobResponse submit(UUID requestId, TaskSuggestionJobRequest request) {
        long userId = activeUser();
        byte[] inputDigest = sha256(json.createArrayNode().add("task-suggestion-input:v1").add(userId)
                .add("TASK_SUGGESTION").add(request.description()).add(provider).toString());
        byte[] requestDigest = sha256(json.createArrayNode().add("task-suggestion-request:v2")
                .add(request.description()).add(request.forceNew()).toString());
        UUID hint = inflight.findHint(userId, requestId, inputDigest, !request.forceNew());
        var registration = transactions.execute(tx -> register(userId, requestId, request, requestDigest, inputDigest, hint));
        if (registration.start() == Start.REPLAY) return findOwned(userId, requestId);
        return execute(userId, requestId, request, inputDigest, registration);
    }

    public TaskSuggestionJobResponse find(UUID requestId) {
        return findOwned(activeUser(), requestId);
    }

    private Registration register(long userId, UUID requestId, TaskSuggestionJobRequest request, byte[] requestDigest,
                                  byte[] inputDigest, UUID hint) {
        if (users.findActiveByIdForNoKeyUpdate(userId).isEmpty()) throw new RequestFailure(FORBIDDEN);
        var previous = jobs.find(userId, requestId);
        if (previous.isPresent()) {
            var stored = previous.get();
            byte[] digest = stored.digestVersion() == 1
                    ? sha256("TASK_SUGGESTION:v1\n" + request.description()) : requestDigest;
            if ((stored.digestVersion() == 1 && request.forceNew()) || !MessageDigest.isEqual(digest, stored.digest())) {
                throw new RequestFailure(CONFLICT);
            }
            return resumeIfSafe(userId, stored.execution(), inputDigest);
        }
        if (!request.forceNew()) {
            var active = jobs.findActive(userId, inputDigest, hint);
            if (active.isPresent()) {
                var job = active.get();
                jobs.attach(userId, requestId, job.id(), REQUEST_DIGEST_VERSION, requestDigest);
                return resumeIfSafe(userId, job, inputDigest);
            }
        }
        UUID jobId = UUID.randomUUID();
        jobs.insert(userId, jobId, inputDigest, !request.forceNew());
        jobs.attach(userId, requestId, jobId, REQUEST_DIGEST_VERSION, requestDigest);
        return new Registration(jobId, 1, Start.NEW);
    }

    private Registration resumeIfSafe(long userId, Execution job, byte[] inputDigest) {
        if (job.canTakeOver() && MessageDigest.isEqual(inputDigest, job.inputDigest())
                && jobs.takeOver(userId, job.id(), job.generation(), inputDigest)) {
            return new Registration(job.id(), job.generation() + 1, Start.TAKEOVER);
        }
        return new Registration(job.id(), job.generation(), Start.REPLAY);
    }

    private TaskSuggestionJobResponse execute(long userId, UUID requestId, TaskSuggestionJobRequest request,
                                              byte[] inputDigest, Registration registration) {
        UUID jobId = registration.jobId();
        long generation = registration.generation();
        if (registration.start() == Start.NEW) {
            ErrorCode denied = deniedReason(userId, jobId);
            if (denied != null) {
                reject(userId, jobId, denied);
                return findOwned(userId, requestId);
            }
        }
        var marker = inflight.marker(userId, requestId, inputDigest, !request.forceNew(), jobId, generation);
        var markerAttempted = new AtomicBoolean();
        try {
            TaskSuggestion result = suggestions.suggest(request.description(), jobId,
                    () -> prepare(userId, registration, marker, markerAttempted));
            String resultJson = encode(result);
            if (!Boolean.TRUE.equals(transactions.execute(tx -> jobs.succeed(userId, jobId, generation, resultJson)))) {
                throw new NotClaimed();
            }
        } catch (NotClaimed ignored) {
            // Read current state without asking the model or restoring ownership to this execution.
        } catch (TaskSuggestionException failure) {
            if (failure.reason() == TaskSuggestionException.Reason.MODEL_BUSY) {
                if (registration.start() == Start.NEW) {
                    reject(userId, jobId, ErrorCode.MODEL_BUSY);
                } else {
                    transactions.execute(tx -> jobs.failUnsent(userId, jobId, generation, ErrorCode.MODEL_BUSY));
                }
            } else {
                ErrorCode code = modelFailure(failure);
                transactions.executeWithoutResult(tx -> {
                    // A cancelled handoff can race the worker's initial claim.
                    if (registration.start() == Start.NEW && jobs.reject(userId, jobId, ErrorCode.ADMISSION_UNAVAILABLE)) return;
                    if (code == ErrorCode.MODEL_NOT_SENT && jobs.failUnsent(userId, jobId, generation, code)) return;
                    jobs.fail(userId, jobId, generation, code);
                });
            }
        } catch (DataAccessException | TransactionException failure) {
            // A lost commit acknowledgement can still leave a durable result. Never dispatch again here.
            var stored = jobs.find(userId, requestId);
            if (stored.isEmpty() || stored.get().execution().status() != SUCCEEDED) throw failure;
        }
        var current = findOwned(userId, requestId);
        if (markerAttempted.get() && current.status() != PENDING && current.status() != RUNNING) inflight.release(marker);
        return current;
    }

    private ErrorCode deniedReason(long userId, UUID jobId) {
        try {
            return admission.authorize(userId, jobId) == TaskSuggestionAdmission.Decision.ALLOW
                    ? null : ErrorCode.ADMISSION_DENIED;
        } catch (RuntimeException failure) {
            return ErrorCode.ADMISSION_UNAVAILABLE;
        }
    }

    private void claim(long userId, UUID jobId) {
        boolean claimed = Boolean.TRUE.equals(transactions.execute(tx -> {
            if (users.findActiveByIdForShare(userId).isEmpty()) {
                jobs.reject(userId, jobId, ErrorCode.ADMISSION_DENIED);
                return false;
            }
            return jobs.claim(userId, jobId, PENDING_GENERATION);
        }));
        if (!claimed) throw new NotClaimed();
    }

    private TaskSuggestionService.DispatchPermit prepare(long userId, Registration registration,
                                                          Marker marker, AtomicBoolean markerAttempted) {
        UUID jobId = registration.jobId();
        long generation = registration.generation();
        if (registration.start() == Start.NEW) claim(userId, jobId);
        markerAttempted.set(true);
        inflight.tryMark(marker);
        // Anchor before even entering the transaction to discount its round-trip and commit latency.
        long startedNanos = System.nanoTime();
        var lease = transactions.execute(tx -> {
            if (users.findActiveByIdForShare(userId).isEmpty()) {
                jobs.failUnsent(userId, jobId, generation, ErrorCode.MODEL_NOT_SENT);
                return java.util.Optional.<Long>empty();
            }
            return jobs.recordSendIntentAndRenew(userId, jobId, generation);
        });
        if (lease.isEmpty()) throw new NotClaimed();
        long sendBefore = startedNanos + TimeUnit.MILLISECONDS.toNanos(lease.get() - SEND_MARGIN_MILLIS);
        inflight.renew(marker);
        return new TaskSuggestionService.DispatchPermit(sendBefore);
    }

    private void reject(long userId, UUID jobId, ErrorCode error) {
        transactions.executeWithoutResult(tx -> jobs.reject(userId, jobId, error));
    }

    private TaskSuggestionJobResponse findOwned(long userId, UUID requestId) {
        var job = load(userId, requestId);
        if (job.abandoned() && !job.execution().canTakeOver()) {
            var abandoned = job.execution();
            transactions.executeWithoutResult(tx -> jobs.settleAbandoned(userId, abandoned));
            job = load(userId, requestId);
        }
        if (job.expired()) throw new RequestFailure(EXPIRED);
        return new TaskSuggestionJobResponse(requestId, job.execution().id(), job.execution().status(),
                decode(job.resultJson()), job.error());
    }

    private Job load(long userId, UUID requestId) {
        return jobs.find(userId, requestId).orElseThrow(() -> new RequestFailure(NOT_FOUND));
    }

    private long activeUser() {
        var user = identity.currentUser();
        if (user == null || user.status() != UserStatus.ACTIVE) throw new RequestFailure(FORBIDDEN);
        return user.id();
    }

    private String encode(TaskSuggestion suggestion) {
        try {
            return json.writeValueAsString(suggestion);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to serialize validated task suggestion");
        }
    }

    private TaskSuggestion decode(String resultJson) {
        if (resultJson == null) return null;
        try {
            return json.readValue(resultJson, TaskSuggestion.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored task suggestion");
        }
    }

    private static ErrorCode modelFailure(TaskSuggestionException failure) {
        if (failure.reason() == TaskSuggestionException.Reason.INVALID_MODEL_OUTPUT) return ErrorCode.INVALID_MODEL_OUTPUT;
        if (failure.providerOutcome() == ProviderOutcome.UNKNOWN) return ErrorCode.PROVIDER_OUTCOME_UNKNOWN;
        if (failure.providerOutcome() == ProviderOutcome.NOT_SENT) return ErrorCode.MODEL_NOT_SENT;
        return failure.reason() == TaskSuggestionException.Reason.MODEL_TIMEOUT
                ? ErrorCode.MODEL_TIMEOUT : ErrorCode.MODEL_UNAVAILABLE;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private enum Start { NEW, TAKEOVER, REPLAY }
    private record Registration(UUID jobId, long generation, Start start) {}
    private static final class NotClaimed extends RuntimeException {}

    public static final class RequestFailure extends RuntimeException {
        public enum Reason { FORBIDDEN, CONFLICT, NOT_FOUND, EXPIRED }

        private final Reason reason;

        RequestFailure(Reason reason) { this.reason = reason; }

        public Reason reason() { return reason; }
    }
}
