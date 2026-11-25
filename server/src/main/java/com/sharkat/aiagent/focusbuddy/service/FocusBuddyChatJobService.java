package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.Reply;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.StreamEvents;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.ToolResult;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse.Availability;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse.Delivery;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse.SummaryFailure;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Job;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.NotClaimed;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Registration;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Request;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool.Evidence;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import static com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status.*;
import static com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation.AGENT_CHAT;
import static com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.sha256;

public final class FocusBuddyChatJobService {
    private static final TypeReference<List<CommittedTool>> CHECKPOINT_TYPE = new TypeReference<>() {};
    private static final String CONFIRMED_TOOL = "create_micro_task";
    private final FocusBuddyAgent agent;
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final AiJobRepository jobs;
    private final AiJobCoordinator coordinator;
    private final AiJobUsageService usage;
    private final EvidenceValidationService evidence;
    private final TaskRepository tasks;
    private final FocusSessionRepository sessions;
    private final UserPreferenceService preferences;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    FocusBuddyChatJobService(FocusBuddyAgent agent, CurrentUserProvider identity, AppUserRepository users,
            AiJobRepository jobs, AiJobCoordinator coordinator, AiJobUsageService usage, EvidenceValidationService evidence,
            TaskRepository tasks, FocusSessionRepository sessions, UserPreferenceService preferences, ObjectMapper json,
            TransactionTemplate tx) {
        this.agent = agent;
        this.identity = identity;
        this.users = users;
        this.jobs = jobs;
        this.coordinator = coordinator;
        this.usage = usage;
        this.evidence = evidence;
        this.tasks = tasks;
        this.sessions = sessions;
        this.preferences = preferences;
        this.json = json;
        this.tx = tx;
    }

    public FocusBuddyChatJobResponse submit(UUID requestId, FocusBuddyChatRequest input, StreamEvents events) {
        long userId = activeUser();
        byte[] digest = sha256(json.createArrayNode().add("agent-chat:v1").add(input.message())
                .add(input.conversationId() == null ? null : input.conversationId().toString()).add(input.category()).toString());
        var request = new Request(userId, requestId, AGENT_CHAT, digest, digest, true, null, null);
        UUID conversation = input.conversationId() == null ? UUID.randomUUID() : input.conversationId();
        Registration registration = tx.execute(status -> {
            if (users.findActiveByIdForNoKeyUpdate(userId).isEmpty()) throw forbidden();
            var prior = jobs.find(userId, requestId);
            if (prior.isPresent()) {
                if (prior.get().operation() != AGENT_CHAT || !MessageDigest.isEqual(digest, prior.get().digest())) {
                    throw new RequestKeyConflict();
                }
                return null;
            }
            return coordinator.registerAgent(request, conversation);
        });
        if (registration != null && coordinator.admit(request, registration)) {
            execute(request, new FocusBuddyChatRequest(input.message(), conversation, input.category()), registration, events);
        }
        return findOwned(userId, requestId);
    }

    public FocusBuddyChatJobResponse find(UUID requestId) {
        return findOwned(activeUser(), requestId);
    }

    private void execute(Request request, FocusBuddyChatRequest input, Registration registration, StreamEvents events) {
        long userId = request.userId();
        var attempt = coordinator.attempt(request, registration);
        var execution = new AgentExecution(userId, registration.jobId(), registration.generation(), input.conversationId());
        List<Evidence> shown = new ArrayList<>();
        List<Runnable> afterCommit = new ArrayList<>();
        var hooks = new FocusBuddyAgent.JobHooks(execution.jobId(),
                attemptId -> coordinator.prepareAgent(userId, registration).sendBeforeNanos(),
                round -> usage.observeAgentRoundSafely(userId, execution.jobId(), round),
                shown::addAll, afterCommit::add, Map.of(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY,
                        (CreateMicroTaskTool.ConfirmedWriter) (id, write) -> commitConfirmed(execution, id, write)));
        StoredResult complete = null;
        ErrorCode error = null;
        boolean terminal = false;
        try {
            coordinator.startAgent(userId, registration, attempt);
            try {
                if (events != null) events.heartbeat();
                Reply reply = agent.executeJob(input, events, hooks);
                complete = new StoredResult(1, reply, List.copyOf(shown));
            } catch (UncheckedIOException disconnected) {
                error = ErrorCode.CLIENT_DISCONNECTED;
            } catch (FocusBuddyAgentException failure) {
                error = ErrorCode.valueOf(failure.reason().name());
            } catch (NotClaimed lost) {
                error = ErrorCode.MODEL_NOT_SENT;
            } catch (ResponseStatusException inactive) {
                error = ErrorCode.MODEL_NOT_SENT;
            } catch (DataAccessException | TransactionException failure) {
                error = ErrorCode.STORAGE_UNAVAILABLE;
            }
            terminal = finish(execution, complete, error, false);
        } catch (NotClaimed ignored) {
            // The caller reads the durable state. It cannot start the same key a second time.
        } catch (DataAccessException | TransactionException failure) {
            var persisted = jobs.find(userId, request.requestId());
            if (persisted.isEmpty() || !terminal(persisted.get())) throw failure;
            terminal = true;
            if (persisted.get().execution().status() != SUCCEEDED) complete = null;
        } finally {
            coordinator.release(attempt);
            if (terminal) usage.finalizeAgentSafely(userId, execution.jobId());
        }
        if (terminal && complete != null) {
            // An ambiguous successful commit can be read back, but only this execution updates its memory.
            afterCommit.forEach(Runnable::run);
        }
    }

    private FocusBuddyChatJobResponse findOwned(long userId, UUID requestId) {
        var current = coordinator.current(userId, requestId, AGENT_CHAT).orElseThrow(FocusBuddyChatJobService::notFound);
        UUID jobId = current.execution().id();
        UUID conversation = jobs.agentConversation(userId, jobId);
        if (current.execution().status() == RUNNING && current.abandoned()) {
            var execution = new AgentExecution(userId, jobId, current.execution().generation(), conversation);
            if (finish(execution, null, null, true)) usage.finalizeAgentSafely(userId, jobId);
            current = jobs.find(userId, requestId).orElseThrow(FocusBuddyChatJobService::notFound);
        }
        var status = current.execution().status();
        var failure = status == PARTIALLY_SUCCEEDED ? new SummaryFailure(current.error()) : null;
        var error = status == PARTIALLY_SUCCEEDED ? null : current.error();
        Availability availability = current.expired() ? Availability.EXPIRED : Availability.NONE;
        Delivery delivery = null;
        var result = decode(current.resultJson(), StoredResult.class);
        if (result != null) {
            boolean visible = Boolean.TRUE.equals(tx.execute(transaction -> {
                if (users.findActiveByIdForShare(userId).isEmpty()) throw forbidden();
                return stillVisible(userId, result);
            }));
            availability = visible ? Availability.AVAILABLE : Availability.INVALIDATED;
            if (visible) delivery = new Delivery(requestId, jobId, status, failure, result.reply());
        }
        return new FocusBuddyChatJobResponse(requestId, jobId, conversation, status, availability, delivery, error, failure);
    }

    private boolean stillVisible(long userId, StoredResult stored) {
        if (stored.version() != 1 || !evidence.stillVisible(userId, stored.evidenceShown())
                || !evidence.stillVisible(userId, stored.reply().evidenceRecords())) return false;
        for (ToolResult tool : stored.reply().toolResults()) {
            var task = tool.result().path("task");
            var session = tool.result().path("session");
            if (task.isObject() && tasks.findById(userId, task.path("id").asLong()).isEmpty()) return false;
            if (session.isObject() && sessions.findById(userId, session.path("id").asLong())
                    .filter(found -> found.taskId() == task.path("id").asLong()).isEmpty()) return false;
            if ("get_user_preferences".equals(tool.toolName()) && tool.result().path("preferences").isArray()) {
                var current = preferences.listPreferences().stream()
                        .map(com.sharkat.aiagent.focusbuddy.dto.UserPreferenceResponse::from).toList();
                for (var preference : tool.result().path("preferences")) {
                    if (current.stream().map(json::valueToTree).noneMatch(preference::equals)) return false;
                }
            }
        }
        return true;
    }

    CreateMicroTaskTool.Result commitConfirmed(AgentExecution execution, UUID confirmationId,
                                              Supplier<CreateMicroTaskTool.Result> write) {
        return tx.execute(transaction -> {
            if (users.findActiveByIdForShare(execution.userId()).isEmpty()) throw forbidden();
            var running = jobs.lockAgentRun(execution.userId(), execution.jobId(), execution.generation())
                    .filter(row -> row.hasSendIntent() && !row.expired()).orElseThrow(NotClaimed::new);
            var committed = findCommitted(running.checkpointJson());
            for (CommittedTool tool : committed) {
                if (tool.confirmationId().equals(confirmationId)) return tool.result();
            }
            var saved = write.get();
            if (!"SAVED".equals(saved.code()) || saved.task() == null) throw new IllegalStateException("Missing saved task");
            var updated = new ArrayList<>(committed);
            updated.add(new CommittedTool(confirmationId, saved));
            if (!jobs.checkpointAgentTool(execution.userId(), execution.jobId(), execution.generation(), encode(updated))) {
                throw new NotClaimed();
            }
            return saved;
        });
    }

    private List<CommittedTool> findCommitted(String checkpoint) {
        if (checkpoint == null) return List.of();
        try {
            return json.readValue(checkpoint, CHECKPOINT_TYPE);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid committed tool record");
        }
    }

    private boolean finish(AgentExecution execution, StoredResult complete, ErrorCode error, boolean abandoned) {
        return Boolean.TRUE.equals(tx.execute(transaction -> {
            var run = jobs.lockAgentRun(execution.userId(), execution.jobId(), execution.generation());
            if (run.isEmpty() || run.get().expired() != abandoned) return false;
            var row = run.get();
            var committed = findCommitted(row.checkpointJson());
            if (complete != null) {
                return jobs.finishAgent(execution.userId(), execution.jobId(), execution.generation(),
                        SUCCEEDED, null, encode(complete), abandoned);
            }
            if (!committed.isEmpty()) {
                var tools = committed.stream()
                        .map(tool -> new ToolResult(CONFIRMED_TOOL, json.valueToTree(tool.result()))).toList();
                var reply = new Reply("任务已保存，AI 总结未完成。", tools, execution.conversationId(), List.of(),
                        FocusBuddyAgent.EvidenceStatus.GENERAL_ADVICE, List.of());
                return jobs.finishAgent(execution.userId(), execution.jobId(), execution.generation(),
                        PARTIALLY_SUCCEEDED, abandoned ? ErrorCode.AGENT_INTERRUPTED : Objects.requireNonNull(error),
                        encode(new StoredResult(1, reply, List.of())), abandoned);
            }
            ErrorCode reason = abandoned ? (row.hasSendIntent() ? ErrorCode.PROVIDER_OUTCOME_UNKNOWN : ErrorCode.MODEL_NOT_SENT)
                    : Objects.requireNonNull(error);
            return jobs.finishAgent(execution.userId(), execution.jobId(), execution.generation(),
                    FAILED, reason, null, abandoned);
        }));
    }

    private static boolean terminal(Job job) {
        return job.execution().status() != RUNNING && job.execution().status() != PENDING;
    }

    private long activeUser() {
        var user = identity.currentUser();
        if (user == null || user.status() != UserStatus.ACTIVE || users.findById(user.id())
                .filter(stored -> stored.status() == UserStatus.ACTIVE).isEmpty()) throw forbidden();
        return user.id();
    }

    private static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN); }
    private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Unable to encode Agent job data"); }
    }

    private <T> T decode(String value, Class<T> type) {
        if (value == null) return null;
        try { return json.readValue(value, type); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Invalid Agent job result"); }
    }

    record AgentExecution(long userId, UUID jobId, long generation, UUID conversationId) {}
    private record CommittedTool(UUID confirmationId, CreateMicroTaskTool.Result result) {}
    private record StoredResult(int version, Reply reply, List<Evidence> evidenceShown) {}
    public static final class RequestKeyConflict extends RuntimeException {}
}
