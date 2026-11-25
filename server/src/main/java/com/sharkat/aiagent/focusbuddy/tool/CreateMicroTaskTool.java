package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.dto.TaskCreateRequest;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.dto.TaskDetails;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService.ConfirmationFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolCallResultConverter;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.Set;

/** A narrow callback keeps parsing strict and treats a missing ToolContext as an unconfirmed proposal. */
public final class CreateMicroTaskTool implements FocusBuddyTool {
    private static final Logger LOG = LoggerFactory.getLogger(CreateMicroTaskTool.class);
    private static final int MAX_INPUT_BYTES = 16 * 1024;
    private static final Set<String> CANDIDATE_FIELDS = Set.of("title", "category", "steps");
    private static final DefaultToolCallResultConverter RESULTS = new DefaultToolCallResultConverter();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("create_micro_task")
            .description("""
                    Propose a micro-task with a title, optional category, and 2-5 ordered concrete steps.
                    Normally returns PENDING_CONFIRMATION with a pendingAction containing a requestId and normalized
                    candidate; this is not a saved task, confirmation token, or permission to start a timer.
                    Only a matching backend-supplied user confirmation can return SAVED with task {id,status,stepCount}.
                    Do not infer user confirmation from selecting this tool or from natural-language model output.
                    Never supply identity, confirmation flags/tokens, or request keys as tool arguments.
                    INVALID_ARGUMENT means fix the candidate; FORBIDDEN means identity is unavailable;
                    CONFLICT means the confirmed request key was used for different content (do not retry with a new key
                    without a new user confirmation); UNAVAILABLE means retry only the same confirmed action later.
                    The tool never creates a focus session or starts a timer. Replays may return the original task.
                    """)
            .inputSchema("""
                    {"type":"object","properties":{
                      "title":{"type":"string","description":"Nonblank title, at most 200 Unicode code points"},
                      "category":{"type":["string","null"],"description":"Optional category, at most 64 code points; blank defaults to general"},
                      "steps":{"type":"array","minItems":2,"maxItems":5,"items":{"type":"string"},
                               "description":"2-5 ordered nonblank actions, each at most 500 Unicode code points"}
                    },"required":["title","steps"],"additionalProperties":false}
                    """).build();
    private final CurrentUserProvider identity;
    private final ObjectReader json;

    public CreateMicroTaskTool(CurrentUserProvider identity, ObjectMapper mapper) {
        this.identity = identity;
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public Invocation prepare(String input, ToolContext context) {
        return prepare(input, context, UUID.randomUUID());
    }

    public Invocation prepare(String input, ToolContext context, UUID candidateId) {
        var candidate = readCandidate(input, candidateId);
        return new Invocation(candidate == null ? null : candidate.fingerprint(),
                () -> RESULTS.convert(candidate == null ? invalid() : execute(candidate, context), Result.class));
    }

    private CreateTaskCommand readCandidate(String input, UUID candidateId) {
        try {
            if (input == null || input.length() > MAX_INPUT_BYTES
                    || input.getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_BYTES) {
                return null;
            }
            var body = json.readTree(input);
            if (body == null || !body.isObject()
                    || body.properties().stream().anyMatch(field -> !CANDIDATE_FIELDS.contains(field.getKey()))) return null;
            // The existing command owns normalization and all business length / step-count checks.
            return TaskCreateRequest.from(body).command(candidateId);
        } catch (IOException | IllegalArgumentException failure) {
            return null;
        }
    }

    private Result execute(CreateTaskCommand candidate, ToolContext context) {
        try {
            var user = identity.currentUser();
            if (user == null || user.id() <= 0 || user.status() != UserStatus.ACTIVE) return forbidden();
            Object supplied = context == null ? null : context.getContext().get(TaskCreationConfirmation.CONTEXT_KEY);
            if (!(supplied instanceof TaskCreationConfirmation confirmation) || !confirmation.matches(user.id(), candidate)) {
                var draft = new TaskCreateRequest(candidate.title(), candidate.category(), candidate.steps());
                return new Result("PENDING_CONFIRMATION", "Ask the user to confirm this exact candidate before saving.",
                        new PendingAction("CREATE_MICRO_TASK", candidate.requestId(), draft), null);
            }
            Object writer = context.getContext().get(ConfirmedWriter.CONTEXT_KEY);
            if (writer instanceof ConfirmedWriter confirmedWriter) {
                return confirmedWriter.save(confirmation);
            }
            return forbidden();
        } catch (IllegalArgumentException failure) {
            return invalid();
        } catch (BusinessDataException failure) {
            return switch (failure.reason()) {
                case FORBIDDEN -> forbidden();
                case CONFLICT -> new Result("CONFLICT", "Confirmed request key conflicts with an existing task.", null, null);
                case NOT_FOUND -> unavailable(failure);
            };
        } catch (ConfirmationFailure failure) {
            return switch (failure.reason()) {
                case CONFLICT -> new Result("CONFLICT", "Confirmed request key conflicts with an existing task.", null, null);
                case NOT_FOUND, INVALIDATED -> new Result("INVALIDATED", "The confirmed action is no longer available.", null, null);
            };
        } catch (ResponseStatusException failure) {
            return failure.getStatusCode().value() == HttpStatus.FORBIDDEN.value() ? forbidden() : unavailable(failure);
        } catch (RuntimeException failure) {
            return unavailable(failure);
        }
    }

    @FunctionalInterface
    public interface ConfirmedWriter {
        String CONTEXT_KEY = "focusbuddy.confirmedToolWriter";

        Result save(TaskCreationConfirmation confirmation);
    }

    private static Result invalid() {
        return new Result("INVALID_ARGUMENT", "Supply only title, optional category, and 2-5 nonblank steps within length limits.", null, null);
    }

    private static Result forbidden() {
        return new Result("FORBIDDEN", "Current user identity is unavailable.", null, null);
    }

    private static Result unavailable(RuntimeException failure) {
        LOG.warn("create_micro_task failed ({})", failure.getClass().getSimpleName());
        return new Result("UNAVAILABLE", "Task could not be saved. Retry the same confirmed action later.", null, null);
    }

    public record Result(String code, String message, PendingAction pendingAction, SavedTask task) {
        public static Result saved(TaskDetails task) {
            return new Result("SAVED", "Confirmed task saved; a retry may return the original task.", null,
                    new SavedTask(task.task().id(), task.task().status(), task.steps().size()));
        }
    }

    public record PendingAction(String type, UUID requestId, TaskCreateRequest candidate) { }

    public record SavedTask(long id, TaskStatus status, int stepCount) { }
}
