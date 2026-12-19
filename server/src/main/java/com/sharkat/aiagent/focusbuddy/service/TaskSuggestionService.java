package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Denied;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.DispatchPermit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException.Reason.*;

/** No transaction or persistence: generating a candidate never confirms a task. */
public final class TaskSuggestionService {
    private static final Logger LOG = LoggerFactory.getLogger(TaskSuggestionService.class);
    private final CurrentUserProvider identity;
    private final TaskSuggestionModel model;
    private final ObjectMapper json;
    private final ExecutorService workers;
    private final Duration timeout;
    private final AgentOutputGuard.OutputGuardPolicy outputGuardPolicy;

    public TaskSuggestionService(CurrentUserProvider identity, TaskSuggestionModel model, ObjectMapper json,
                                 ExecutorService workers, Duration timeout) {
        this(identity, model, json, workers, timeout, AgentOutputGuard.OutputGuardPolicy.disabled());
    }

    public TaskSuggestionService(CurrentUserProvider identity, TaskSuggestionModel model, ObjectMapper json,
                                 ExecutorService workers, Duration timeout, AgentOutputGuard.OutputGuardPolicy outputGuardPolicy) {
        if (timeout.isNegative() || timeout.isZero()) throw new IllegalArgumentException("Positive timeout required");
        this.identity = identity;
        this.model = model;
        this.json = json;
        this.workers = workers;
        this.timeout = timeout;
        this.outputGuardPolicy = Objects.requireNonNull(outputGuardPolicy);
    }

    public TaskSuggestion suggest(String description) {
        String input = new TaskSuggestionRequest(description).description();
        var user = identity.currentUser();
        if (user == null || user.status() != UserStatus.ACTIVE) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return run(input, UUID.randomUUID(), () -> null, null);
    }

    /** The worker must own the job before the model is allowed to start. */
    TaskSuggestion suggest(String description, UUID jobId, Supplier<DispatchPermit> prepare) {
        return suggest(description, jobId, prepare, null);
    }

    TaskSuggestion suggest(String description, UUID jobId, Supplier<DispatchPermit> prepare,
                           Consumer<ModelCallLog.CallSummary> usageObserver) {
        return run(new TaskSuggestionRequest(description).description(), jobId, prepare, usageObserver);
    }

    private TaskSuggestion run(String input, UUID id, Supplier<DispatchPermit> prepare,
                               Consumer<ModelCallLog.CallSummary> usageObserver) {
        var call = ModelCallLog.start(ModelCallLog.EntryPoint.TASK_SUGGESTION, id.toString(), 1, ModelCallLog.Mode.SYNC);
        try {
            return runWorker(input, id, prepare, call, usageObserver);
        } catch (TaskSuggestionException failure) {
            throw new TaskSuggestionException(failure.reason(), call.providerOutcome());
        }
    }

    private TaskSuggestion runWorker(String input, UUID requestId, Supplier<DispatchPermit> prepare, ModelCallLog call,
                                     Consumer<ModelCallLog.CallSummary> usageObserver) {
        long start = System.nanoTime();
        long businessDeadline = start + timeout.toNanos();
        String outcome = "INTERNAL_ERROR";
        boolean complete = false;
        boolean formatCleaned = false;
        int repairAttempts = 0;
        TaskSuggestion.ParseFailure parseFailure = TaskSuggestion.ParseFailure.NONE;
        Future<String> pending = null;
        try {
            call.submitting();
            pending = workers.submit(() -> {
                if (!call.startWorker()) throw new CancellationException();
                DispatchPermit permit;
                try {
                    permit = prepare.get();
                } catch (RuntimeException failure) {
                    throw new ClaimFailed(failure);
                }
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (permit != null) {
                    long deadline = permit.sendBeforeNanos();
                    if (deadline - businessDeadline > 0) deadline = businessDeadline;
                    if (!call.limitSendingUntil(deadline)) throw new CancellationException();
                }
                return model.generate(input, call);
            });
            long remaining = businessDeadline - System.nanoTime();
            if (remaining <= 0) throw new TimeoutException();
            String output = pending.get(remaining, TimeUnit.NANOSECONDS);
            complete = output != null;
            String candidate = cleanCandidate(output);
            if (!Objects.equals(candidate, output)) formatCleaned = true;
            TaskSuggestion.ParseResult parsed = TaskSuggestion.parseDetailed(candidate, json);
            if (parsed.suggestion() == null && parsed.failure().isRepairable() && outputGuardPolicy.maxRepairs() > 0) {
                long repairRemaining = businessDeadline - System.nanoTime();
                if (repairRemaining <= 0) throw new TimeoutException();
                repairAttempts = 1;
                String previousOutput = candidate;
                String feedback = parsed.failure().repairInstruction();
                pending = workers.submit(() -> {
                    if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                    return model.repair(input, previousOutput, feedback, call);
                });
                String repairedOutput = pending.get(repairRemaining, TimeUnit.NANOSECONDS);
                complete = repairedOutput != null;
                String repairedCandidate = cleanCandidate(repairedOutput);
                if (!Objects.equals(repairedCandidate, repairedOutput)) formatCleaned = true;
                parsed = TaskSuggestion.parseDetailed(repairedCandidate, json);
            }
            if (parsed.suggestion() == null) {
                parseFailure = parsed.failure();
                throw new TaskSuggestionException(INVALID_MODEL_OUTPUT);
            }
            outcome = "SUCCESS";
            return parsed.suggestion();
        } catch (RejectedExecutionException failure) {
            call.failed(ModelCallLog.Failure.WORKER_REJECTED, failure);
            outcome = MODEL_BUSY.name();
            throw new TaskSuggestionException(MODEL_BUSY);
        } catch (TimeoutException failure) {
            call.failed(ModelCallLog.Failure.BUSINESS_DEADLINE, failure);
            call.abort();
            pending.cancel(true);
            outcome = MODEL_TIMEOUT.name();
            throw new TaskSuggestionException(MODEL_TIMEOUT);
        } catch (InterruptedException failure) {
            call.failed(ModelCallLog.Failure.CANCELLED, failure);
            call.abort();
            if (pending != null) pending.cancel(true);
            Thread.currentThread().interrupt();
            outcome = MODEL_UNAVAILABLE.name();
            throw new TaskSuggestionException(MODEL_UNAVAILABLE);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof ClaimFailed failed) throw (RuntimeException) failed.getCause();
            var denied = Denied.find(failure);
            if (denied != null) {
                outcome = denied.reason().name();
                call.failed(ModelCallLog.classify(denied), denied);
                throw new TaskSuggestionException(TaskSuggestionException.Reason.valueOf(outcome));
            }
            if (failure.getCause() instanceof TaskSuggestionException modelFailure) {
                outcome = modelFailure.reason().name();
                if (modelFailure.reason() == INVALID_MODEL_OUTPUT)
                    call.failedIfUnset(ModelCallLog.Failure.INVALID_RESPONSE, modelFailure);
                if (modelFailure.reason() == MODEL_TIMEOUT)
                    call.failedIfUnset(ModelCallLog.Failure.TRANSPORT_TIMEOUT, modelFailure);
                throw modelFailure;
            }
            call.failedIfUnset(ModelCallLog.classify(failure), failure.getCause());
            outcome = MODEL_UNAVAILABLE.name();
            throw new TaskSuggestionException(MODEL_UNAVAILABLE);
        } catch (TaskSuggestionException failure) {
            outcome = failure.reason().name();
            if (failure.reason() == INVALID_MODEL_OUTPUT) call.failedIfUnset(ModelCallLog.Failure.INVALID_RESPONSE, failure);
            throw failure;
        } finally {
            call.finish(LOG, outcome, complete);
            if (usageObserver != null) usageObserver.accept(call.summary());
            LOG.info("event=focusbuddy_task_suggestion entryPoint=task_suggestion requestId={} status={} formatCleaned={} parseFailure={} elapsedMs={} repairAttempts={}",
                    requestId, outcome, formatCleaned, parseFailure.name(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), repairAttempts);
        }
    }

    private String cleanCandidate(String output) {
        if (outputGuardPolicy.cleanMarkdownFence() && TaskSuggestion.isWithinRawSizeLimit(output)) {
            String cleaned = AgentOutputGuard.stripSingleFence(output);
            if (cleaned != null) return cleaned;
        }
        return output;
    }

    private static final class ClaimFailed extends RuntimeException {
        ClaimFailed(RuntimeException cause) { super(cause); }
    }

}
