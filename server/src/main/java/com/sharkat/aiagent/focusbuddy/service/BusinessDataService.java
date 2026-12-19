package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.*;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.*;

/** Shared business boundary for future REST and tools; callers never supply an owner ID. */
public final class BusinessDataService {
    /** Upper bound for one task list page; also keeps a single request from scanning too many rows. */
    public static final int MAX_PAGE_SIZE = 50;
    /** Upper bound for one feedback read; feedback rows are append-only user statements. */
    public static final int MAX_FEEDBACK_READ = 20;

    /** Records the user's own statement; timer events and task transitions never call this. */
    public TaskEvent reportFeedback(long taskId, FeedbackRequest request) {
        return reportFeedback(taskId, request, null);
    }

    public TaskEvent reportFeedback(long taskId, FeedbackRequest request, UUID key) {
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (key != null) {
                var existing = events.findFeedbackRequest(userId, key);
                if (existing.isPresent()) return matchingFeedback(existing.get(), taskId, request);
            }
            if (task.status() == TaskStatus.CANCELLED || task.status() == TaskStatus.COMPLETED) {
                throw new BusinessDataException(CONFLICT);
            }
            Long sessionId = request.sessionId();
            if (sessionId != null) {
                var session = sessions.findById(userId, sessionId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
                if (session.taskId() != taskId) throw new BusinessDataException(NOT_FOUND);
            }
            var payload = new UserReportedPayload(1, taskId, sessionId, request.reportedStarted(), "USER");
            if (key == null) return events.insertUserReported(userId, taskId, sessionId, payload);
            return matchingFeedback(events.insertFeedbackRequest(userId, taskId, sessionId, payload, key), taskId, request);
        });
    }

    private static TaskEvent matchingFeedback(TaskEvent event, long taskId, FeedbackRequest request) {
        if (event.taskId() != taskId || !Objects.equals(event.sessionId(), request.sessionId())
                || "USER_REPORTED_STARTED".equals(event.eventType()) != request.reportedStarted()) {
            throw new BusinessDataException(CONFLICT);
        }
        return event;
    }

    public TaskEvent feedbackRequest(long taskId, UUID key) {
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        return transactions.execute(status -> {
            long userId = activeUser(false);
            tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            return events.findFeedbackRequest(userId, key).filter(event -> event.taskId() == taskId)
                    .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
        });
    }

    public List<TaskEvent> listFeedback(long taskId, int limit) {
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        if (limit < 1 || limit > MAX_FEEDBACK_READ) throw new IllegalArgumentException("Invalid feedback read size");
        return transactions.execute(status -> {
            long userId = activeUser(false);
            tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            return events.findFeedback(userId, taskId, limit);
        });
    }

    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskRepository tasks;
    private final FocusSessionRepository sessions;
    private final TaskEventRepository events;
    private final AgentTaskConfirmationRepository confirmations;
    private final TransactionTemplate transactions;
    private static final ObjectMapper CONFIRMATION_JSON = new ObjectMapper();

    public BusinessDataService(CurrentUserProvider identity, AppUserRepository users, TaskRepository tasks,
                               FocusSessionRepository sessions, TaskEventRepository events,
                               PlatformTransactionManager transactionManager, AgentTaskConfirmationRepository confirmations) {
        this.identity = identity;
        this.users = users;
        this.tasks = tasks;
        this.sessions = sessions;
        this.events = events;
        this.confirmations = confirmations;
        transactions = new TransactionTemplate(transactionManager);
    }

    public TaskDetails createTask(CreateTaskCommand command) {
        if (command == null) throw new IllegalArgumentException("Task input is required");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            String fingerprint = command.fingerprint();
            if (confirmations.reserves(userId, command.requestId())) {
                throw new ConfirmationFailure(ConfirmationFailure.Reason.CONFLICT);
            }
            var inserted = tasks.insertIfAbsent(userId, command, fingerprint);
            if (inserted.isEmpty()) {
                var original = tasks.findByRequestId(userId, command.requestId())
                        .orElseThrow(() -> new BusinessDataException(CONFLICT));
                return replayManual(userId, original, fingerprint);
            }
            return finishTaskCreation(userId, inserted.get(), command);
        });
    }

    public TaskConfirmationResponse confirmCandidate(CreateTaskCommand command) {
        return transactions.execute(status -> confirmCandidateLocked(lockConfirmationUser(), command));
    }

    long lockConfirmationUser() {
        var current = identity.currentUser();
        if (current == null || current.status() != UserStatus.ACTIVE) throw new BusinessDataException(FORBIDDEN);
        confirmations.boundLockWait();
        return users.findActiveByIdForNoKeyUpdate(current.id()).orElseThrow(() -> new BusinessDataException(FORBIDDEN)).id();
    }

    TaskConfirmationResponse confirmCandidateLocked(long userId, CreateTaskCommand command) {
        var key = command.requestId();
        String fingerprint = command.fingerprint();
        var prior = confirmations.find(userId, key);
        if (prior.isPresent()) {
            var saved = prior.get();
            if (!fingerprint.equals(saved.fingerprint())) throw new ConfirmationFailure(ConfirmationFailure.Reason.CONFLICT);
            if (saved.liveTaskId() == null || tasks.findByIdForShare(userId, saved.liveTaskId()).isEmpty()) {
                throw new ConfirmationFailure(ConfirmationFailure.Reason.INVALIDATED);
            }
            try {
                return new TaskConfirmationResponse(saved.operationId(), CONFIRMATION_JSON.readTree(saved.toolResultJson()));
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("Invalid committed ToolResult", failure);
            }
        }
        var slot = confirmations.lockSource(userId, key)
                .orElseThrow(() -> new ConfirmationFailure(ConfirmationFailure.Reason.NOT_FOUND));
        if (!slot.available()) throw new ConfirmationFailure(ConfirmationFailure.Reason.INVALIDATED);
        var task = tasks.insertIfAbsent(userId, command, fingerprint)
                .orElseThrow(() -> new ConfirmationFailure(ConfirmationFailure.Reason.CONFLICT));
        var saved = finishTaskCreation(userId, task, command);
        var operationInput = CONFIRMATION_JSON.createArrayNode()
                .add("create_micro_task:v1").add(Long.toString(userId)).add(key.toString()).add(fingerprint);
        var operationId = HexFormat.of().formatHex(AiJobCoordinator.sha256(operationInput.toString()));
        var toolResult = CONFIRMATION_JSON.createObjectNode().put("toolName", "create_micro_task");
        toolResult.set("result", CONFIRMATION_JSON.valueToTree(CreateMicroTaskTool.Result.saved(saved)));
        confirmations.insert(userId, key, slot, fingerprint, operationId, task.id(), toolResult.toString());
        return new TaskConfirmationResponse(operationId, toolResult);
    }

    private TaskDetails replayManual(long userId, Task original, String fingerprint) {
        if (!fingerprint.equals(original.requestFingerprint())) throw new BusinessDataException(CONFLICT);
        return new TaskDetails(original, tasks.findSteps(userId, original.id()));
    }

    private TaskDetails finishTaskCreation(long userId, Task task, CreateTaskCommand command) {
        var steps = new ArrayList<TaskStep>();
        for (int index = 0; index < command.steps().size(); index++) {
            Integer estimatedMinutes = command.stepEstimatedMinutes().get(index);
            var step = estimatedMinutes == null
                    ? tasks.insertStep(userId, task.id(), index + 1, command.steps().get(index),
                            command.stepDeadlines().get(index))
                    : tasks.insertStep(userId, task.id(), index + 1, command.steps().get(index),
                            command.stepDeadlines().get(index), estimatedMinutes);
            steps.add(step);
        }
        events.insertTaskCreated(userId, new CreationEventPayload.TaskCreated(1, "TODO", "USER_CONFIRMATION",
                task.id(), steps.stream().map(TaskStep::id).toList()));
        return new TaskDetails(task, steps);
    }

    public static final class ConfirmationFailure extends RuntimeException {
        public enum Reason { CONFLICT, NOT_FOUND, INVALIDATED }
        private final Reason reason;
        ConfirmationFailure(Reason reason) { this.reason = reason; }
        public Reason reason() { return reason; }
    }

    public FocusSession createSession(CreateSessionCommand command) {
        if (command == null) throw new IllegalArgumentException("Session input is required");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = tasks.findByIdForShare(userId, command.taskId())
                    .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.CANCELLED) throw new BusinessDataException(CONFLICT);
            if (command.stepId() != null && tasks.findStep(userId, command.taskId(), command.stepId()).isEmpty()) {
                throw new BusinessDataException(NOT_FOUND);
            }
            var session = sessions.insertCreated(userId, command);
            events.insertSessionCreated(userId, new CreationEventPayload.SessionCreated(1, "CREATED",
                    task.id(), session.id(), command.stepId(), command.durationSeconds()));
            return session;
        });
    }

    public List<TaskRepository.ScheduleInput> executionSteps(long taskId) {
        return transactions.execute(status -> tasks.executionSteps(activeUser(false), taskId));
    }

    public Optional<TaskDetails> getTask(long taskId) {
        return transactions.execute(status -> {
            long userId = activeUser(false);
            return tasks.findById(userId, taskId).map(task -> new TaskDetails(task, tasks.findSteps(userId, taskId)));
        });
    }

    public TaskPage listTasks(int limit, Long beforeId) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw new IllegalArgumentException("Invalid task page size");
        if (beforeId != null && beforeId <= 0) throw new IllegalArgumentException("Invalid task page cursor");
        return transactions.execute(status -> {
            long userId = activeUser(false);
            // Read one extra row to tell whether a further page exists without a count query.
            var rows = tasks.findPage(userId, beforeId, limit + 1);
            boolean more = rows.size() > limit;
            var page = more ? rows.subList(0, limit) : rows;
            var progress = tasks.countStepsByTaskIds(userId, page.stream().map(Task::id).toList());
            return new TaskPage(page, more ? page.getLast().id() : null, null, null, progress);
        });
    }

    public Optional<TaskStep> getStep(long taskId, long stepId) {
        return transactions.execute(status -> tasks.findStep(activeUser(false), taskId, stepId));
    }

    public TaskPage listTasksByDeadline(int limit, String order, String token) {
        if (limit < 1 || limit > MAX_PAGE_SIZE || !("asc".equals(order) || "desc".equals(order))) {
            throw new IllegalArgumentException("Invalid deadline page");
        }
        var cursor = DeadlineCursor.decode(token, order);
        return transactions.execute(status -> {
            long userId = activeUser(false);
            long version = users.taskOrderVersion(userId);
            var rows = tasks.findDeadlinePage(userId, cursor, "asc".equals(order), limit + 1);
            boolean more = rows.size() > limit;
            var page = more ? rows.subList(0, limit) : rows;
            var progress = tasks.countStepsByTaskIds(userId, page.stream().map(Task::id).toList());
            var next = more ? new DeadlineCursor(page.getLast().deadlineAt(), page.getLast().id()).encode(order) : null;
            return new TaskPage(page, null, next, version, progress);
        });
    }

    public TaskPage listRankedTasks(int limit, String mode, String token) {
        if (limit < 1 || limit > MAX_PAGE_SIZE || !("custom".equals(mode) || "random".equals(mode))) {
            throw new IllegalArgumentException("Invalid task order page");
        }
        var cursor = TaskOrderCursor.decode(token, mode);
        return transactions.execute(status -> {
            long userId = activeUser(true);
            long version = users.taskOrderVersion(userId);
            if (cursor != null && cursor.version() != version) throw new BusinessDataException(CONFLICT);
            var rows = tasks.findRankedPage(userId, "random".equals(mode), cursor, limit + 1);
            var page = rows.stream().limit(limit).map(TaskRepository.RankedTask::task).toList();
            var progress = tasks.countStepsByTaskIds(userId, page.stream().map(Task::id).toList());
            String next = null;
            if (rows.size() > limit) {
                var last = rows.get(limit - 1);
                next = new TaskOrderCursor(version, last.terminal(), last.rank(), last.task().id()).encode(mode);
            }
            return new TaskPage(page, null, next, version, progress);
        });
    }

    public long reorderTasks(OrderChange change) {
        if (change.action() == OrderChange.Action.FLEXIBLE) throw new IllegalArgumentException("Invalid task order action");
        return transactions.execute(status -> {
            long userId = activeUser(false);
            users.findActiveByIdForNoKeyUpdate(userId).orElseThrow(() -> new BusinessDataException(FORBIDDEN));
            if (users.taskOrderVersion(userId) != change.version()) throw new BusinessDataException(CONFLICT);
            boolean random = change.action() == OrderChange.Action.SHUFFLE;
            var ranks = tasks.findActiveRanks(userId, random);
            var ids = new ArrayList<>(ranks.stream().map(TaskRepository.Rank::id).toList());
            if (random) {
                if (ids.size() < 2) throw new BusinessDataException(CONFLICT);
                StepOrderPolicy.shuffleDifferent(ids);
            } else {
                int index = ids.indexOf(change.id());
                if (index < 0) throw new BusinessDataException(NOT_FOUND);
                int next = index + change.direction();
                if (next < 0 || next >= ids.size()) throw new BusinessDataException(CONFLICT);
                java.util.Collections.swap(ids, index, next);
            }
            var updates = IntStream.range(0, ids.size()).filter(index -> ids.get(index) != ranks.get(index).id())
                    .mapToObj(index -> new TaskRepository.Rank(ids.get(index), ranks.get(index).rank())).toList();
            if (!tasks.saveRanks(userId, random, updates)) throw new BusinessDataException(CONFLICT);
            return users.advanceTaskOrderVersion(userId);
        });
    }

    public StepOrderResponse getStepOrdering(long taskId) {
        return transactions.execute(status -> {
            long userId = activeUser(false);
            tasks.findByIdForShare(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            return stepOrderResponse(tasks.stepOrdering(userId, taskId), tasks.findSteps(userId, taskId));
        });
    }

    public StepOrderResponse reorderSteps(long taskId, OrderChange change) {
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = tasks.findByIdForNoKeyUpdate(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            var stored = tasks.stepOrdering(userId, taskId);
            if (stored.version() != change.version() || task.status() == TaskStatus.COMPLETED
                    || task.status() == TaskStatus.CANCELLED) throw new BusinessDataException(CONFLICT);
            var steps = tasks.findSteps(userId, taskId);
            var current = stepOrderResponse(stored, steps);
            var policy = new StepOrderPolicy(steps, stored.links());
            var update = switch (change.action()) {
                case MOVE -> new TaskRepository.StepOrdering(stored.version(), stored.links(),
                        policy.move(current.customIds(), change.id(), change.direction()), stored.randomIds());
                case SHUFFLE -> new TaskRepository.StepOrdering(stored.version(), stored.links(),
                        stored.customIds(), policy.shuffle(current.randomIds()));
                case FLEXIBLE -> {
                    int allowed = (1 << Math.max(0, steps.size() - 1)) - 1;
                    if ((change.links() & ~allowed) != 0) throw new IllegalArgumentException("Invalid step group");
                    yield new TaskRepository.StepOrdering(stored.version(), change.links(), null, null);
                }
            };
            if (change.action() == OrderChange.Action.FLEXIBLE && update.links() == stored.links()) return current;
            if (!tasks.saveStepOrdering(userId, taskId, update)) throw new BusinessDataException(CONFLICT);
            return stepOrderResponse(tasks.stepOrdering(userId, taskId), steps);
        });
    }

    private static StepOrderResponse stepOrderResponse(TaskRepository.StepOrdering order, List<TaskStep> steps) {
        var original = steps.stream().map(TaskStep::id).toList();
        var links = IntStream.range(0, Math.max(0, steps.size() - 1)).filter(i -> (order.links() & (1 << i)) != 0)
                .mapToObj(i -> i + 1).toList();
        return new StepOrderResponse(order.version(), links,
                order.customIds() == null ? original : order.customIds(),
                order.randomIds() == null ? original : order.randomIds());
    }

    public TaskDetails updateDeadline(long taskId, Long stepId, OffsetDateTime deadlineAt) {
        if (taskId <= 0 || (stepId != null && stepId <= 0)) throw new IllegalArgumentException("Invalid task or step ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = (stepId == null ? tasks.findById(userId, taskId) : tasks.findByIdForShare(userId, taskId))
                    .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.COMPLETED || task.status() == TaskStatus.CANCELLED) {
                throw new BusinessDataException(CONFLICT);
            }
            if (stepId == null && !Objects.equals(task.deadlineAt(), deadlineAt)) {
                task = tasks.updateDeadline(userId, taskId, task.version(), deadlineAt)
                        .orElseThrow(() -> new BusinessDataException(CONFLICT));
            }
            if (stepId != null) {
                var step = tasks.findStep(userId, taskId, stepId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
                if (!Objects.equals(step.deadlineAt(), deadlineAt)
                        && !tasks.updateStepDeadline(userId, taskId, stepId, step.deadlineAt(), deadlineAt)) {
                    throw new BusinessDataException(CONFLICT);
                }
            }
            return new TaskDetails(task, tasks.findSteps(userId, taskId));
        });
    }

    /** Explicit user action for one micro-step; the parent task status is never changed here. */
    public TaskDetails completeStep(long taskId, long stepId) {
        if (taskId <= 0 || stepId <= 0) throw new IllegalArgumentException("Invalid step reference");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = tasks.findByIdForShare(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.CANCELLED || task.status() == TaskStatus.COMPLETED) {
                throw new BusinessDataException(CONFLICT);
            }
            var step = tasks.findStep(userId, taskId, stepId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (step.status() == StepStatus.COMPLETED) {
                return new TaskDetails(task, tasks.findSteps(userId, taskId));
            }
            if (tasks.completeStep(userId, taskId, stepId).isEmpty()) {
                // A concurrent request may have won the same transition; only that case is a replay.
                var current = tasks.findStep(userId, taskId, stepId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
                if (current.status() != StepStatus.COMPLETED) throw new BusinessDataException(CONFLICT);
                return new TaskDetails(task, tasks.findSteps(userId, taskId));
            }
            events.insertStepCompleted(userId, taskId, new StepCompletionPayload(1, taskId, stepId,
                    "TODO", "COMPLETED", "USER"));
            return new TaskDetails(task, tasks.findSteps(userId, taskId));
        });
    }

    public Optional<FocusSession> getSession(long sessionId) {
        return transactions.execute(status -> sessions.findById(activeUser(false), sessionId));
    }

    public Optional<TaskEvent> getEvent(long eventId) {
        return transactions.execute(status -> events.findById(activeUser(false), eventId));
    }

    /** Explicit user confirmation only; timer expiry, step completion and model text never call this. */
    public TaskDetails completeTask(long taskId) {
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.COMPLETED) {
                return new TaskDetails(task, tasks.findSteps(userId, taskId));
            }
            if (task.status() == TaskStatus.CANCELLED) throw new BusinessDataException(CONFLICT);
            var completed = tasks.complete(userId, taskId, task.version());
            if (completed.isEmpty()) {
                // A concurrent confirmation may have won; only an already-completed task is a replay.
                var current = tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
                if (current.status() != TaskStatus.COMPLETED) throw new BusinessDataException(CONFLICT);
                return new TaskDetails(current, tasks.findSteps(userId, taskId));
            }
            events.insertTaskCompleted(userId, taskId, new TaskCompletionPayload(1, taskId,
                    task.status().name(), "COMPLETED", "USER"));
            return new TaskDetails(completed.get(), tasks.findSteps(userId, taskId));
        });
    }

    /**
     * Cancelling never touches a timer: an open RUNNING/PAUSED session on this task blocks the transition,
     * and the caller must end or cancel it first.
     */
    public TaskDetails cancelTask(long taskId) {
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var task = tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.CANCELLED) {
                return new TaskDetails(task, tasks.findSteps(userId, taskId));
            }
            if (task.status() == TaskStatus.COMPLETED) throw new BusinessDataException(CONFLICT);
            if (sessions.findActive(userId).filter(open -> open.taskId() == taskId).isPresent()) {
                throw new BusinessDataException(CONFLICT);
            }
            var cancelled = tasks.cancel(userId, taskId, task.version());
            if (cancelled.isEmpty()) {
                // A concurrent transition may have won; only an already-cancelled task is a replay.
                var current = tasks.findById(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
                if (current.status() != TaskStatus.CANCELLED) throw new BusinessDataException(CONFLICT);
                return new TaskDetails(current, tasks.findSteps(userId, taskId));
            }
            events.insertTaskCancelled(userId, taskId, new TaskCancellationPayload(1, taskId,
                    task.status().name(), "CANCELLED", "USER"));
            return new TaskDetails(cancelled.get(), tasks.findSteps(userId, taskId));
        });
    }

    private long activeUser(boolean lockForWrite) {
        var current = identity.currentUser();
        if (current == null || current.status() != UserStatus.ACTIVE) throw new BusinessDataException(FORBIDDEN);
        var stored = lockForWrite ? users.findActiveByIdForShare(current.id()) : users.findById(current.id());
        return stored.filter(user -> user.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new BusinessDataException(FORBIDDEN)).id();
    }
}
