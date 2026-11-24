package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.NotClaimed;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Registration;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Request;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Start;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status.*;
import static com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation.TASK_SUGGESTION;
import static com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.sha256;
import static com.sharkat.aiagent.focusbuddy.service.TaskSuggestionJobService.RequestFailure.Reason.*;

public final class TaskSuggestionJobService {
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final AiJobRepository jobs;
    private final TransactionTemplate transactions;
    private final AiJobCoordinator coordinator;
    private final TaskSuggestionService suggestions;
    private final AiJobUsageService usage;
    private final ArrayNode provider;
    private final ObjectMapper json;

    TaskSuggestionJobService(CurrentUserProvider identity, AppUserRepository users, AiJobRepository jobs,
            TransactionTemplate transactions, AiJobCoordinator coordinator, TaskSuggestionService suggestions,
            AiJobUsageService usage, ArrayNode provider, ObjectMapper json) {
        this.identity = identity;
        this.users = users;
        this.jobs = jobs;
        this.transactions = transactions;
        this.coordinator = coordinator;
        this.suggestions = suggestions;
        this.usage = usage;
        this.provider = provider;
        this.json = json;
    }

    public TaskSuggestionJobResponse submit(UUID requestId, TaskSuggestionJobRequest request) {
        long userId = activeUser();
        byte[] inputDigest = sha256(json.createArrayNode().add("task-suggestion-input:v1").add(userId)
                .add("TASK_SUGGESTION").add(request.description()).add(provider).toString());
        byte[] requestDigest = sha256(json.createArrayNode().add("task-suggestion-request:v2")
                .add(request.description()).add(request.forceNew()).toString());
        var jobRequest = new Request(userId, requestId, TASK_SUGGESTION, requestDigest, inputDigest,
                request.forceNew(), null, null);
        UUID hint = coordinator.findHint(userId, requestId, inputDigest, !request.forceNew());
        var registration = transactions.execute(tx -> register(jobRequest, request.description(), hint));
        if (registration.start() == Start.REPLAY) return findOwned(userId, requestId);
        return execute(jobRequest, request.description(), registration);
    }

    public TaskSuggestionJobResponse find(UUID requestId) {
        return findOwned(activeUser(), requestId);
    }

    private Registration register(Request request, String description, UUID hint) {
        long userId = request.userId();
        if (users.findActiveByIdForNoKeyUpdate(userId).isEmpty()) throw new RequestFailure(FORBIDDEN);
        var previous = jobs.find(userId, request.requestId());
        if (previous.isPresent()) {
            var stored = previous.get();
            byte[] digest = stored.digestVersion() == 1
                    ? sha256("TASK_SUGGESTION:v1\n" + description) : request.requestDigest();
            if (stored.operation() != TASK_SUGGESTION || (stored.digestVersion() == 1 && request.forceNew())
                    || !MessageDigest.isEqual(digest, stored.digest())) {
                throw new RequestFailure(CONFLICT);
            }
            return coordinator.resumeIfSafe(userId, stored.execution(), request.inputDigest());
        }
        return coordinator.register(request, hint);
    }

    private TaskSuggestionJobResponse execute(Request request, String description, Registration registration) {
        long userId = request.userId();
        UUID requestId = request.requestId();
        UUID jobId = registration.jobId();
        long generation = registration.generation();
        if (!coordinator.admit(request, registration)) return findOwned(userId, requestId);
        var attempt = coordinator.attempt(request, registration);
        var callSummary = new AtomicReference<ModelCallLog.CallSummary>();
        boolean owned = true;
        try {
            TaskSuggestion result = suggestions.suggest(description, jobId,
                    () -> coordinator.prepare(userId, registration, attempt), callSummary::set);
            String resultJson = encode(result);
            if (!Boolean.TRUE.equals(transactions.execute(tx -> jobs.succeed(userId, jobId, generation, resultJson)))) {
                throw new NotClaimed();
            }
        } catch (NotClaimed ignored) {
            owned = false;
            // Read current state without asking the model or restoring ownership to this execution.
        } catch (TaskSuggestionException failure) {
            if (failure.reason() == TaskSuggestionException.Reason.MODEL_BUSY) {
                if (registration.start() == Start.NEW) {
                    coordinator.reject(userId, jobId, ErrorCode.MODEL_BUSY);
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
        } finally {
            // Synchronously persist observational usage on the request thread before returning HTTP state.
            var observed = callSummary.get();
            if (owned && observed != null && usage != null) {
                usage.observeSafely(userId, jobId, TASK_SUGGESTION, observed);
            }
        }
        var current = findOwned(userId, requestId);
        if (current.status() != PENDING && current.status() != RUNNING) coordinator.release(attempt);
        return current;
    }

    private TaskSuggestionJobResponse findOwned(long userId, UUID requestId) {
        var job = coordinator.current(userId, requestId, TASK_SUGGESTION).orElseThrow(() -> new RequestFailure(NOT_FOUND));
        if (job.expired()) throw new RequestFailure(EXPIRED);
        return new TaskSuggestionJobResponse(requestId, job.execution().id(), job.execution().status(),
                decode(job.resultJson()), job.error());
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
        switch (failure.reason()) {
            case GLOBAL_RATE_LIMITED, GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED, INVALID_MODEL_OUTPUT -> {
                return ErrorCode.valueOf(failure.reason().name());
            }
            default -> { }
        }
        if (failure.providerOutcome() == ProviderOutcome.UNKNOWN) return ErrorCode.PROVIDER_OUTCOME_UNKNOWN;
        if (failure.providerOutcome() == ProviderOutcome.NOT_SENT) return ErrorCode.MODEL_NOT_SENT;
        return failure.reason() == TaskSuggestionException.Reason.MODEL_TIMEOUT
                ? ErrorCode.MODEL_TIMEOUT : ErrorCode.MODEL_UNAVAILABLE;
    }


    public static final class RequestFailure extends RuntimeException {
        public enum Reason { FORBIDDEN, CONFLICT, NOT_FOUND, EXPIRED }

        private final Reason reason;

        RequestFailure(Reason reason) { this.reason = reason; }

        public Reason reason() { return reason; }
    }
}
