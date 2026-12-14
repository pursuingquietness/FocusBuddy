package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.PendingCandidate;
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
import com.sharkat.aiagent.focusbuddy.repository.AgentTaskConfirmationRepository;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Job;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.NotClaimed;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Registration;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Request;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskCreationConfirmation;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status.*;
import static com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation.AGENT_CHAT;
import static com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.sha256;

public final class FocusBuddyChatJobService {
    private static final TypeReference<List<JsonNode>> CHECKPOINT_TYPE = new TypeReference<>() {};
    private static final String CONFIRMED_TOOL = "create_micro_task";
    private static final String LEDGER_REFERENCE = "LEDGER_V1";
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
    private final BusinessDataService business;
    private final AgentTaskConfirmationRepository confirmations;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    FocusBuddyChatJobService(FocusBuddyAgent agent, CurrentUserProvider identity, AppUserRepository users,
            AiJobRepository jobs, AiJobCoordinator coordinator, AiJobUsageService usage, EvidenceValidationService evidence,
            TaskRepository tasks, FocusSessionRepository sessions, UserPreferenceService preferences,
            BusinessDataService business, AgentTaskConfirmationRepository confirmations, ObjectMapper json, TransactionTemplate tx) {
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
        this.business = business;
        this.confirmations = confirmations;
        this.json = json;
        this.tx = tx;
    }

    public FocusBuddyChatJobResponse submit(UUID requestId, FocusBuddyChatRequest input, StreamEvents events) {
        long userId = activeUser();
        var fields = json.createArrayNode().add("agent-chat:v1").add(input.message())
                .add(input.conversationId() == null ? null : input.conversationId().toString()).add(input.category());
        var target = input.context();
        if (target != null) fields.add("help:v1").add(target.taskId()).add(target.stepId()).add(target.sessionId());
        byte[] digest = sha256(fields.toString());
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
            execute(request, new FocusBuddyChatRequest(input.message(), conversation, input.category(), target), registration, events);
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
        List<PendingCandidate> candidates = new ArrayList<>();
        var recordedTrace = new AtomicReference<FocusBuddyAgent.TraceSummary>();
        var hooks = new FocusBuddyAgent.JobHooks(execution.jobId(),
                attemptId -> coordinator.prepareAgent(userId, registration).sendBeforeNanos(),
                round -> usage.observeAgentRoundSafely(userId, execution.jobId(), round),
                shown::addAll, afterCommit::add, Map.of(CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY,
                        (CreateMicroTaskTool.ConfirmedWriter) confirmation -> commitConfirmed(execution, confirmation)),
                candidates::add, recordedTrace::set);
        StoredResult complete = null;
        ErrorCode error = null;
        boolean terminal = false;
        try {
            coordinator.startAgent(userId, registration, attempt);
            try {
                if (events != null) events.heartbeat();
                Reply reply = agent.executeJob(input, events, hooks);
                if (reply.toolResults().stream().filter(FocusBuddyChatJobService::isCandidate).count() != candidates.size()) {
                    throw new FocusBuddyAgentException(FocusBuddyAgentException.Reason.TOOL_FAILURE);
                }
                complete = new StoredResult(candidates.isEmpty() ? 1 : 2, reply, List.copyOf(shown), input.context());
            } catch (UncheckedIOException disconnected) {
                error = ErrorCode.CLIENT_DISCONNECTED;
            } catch (FocusBuddyAgentException failure) {
                error = ErrorCode.valueOf(failure.reason().name());
            } catch (NotClaimed lost) {
                error = ErrorCode.MODEL_NOT_SENT;
            } catch (ResponseStatusException unavailable) {
                error = unavailable.getStatusCode().value() == 409 ? ErrorCode.EVIDENCE_UNAVAILABLE : ErrorCode.MODEL_NOT_SENT;
            } catch (DataAccessException | TransactionException failure) {
                error = ErrorCode.STORAGE_UNAVAILABLE;
            }
            terminal = finish(execution, complete, candidates, error, false, recordedTrace.get());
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
            if (finish(execution, null, List.of(), null, true, null)) usage.finalizeAgentSafely(userId, jobId);
            current = jobs.find(userId, requestId).orElseThrow(FocusBuddyChatJobService::notFound);
        }
        var status = current.execution().status();
        var failure = status == PARTIALLY_SUCCEEDED ? new SummaryFailure(current.error()) : null;
        var error = status == PARTIALLY_SUCCEEDED ? null : current.error();
        Availability availability = current.expired() ? Availability.EXPIRED : Availability.NONE;
        Delivery delivery = null;
        var result = decode(current.resultJson(), StoredResult.class);
        if (result != null) {
            Reply visible = tx.execute(transaction -> {
                if (users.findActiveByIdForShare(userId).isEmpty()) throw forbidden();
                if (result.version() < 1 || result.version() > 3) return null;
                var restored = result.version() == 3 ? restoreToolResults(userId, result) : result;
                if (restored == null || !stillVisible(userId, restored)) return null;
                return restored.reply().toolResults().stream().anyMatch(FocusBuddyChatJobService::isCandidate)
                        ? restoreCandidates(userId, jobId, restored.reply()) : restored.reply();
            });
            if (visible != null) {
                availability = Availability.AVAILABLE;
                delivery = new Delivery(requestId, jobId, status, failure, visible);
            } else {
                availability = result.version() >= 2 && jobs.find(userId, requestId).filter(Job::expired).isPresent()
                        ? Availability.EXPIRED : Availability.INVALIDATED;
            }
        }
        return new FocusBuddyChatJobResponse(requestId, jobId, conversation, status, availability, delivery, error, failure);
    }

    private boolean stillVisible(long userId, StoredResult stored) {
        var target = stored.help();
        if (target != null) {
            var rows = tasks.executionSteps(userId, target.taskId());
            var results = stored.reply().toolResults();
            if (rows.isEmpty() || results.size() != 1) return false;
            var snapshot = results.getFirst().result();
            if (rows.stream().filter(row -> "COMPLETED".equals(row.stepStatus())).count()
                    != snapshot.path("task").path("completedStepCount").asInt(-1)) return false;
            var timer = snapshot.path("session");
            var active = sessions.findActive(userId).filter(s -> s.taskId() == target.taskId()).orElse(null);
            if (active == null ? timer.isObject() : active.id() != timer.path("id").asLong()
                    || !active.status().name().equals(timer.path("status").asText())
                    || active.dueAt() != null && !active.dueAt().toInstant().isAfter(java.time.Instant.now())) return false;
        }
        // A pre-V016 job can contain a provisional UUID with no corresponding durable slot.
        if (stored.version() == 1 && stored.reply().toolResults().stream().anyMatch(FocusBuddyChatJobService::isCandidate)) return false;
        if (!evidence.stillVisible(userId, stored.evidenceShown())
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

    private Reply restoreCandidates(long userId, UUID jobId, Reply reply) {
        var slots = jobs.findAgentCandidateSlots(userId, jobId);
        int nextSlot = 0;
        for (ToolResult tool : reply.toolResults()) {
            if (!isCandidate(tool)) continue;
            if (nextSlot == slots.size() || !(tool.result().path("pendingAction") instanceof ObjectNode action)) return null;
            var slot = slots.get(nextSlot++);
            if (slot.snapshotJson() == null || !matches(action, slot.confirmationKey())) return null;
            // Match the legacy wire fields, including the optional deadline fields.
            var snapshot = decode(slot.snapshotJson(), ObjectNode.class);
            snapshot.putNull("deadlineAt").putNull("stepDeadlines");
            action.set("candidate", snapshot);
        }
        return nextSlot > 0 && nextSlot == slots.size() ? reply : null;
    }

    private static boolean isCandidate(ToolResult tool) {
        return CONFIRMED_TOOL.equals(tool.toolName()) && "PENDING_CONFIRMATION".equals(tool.result().path("code").asText());
    }

    private static boolean matches(ObjectNode action, UUID key) {
        return "CREATE_MICRO_TASK".equals(action.path("type").asText()) && key.toString().equals(action.path("requestId").asText());
    }

    CreateMicroTaskTool.Result commitConfirmed(AgentExecution execution, TaskCreationConfirmation confirmation) {
        return tx.execute(transaction -> {
            long userId = business.lockConfirmationUser();
            if (userId != execution.userId()) throw forbidden();
            var running = jobs.lockAgentRun(execution.userId(), execution.jobId(), execution.generation())
                    .filter(row -> row.hasSendIntent() && !row.expired()).orElseThrow(NotClaimed::new);
            var command = confirmation.commandFor(userId);
            var saved = business.confirmCandidateLocked(userId, command);
            var result = decode(saved.toolResult().path("result").toString(), CreateMicroTaskTool.Result.class);
            var committed = findCommitted(execution, running.checkpointJson());
            for (CommittedTool tool : committed) {
                if (tool.confirmationId().equals(command.requestId())) {
                    if (!saved.operationId().equals(tool.operationId())) throw new NotClaimed();
                    return result;
                }
            }
            var updated = json.createArrayNode();
            committed.forEach(tool -> updated.add(tool.checkpoint()));
            updated.add(ledgerReference(command.requestId(), saved.operationId()));
            if (!jobs.checkpointAgentTool(userId, execution.jobId(), execution.generation(), encode(updated))) {
                throw new NotClaimed();
            }
            return result;
        });
    }

    private ObjectNode ledgerReference(UUID key, String operationId) {
        return json.createObjectNode().put("kind", LEDGER_REFERENCE)
                .put("confirmationId", key.toString()).put("operationId", operationId);
    }

    private Optional<AgentTaskConfirmationRepository.Committed> readReference(long userId, JsonNode reference) {
        String operationId = reference.path("operationId").asText();
        String key = reference.path("confirmationId").asText();
        return confirmations.findOperation(userId, operationId).filter(saved -> saved.key().toString().equals(key));
    }

    private List<CommittedTool> findCommitted(AgentExecution execution, String checkpoint) {
        if (checkpoint == null) return List.of();
        try {
            List<CommittedTool> committed = new ArrayList<>();
            for (JsonNode entry : json.readValue(checkpoint, CHECKPOINT_TYPE)) {
                if (LEDGER_REFERENCE.equals(entry.path("kind").asText())) {
                    var saved = readReference(execution.userId(), entry)
                            .orElseThrow(() -> new IllegalStateException("Missing committed tool reference"));
                    committed.add(new CommittedTool(saved.key(), saved.operationId(), saved.originalTaskId(), entry, entry));
                } else {
                    var key = UUID.fromString(entry.path("confirmationId").asText());
                    var result = entry.path("result");
                    if (entry.has("kind") || !"SAVED".equals(result.path("code").asText())
                            || result.path("task").path("id").asLong() <= 0) {
                        throw new IllegalStateException("Invalid legacy committed tool");
                    }
                    committed.add(new CommittedTool(key, null, result.path("task").path("id").asLong(), entry, result));
                }
            }
            return committed;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid committed tool record", failure);
        }
    }

    private StoredResult restoreToolResults(long userId, StoredResult stored) {
        List<ToolResult> tools = new ArrayList<>();
        for (var tool : stored.reply().toolResults()) {
            if (!CONFIRMED_TOOL.equals(tool.toolName()) || !LEDGER_REFERENCE.equals(tool.result().path("kind").asText())) {
                tools.add(tool);
                continue;
            }
            var record = readReference(userId, tool.result());
            if (record.isEmpty()) return null;
            var saved = record.get();
            if (saved.liveTaskId() == null || tasks.findByIdForShare(userId, saved.liveTaskId()).isEmpty()) return null;
            tools.add(decode(saved.toolResultJson(), ToolResult.class));
        }
        return withTools(stored, tools, 3);
    }

    private static StoredResult withTools(StoredResult stored, List<ToolResult> tools, int version) {
        var reply = stored.reply();
        return new StoredResult(version, new Reply(reply.reply(), tools, reply.conversationId(), reply.evidenceRecordIds(),
                reply.evidenceStatus(), reply.evidenceRecords(), reply.trace()), stored.evidenceShown(), stored.help());
    }

    private boolean finish(AgentExecution execution, StoredResult complete, List<PendingCandidate> candidates,
                           ErrorCode error, boolean abandoned, FocusBuddyAgent.TraceSummary recordedTrace) {
        return Boolean.TRUE.equals(tx.execute(transaction -> {
            boolean savingCandidates = complete != null && !candidates.isEmpty();
            if (savingCandidates && users.findActiveByIdForNoKeyUpdate(execution.userId()).isEmpty()) throw forbidden();
            var run = jobs.lockAgentRun(execution.userId(), execution.jobId(), execution.generation());
            if (run.isEmpty() || run.get().expired() != abandoned) return false;
            var row = run.get();
            var committed = findCommitted(execution, row.checkpointJson());
            boolean ledgerResult = committed.stream().anyMatch(tool -> tool.operationId() != null);
            if (complete != null) {
                if (savingCandidates && !row.hasSendIntent()) return false;
                var stored = complete;
                if (ledgerResult) {
                    var tools = complete.reply().toolResults().stream().map(tool -> referenceResult(committed, tool)).toList();
                    stored = withTools(complete, tools, 3);
                }
                String result = savingCandidates ? storeCandidateReferences(execution, stored, candidates) : encode(stored);
                boolean finished = jobs.finishAgent(execution.userId(), execution.jobId(), execution.generation(),
                        SUCCEEDED, null, result, abandoned);
                if (savingCandidates && !finished) throw new NotClaimed();
                return finished;
            }
            if (!committed.isEmpty()) {
                var tools = committed.stream()
                        .map(tool -> new ToolResult(CONFIRMED_TOOL, tool.storedResult())).toList();
                var partialTrace = recordedTrace == null ? null
                        : recordedTrace.withDisposition(AgentOutputGuard.Disposition.PARTIALLY_SUCCEEDED.name());
                var reply = new Reply("任务已保存，AI 总结未完成。", tools, execution.conversationId(), List.of(),
                        FocusBuddyAgent.EvidenceStatus.GENERAL_ADVICE, List.of(), partialTrace);
                return jobs.finishAgent(execution.userId(), execution.jobId(), execution.generation(),
                        PARTIALLY_SUCCEEDED, abandoned ? ErrorCode.AGENT_INTERRUPTED : Objects.requireNonNull(error),
                        encode(new StoredResult(ledgerResult ? 3 : 1, reply, List.of(), null)), abandoned);
            }
            ErrorCode reason = abandoned ? (row.hasSendIntent() ? ErrorCode.PROVIDER_OUTCOME_UNKNOWN : ErrorCode.MODEL_NOT_SENT)
                    : Objects.requireNonNull(error);
            return jobs.finishAgent(execution.userId(), execution.jobId(), execution.generation(),
                    FAILED, reason, null, abandoned);
        }));
    }

    private static ToolResult referenceResult(List<CommittedTool> committed, ToolResult tool) {
        if (!CONFIRMED_TOOL.equals(tool.toolName()) || !"SAVED".equals(tool.result().path("code").asText())) return tool;
        long taskId = tool.result().path("task").path("id").asLong();
        var saved = committed.stream().filter(entry -> entry.taskId() == taskId).findFirst()
                .orElseThrow(() -> new IllegalStateException("Tool result lacks a checkpoint"));
        return new ToolResult(CONFIRMED_TOOL, saved.storedResult());
    }

    private String storeCandidateReferences(AgentExecution execution, StoredResult complete, List<PendingCandidate> candidates) {
        var stored = (ObjectNode) json.valueToTree(complete);
        var tools = stored.path("reply").path("toolResults");
        int nextSlot = 0;
        for (int index = 0; index < complete.reply().toolResults().size(); index++) {
            if (!isCandidate(complete.reply().toolResults().get(index))) continue;
            var candidate = candidates.get(nextSlot++);
            var action = (ObjectNode) tools.get(index).path("result").path("pendingAction");
            if (!matches(action, candidate.candidateId())) throw new IllegalStateException("Invalid Agent candidate mapping");
            action.remove("candidate");
            jobs.insertAgentCandidateSlot(execution.userId(), execution.jobId(), execution.generation(), nextSlot,
                    candidate.batchId(), candidate.callIndex(), candidate.candidateId(), encode(candidate.snapshot()));
        }
        if (nextSlot != candidates.size()) throw new IllegalStateException("Missing Agent candidate reference");
        return encode(stored);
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
    private record CommittedTool(UUID confirmationId, String operationId, long taskId, JsonNode checkpoint, JsonNode storedResult) {}
    private record StoredResult(int version, Reply reply, List<Evidence> evidenceShown, FocusBuddyChatRequest.HelpContext help) {}
    public static final class RequestKeyConflict extends RuntimeException {}
}
