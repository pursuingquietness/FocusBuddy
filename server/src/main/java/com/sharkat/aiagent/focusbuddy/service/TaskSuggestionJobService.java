package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskSuggestionJobRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskSuggestionJobRepository.Job;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

import static com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status.*;
import static com.sharkat.aiagent.focusbuddy.service.TaskSuggestionJobService.RequestFailure.Reason.*;

public final class TaskSuggestionJobService {
    private static final long PENDING_GENERATION = 0;
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskSuggestionJobRepository jobs;
    private final TransactionTemplate transactions;
    private final TaskSuggestionAdmission admission;
    private final TaskSuggestionService suggestions;
    private final ObjectMapper json;

    TaskSuggestionJobService(CurrentUserProvider identity, AppUserRepository users, TaskSuggestionJobRepository jobs,
            TransactionTemplate transactions, TaskSuggestionAdmission admission, TaskSuggestionService suggestions,
            ObjectMapper json) {
        this.identity = identity;
        this.users = users;
        this.jobs = jobs;
        this.transactions = transactions;
        this.admission = admission;
        this.suggestions = suggestions;
        this.json = json;
    }

    public TaskSuggestionJobResponse submit(UUID requestId, TaskSuggestionRequest request) {
        long userId = activeUser();
        byte[] digest = digest(request);
        var registration = transactions.execute(tx -> {
            if (users.findActiveByIdForNoKeyUpdate(userId).isEmpty()) throw new RequestFailure(FORBIDDEN);
            var previous = jobs.find(userId, requestId);
            if (previous.isPresent()) {
                var job = previous.get();
                if (!MessageDigest.isEqual(digest, job.digest())) throw new RequestFailure(CONFLICT);
                return new Registration(job.id(), false);
            }
            UUID jobId = UUID.randomUUID();
            jobs.insert(userId, requestId, jobId, digest);
            return new Registration(jobId, true);
        });
        if (registration.created()) execute(userId, requestId, registration.jobId(), request.description());
        return findOwned(userId, requestId);
    }

    public TaskSuggestionJobResponse find(UUID requestId) {
        return findOwned(activeUser(), requestId);
    }

    private void execute(long userId, UUID requestId, UUID jobId, String description) {
        // Only the request that committed the registration can reach admission or start a worker.
        ErrorCode denied = deniedReason(userId, jobId);
        if (denied != null) {
            reject(userId, jobId, denied);
            return;
        }
        try {
            TaskSuggestion result = suggestions.suggest(description, jobId, () -> claim(userId, jobId));
            String resultJson = encode(result);
            transactions.executeWithoutResult(tx -> jobs.succeed(userId, jobId, PENDING_GENERATION + 1, resultJson));
        } catch (NotClaimed ignored) {
            // Read the already-settled row, or settle the expired PENDING row, without calling the model.
        } catch (TaskSuggestionException failure) {
            if (failure.reason() == TaskSuggestionException.Reason.MODEL_BUSY) {
                reject(userId, jobId, ErrorCode.MODEL_BUSY);
                return;
            }
            ErrorCode code = modelFailure(failure);
            transactions.executeWithoutResult(tx -> {
                // A cancelled handoff can race the worker's claim.
                if (!jobs.reject(userId, jobId, ErrorCode.ADMISSION_UNAVAILABLE)) {
                    jobs.fail(userId, jobId, PENDING_GENERATION + 1, code);
                }
            });
        } catch (DataAccessException | TransactionException failure) {
            // A lost commit acknowledgement can still leave a durable result. Never dispatch again here.
            var stored = jobs.find(userId, requestId);
            if (stored.isEmpty() || stored.get().status() != SUCCEEDED) throw failure;
        }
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

    private void reject(long userId, UUID jobId, ErrorCode error) {
        transactions.executeWithoutResult(tx -> jobs.reject(userId, jobId, error));
    }

    private TaskSuggestionJobResponse findOwned(long userId, UUID requestId) {
        var job = load(userId, requestId);
        if (job.abandoned()) {
            Job abandoned = job;
            transactions.executeWithoutResult(tx -> jobs.settleAbandoned(userId, abandoned));
            job = load(userId, requestId);
        }
        if (job.expired()) throw new RequestFailure(EXPIRED);
        return new TaskSuggestionJobResponse(requestId, job.id(), job.status(), decode(job.resultJson()), job.error());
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

    private static byte[] digest(TaskSuggestionRequest request) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(
                    ("TASK_SUGGESTION:v1\n" + request.description()).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private record Registration(UUID jobId, boolean created) {}
    private static final class NotClaimed extends RuntimeException {}

    public static final class RequestFailure extends RuntimeException {
        public enum Reason { FORBIDDEN, CONFLICT, NOT_FOUND, EXPIRED }

        private final Reason reason;

        RequestFailure(Reason reason) { this.reason = reason; }

        public Reason reason() { return reason; }
    }
}
