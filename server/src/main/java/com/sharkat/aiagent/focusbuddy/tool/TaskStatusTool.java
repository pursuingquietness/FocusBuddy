package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.SessionResponse;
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
