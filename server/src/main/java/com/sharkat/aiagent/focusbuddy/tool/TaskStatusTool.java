package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.SessionResponse;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest.HelpContext;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import com.sharkat.aiagent.focusbuddy.model.StepStatus;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolCallResultConverter;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Objects;

/** Read-only projection; the shared services obtain and validate CurrentUserProvider on every read. */
public final class TaskStatusTool implements FocusBuddyTool {
    private static final Logger LOG = LoggerFactory.getLogger(TaskStatusTool.class);
    private static final DefaultToolCallResultConverter RESULTS = new DefaultToolCallResultConverter();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("get_task_status").description("""
            Read one task's stored status and step completion counts for the current authenticated user.
            Use when the user asks about a known task's progress or current focus timer. Supply a positive taskId.
            Returns JSON: code, message, task {id,status,stepCount,completedStepCount},
            session {id,stepId,status,remainingSeconds,dueAt}, serverTime (UTC ISO-8601).
            session is null if this task has no RUNNING or PAUSED session; it is not session history.
            This tool never writes or settles expiry. RUNNING with 0 remaining seconds awaits expiry processing;
            timer expiry or absence does not mean the task is completed or the user actually worked.
            Errors contain no task/session data: INVALID_ARGUMENT (supply a positive taskId),
            NOT_FOUND (missing or inaccessible task; do not guess other IDs), FORBIDDEN (identity unavailable),
            UNAVAILABLE (read failed; try later or use the manual interface).
            """).inputSchema("""
            {"type":"object","properties":{"taskId":{"type":"integer","minimum":1,"maximum":9223372036854775807,
              "description":"Positive task ID from a confirmed task, for example 41"}},
              "required":["taskId"],"additionalProperties":false}
            """).build();
    private final BusinessDataService tasks;
    private final FocusSessionService sessions;
    private final Clock clock;
    private final ObjectReader json;

    public TaskStatusTool(BusinessDataService tasks, FocusSessionService sessions, Clock clock, ObjectMapper mapper) {
        this.tasks = tasks;
        this.sessions = sessions;
        this.clock = clock;
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public Invocation prepare(String input, ToolContext context) {
        Long id = readTaskId(input);
        return new Invocation(id, () -> RESULTS.convert(id == null
                ? error("INVALID_ARGUMENT", "Supply a positive taskId from a confirmed task.") : getTaskStatus(id), Result.class));
    }

    private Long readTaskId(String input) {
        if (input == null || input.length() > 16_384) return null;
        try {
            var arguments = json.readTree(input);
            if (arguments == null || !arguments.isObject() || arguments.size() != 1) return null;
            var taskId = arguments.path("taskId");
            return taskId.isIntegralNumber() && taskId.canConvertToLong() && taskId.longValue() > 0
                    ? taskId.longValue() : null;
        } catch (IOException failure) {
            return null;
        }
    }

    // Only an explicit UI selection permits sending step text. Model-supplied IDs retain the summary view.
    public HelpStatus forHelp(HelpContext target) {
        try {
            var rows = tasks.executionSteps(target.taskId());
            if (rows.isEmpty()) throw stale();
            var session = sessions.active().filter(s -> s.taskId() == target.taskId()).orElse(null);
            if (target.sessionId() != null && (session == null || target.sessionId() != session.id()
                    || !Objects.equals(session.stepId(), target.stepId()))) throw stale();
            var steps = rows.stream().map(row -> new HelpStep(row.stepId(), row.description(),
                    row.stepStatus(), Objects.toString(row.stepDeadline(), null), row.stepEstimate())).toList();
            Long selected = target.stepId() != null ? target.stepId() : session == null ? null : session.stepId();
            if (steps.stream().noneMatch(step -> "TODO".equals(step.status())
                    && (selected == null || selected.equals(step.id())))) throw stale();
            var now = clock.instant();
            var timer = session == null ? null : SessionResponse.from(session, now);
            if (timer != null && timer.remainingSeconds() <= 0) throw stale();
            var task = rows.getFirst();
            return new HelpStatus(task.title(), task.taskStatus(), Objects.toString(task.taskDeadline(), null),
                    task.taskEstimate(), steps, selected, timer == null ? null : timer.stepId(),
                    timer == null ? null : timer.status(), timer == null ? null : timer.remainingSeconds(),
                    now.toString(), timer == null || timer.dueAt() == null ? null : timer.dueAt().toInstant().toString(),
                    session == null ? null : session.id(), session == null ? null : session.version());
        } catch (BusinessDataException failure) {
            if (failure.reason() == BusinessDataException.Reason.FORBIDDEN)
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            throw stale();
        }
    }

    private static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }

    public record HelpStep(long id, String description, String status, String deadlineAt, Integer estimatedMinutes) {}
    public record HelpStatus(String title, String status, String deadlineAt, Integer estimatedMinutes,
                             List<HelpStep> steps, Long selectedStepId, Long focusStepId, SessionStatus timerStatus,
                             Integer remainingSeconds, String serverTime, String dueAt,
                             @com.fasterxml.jackson.annotation.JsonIgnore Long sessionId,
                             @com.fasterxml.jackson.annotation.JsonIgnore Long sessionVersion) {
        public Result summary(long taskId) {
            int completed = (int) steps.stream().filter(step -> "COMPLETED".equals(step.status())).count();
            var task = new TaskState(taskId, TaskStatus.valueOf(status), steps.size(), completed);
            var session = sessionId == null ? null : new SessionState(sessionId, focusStepId, timerStatus, remainingSeconds, dueAt);
            return new Result("OK", "Execution help", task, session, serverTime);
        }

        public void verifyCurrent(HelpStatus latest) {
            if (!steps.equals(latest.steps) || !status.equals(latest.status) || !Objects.equals(deadlineAt, latest.deadlineAt)
                    || !Objects.equals(estimatedMinutes, latest.estimatedMinutes) || !Objects.equals(sessionId, latest.sessionId)
                    || !Objects.equals(sessionVersion, latest.sessionVersion)) throw stale();
        }
    }

    private Result getTaskStatus(long taskId) {
        try {
            var details = tasks.getTask(taskId);
            if (details.isEmpty()) return error("NOT_FOUND", "Task not found or inaccessible.");
            var active = sessions.active().filter(session -> session.taskId() == taskId);
            var now = clock.instant();
            var task = details.get().task();
            var taskState = new TaskState(task.id(), task.status(), details.get().steps().size(),
                    (int) details.get().steps().stream().filter(step -> step.status() == StepStatus.COMPLETED).count());
            var sessionState = active.map(session -> {
                var view = SessionResponse.from(session, now);
                return new SessionState(view.id(), view.stepId(), view.status(), view.remainingSeconds(),
                        view.dueAt() == null ? null : view.dueAt().toInstant().toString());
            }).orElse(null);
            return new Result("OK", "Stored task status and current focus session.", taskState, sessionState, now.toString());
        } catch (BusinessDataException failure) {
            return switch (failure.reason()) {
                case FORBIDDEN -> error("FORBIDDEN", "Current user identity is unavailable.");
                case NOT_FOUND -> error("NOT_FOUND", "Task not found or inaccessible.");
                case CONFLICT -> unavailable(failure);
            };
        } catch (ResponseStatusException failure) {
            if (failure.getStatusCode().value() == HttpStatus.FORBIDDEN.value()) {
                return error("FORBIDDEN", "Current user identity is unavailable.");
            }
            return unavailable(failure);
        } catch (RuntimeException failure) {
            return unavailable(failure);
        }
    }

    private static Result unavailable(RuntimeException failure) {
        // Exception messages and SQL causes may contain private data; log only the failure category.
        LOG.warn("get_task_status read failed ({})", failure.getClass().getSimpleName());
        return error("UNAVAILABLE", "Task status is unavailable. Try later or use the manual interface.");
    }

    private static Result error(String code, String message) {
        return new Result(code, message, null, null, null);
    }

    public record Result(String code, String message, TaskState task, SessionState session, String serverTime) { }

    public record TaskState(long id, TaskStatus status, int stepCount, int completedStepCount) { }

    public record SessionState(long id, Long stepId, SessionStatus status, int remainingSeconds, String dueAt) { }
}
