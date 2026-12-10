package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** A narrow callback keeps parsing strict and treats a missing ToolContext as an unconfirmed proposal. */
public final class CreateMicroTaskTool implements FocusBuddyTool {
    private static final Logger LOG = LoggerFactory.getLogger(CreateMicroTaskTool.class);
    private static final int MAX_INPUT_BYTES = 16 * 1024;
    private static final Set<String> CANDIDATE_FIELDS = Set.of("title", "category", "steps", "paths");
    private static final Set<String> PATH_FIELDS = Set.of("label", "approach", "title", "category", "steps");
    private static final DefaultToolCallResultConverter RESULTS = new DefaultToolCallResultConverter();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("create_micro_task")
            .description("""
                    Call this tool directly whenever the user describes a task or goal they want to start, plan, or break down.
                    Propose a structured candidate with a title, optional category, and 2-5 ordered concrete steps;
                    do not only list steps or paths in a plain-text reply or wait for the user to ask to save.
                    For an abstract task with multiple ways to complete it, supply 2-3 genuinely distinct options in
                    paths (1-2 for simple tasks; do not pad with repetitive paths) and put the default path's steps in steps.
                    For multiple independent big tasks in one user message, call create_micro_task once per big task
                    in the same round, at most 4 calls per turn.
                    A proposal returns PENDING_CONFIRMATION with a pendingAction containing a requestId and normalized
                    candidate. It does not save a task, grant confirmation, or authorize starting a timer.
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
                               "description":"2-5 ordered nonblank actions, each at most 500 Unicode code points"},
                      "paths":{"type":["array","null"],"minItems":1,"maxItems":3,"items":{
                        "type":"object",
                        "properties":{
                          "label":{"type":"string","description":"Short path name, 1-40 Unicode code points"},
                          "approach":{"type":"string","description":"One-sentence strategy summary, 1-200 Unicode code points"},
                          "title":{"type":["string","null"],"description":"Optional path-specific title, 1-200 code points; defaults to top-level title"},
                          "category":{"type":["string","null"],"description":"Optional category, 1-64 code points; defaults to top-level category"},
                          "steps":{"type":"array","minItems":2,"maxItems":5,"items":{"type":"string"},
                                   "description":"2-5 ordered nonblank actions, each at most 500 Unicode code points"}
                        },
                        "required":["label","approach","steps"],
                        "additionalProperties":false
                      },"description":"Optional 1-3 distinct completion paths for this task"}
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
        var proposal = readProposal(input, candidateId);
        if (proposal == null) {
            return new Invocation(null, () -> RESULTS.convert(invalid(), Result.class));
        }
        String fingerprint = proposal.candidate().fingerprint();
        Object key = proposal.paths().isEmpty() ? fingerprint : List.of(fingerprint, proposal.paths());
        return new Invocation(key, () -> RESULTS.convert(execute(proposal, context), Result.class));
    }

    private Proposal readProposal(String input, UUID candidateId) {
        try {
            if (input == null || input.length() > MAX_INPUT_BYTES
                    || input.getBytes(StandardCharsets.UTF_8).length > MAX_INPUT_BYTES) {
                return null;
            }
            var body = json.readTree(input);
            if (body == null || !body.isObject()
                    || body.properties().stream().anyMatch(field -> !CANDIDATE_FIELDS.contains(field.getKey()))) return null;
            String title = readText(body.get("title"));
            String category = readOptionalText(body.get("category"), null);
            var paths = readPaths(body.get("paths"), candidateId, title, category);
            var steps = body.get("steps");
            if (!paths.isEmpty() && (steps == null || steps.isNull())) {
                var first = paths.getFirst();
                return new Proposal(new CreateTaskCommand(candidateId, title,
                        category == null ? first.category() : category, first.steps()), paths);
            }
            return new Proposal(new CreateTaskCommand(candidateId, title, category, readSteps(steps)), paths);
        } catch (IOException | IllegalArgumentException failure) {
            return null;
        }
    }

    private static List<TaskPathOption> readPaths(JsonNode node, UUID candidateId, String rootTitle, String rootCategory) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray() || node.isEmpty() || node.size() > 3) throw new IllegalArgumentException("Invalid paths");

        var paths = new ArrayList<TaskPathOption>();
        var labels = new HashSet<String>();
        for (var path : node) {
            if (!path.isObject() || path.properties().stream().anyMatch(field -> !PATH_FIELDS.contains(field.getKey()))) {
                throw new IllegalArgumentException("Invalid path");
            }
            var command = new CreateTaskCommand(candidateId, readOptionalText(path.get("title"), rootTitle),
                    readOptionalText(path.get("category"), rootCategory), readSteps(path.get("steps")));
            var option = new TaskPathOption(readText(path.get("label")), readText(path.get("approach")),
                    command.title(), command.category(), command.steps());
            if (!labels.add(option.label().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Duplicate path label");
            }
            paths.add(option);
        }
        return List.copyOf(paths);
    }

    private static List<String> readSteps(JsonNode node) {
        if (node == null || !node.isArray()) throw new IllegalArgumentException("Invalid steps");
        var steps = new ArrayList<String>();
        for (var step : node) steps.add(readText(step));
        return steps;
    }

    private static String readText(JsonNode node) {
        if (node == null || !node.isTextual()) throw new IllegalArgumentException("Expected text");
        return node.textValue();
    }

    private static String readOptionalText(JsonNode node, String fallback) {
        return node == null || node.isNull() ? fallback : readText(node);
    }

    private static String normalizePathText(String value, int maxCodePoints) {
        String normalized = Objects.requireNonNull(value).strip();
        if (normalized.isBlank() || normalized.indexOf('\0') >= 0
                || normalized.codePointCount(0, normalized.length()) > maxCodePoints) {
            throw new IllegalArgumentException("Invalid path text");
        }
        return normalized;
    }

    private Result execute(Proposal proposal, ToolContext context) {
        try {
            var candidate = proposal.candidate();
            var user = identity.currentUser();
            if (user == null || user.id() <= 0 || user.status() != UserStatus.ACTIVE) return forbidden();
            Object supplied = context == null ? null : context.getContext().get(TaskCreationConfirmation.CONTEXT_KEY);
            if (!(supplied instanceof TaskCreationConfirmation confirmation) || !confirmation.matches(user.id(), candidate)) {
                var draft = new TaskCreateRequest(candidate.title(), candidate.category(), candidate.steps());
                return new Result("PENDING_CONFIRMATION", "Ask the user to confirm this exact candidate before saving.",
                        new PendingAction("CREATE_MICRO_TASK", candidate.requestId(), draft, proposal.paths()), null);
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

    private record Proposal(CreateTaskCommand candidate, List<TaskPathOption> paths) { }

    public record TaskPathOption(String label, String approach, String title, String category, List<String> steps) {
        public TaskPathOption {
            label = normalizePathText(label, 40);
            approach = normalizePathText(approach, 200);
            Objects.requireNonNull(title);
            Objects.requireNonNull(category);
            steps = List.copyOf(steps);
        }
    }

    public record PendingAction(
            String type,
            UUID requestId,
            TaskCreateRequest candidate,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<TaskPathOption> paths
    ) {
        public PendingAction(String type, UUID requestId, TaskCreateRequest candidate) {
            this(type, requestId, candidate, List.of());
        }

        public PendingAction {
            paths = paths == null ? List.of() : List.copyOf(paths);
        }
    }

    public record SavedTask(long id, TaskStatus status, int stepCount) { }
}
