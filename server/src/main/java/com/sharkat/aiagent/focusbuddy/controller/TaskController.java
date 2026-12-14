package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.FeedbackListResponse;
import com.sharkat.aiagent.focusbuddy.dto.FeedbackRequest;
import com.sharkat.aiagent.focusbuddy.dto.FeedbackResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskCreateRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskDeadline;
import com.sharkat.aiagent.focusbuddy.dto.OrderChange;
import com.sharkat.aiagent.focusbuddy.dto.StepOrderResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskListResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskResponse;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/tasks", produces = MediaType.APPLICATION_JSON_VALUE)
public class TaskController {
    static final String CONFIRMATION_HEADER = "FocusBuddy-Task-Confirmation";
    static final String CREATE_MICRO_TASK = "CREATE_MICRO_TASK";
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final Pattern UUID_KEY = Pattern.compile("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final BusinessDataService service;
    private final ObjectReader json;

    public TaskController(BusinessDataService service, ObjectMapper mapper) {
        this.service = service;
        // Scope strict parsing to these endpoints; do not alter shared chat JSON defaults.
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                    @RequestHeader(value = CONFIRMATION_HEADER, required = false) String confirmation,
                                    HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (key == null || !UUID_KEY.matcher(key).matches()) throw new IllegalArgumentException("Invalid request key");
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Task request is too large");
        var command = TaskCreateRequest.from(json.readTree(body)).command(UUID.fromString(key));
        if (confirmation != null) {
            if (!CREATE_MICRO_TASK.equals(confirmation)) throw new IllegalArgumentException("Invalid confirmation type");
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.confirmCandidate(command));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TaskResponse.from(service.createTask(command)));
    }

    @GetMapping
    public ResponseEntity<TaskListResponse> list(@RequestParam(value = "limit", defaultValue = "20") int limit,
                                                 @RequestParam(value = "beforeId", required = false) Long beforeId,
                                                 @RequestParam(value = "deadlineOrder", required = false) String deadlineOrder,
                                                 @RequestParam(value = "sort", required = false) String sort,
                                                 @RequestParam(value = "cursor", required = false) String cursor,
                                                 HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (limit < 1 || limit > BusinessDataService.MAX_PAGE_SIZE) throw new IllegalArgumentException("Invalid task page size");
        if (beforeId != null && beforeId <= 0) throw new IllegalArgumentException("Invalid task page cursor");
        boolean ordered = deadlineOrder != null || sort != null;
        if ((!ordered && cursor != null) || (ordered && beforeId != null) || (sort != null && deadlineOrder != null)) {
            throw new IllegalArgumentException("Invalid task page cursor");
        }
        var page = sort != null ? service.listRankedTasks(limit, sort, cursor)
                : deadlineOrder != null ? service.listTasksByDeadline(limit, deadlineOrder, cursor)
                : service.listTasks(limit, beforeId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TaskListResponse.from(page));
    }

    @PutMapping(value = "/order", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Long>> reorderTasks(HttpServletRequest request) throws IOException {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("orderVersion", service.reorderTasks(readOrderChange(request))));
    }

    @GetMapping("/{id}/step-order")
    public ResponseEntity<StepOrderResponse> getStepOrder(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.getStepOrdering(id));
    }

    @PutMapping(value = "/{id}/step-order", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<StepOrderResponse> reorderSteps(@PathVariable("id") long id, HttpServletRequest request)
            throws IOException {
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.reorderSteps(id, readOrderChange(request)));
    }

    private OrderChange readOrderChange(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        byte[] body = request.getInputStream().readNBytes(1025);
        if (body.length > 1024) throw new IllegalArgumentException("Order request is too large");
        return OrderChange.from(json.readTree(body));
    }

    @PutMapping(value = "/{id}/deadline", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TaskResponse> setTaskDeadline(@PathVariable("id") long id, HttpServletRequest request)
            throws IOException {
        return updateDeadline(id, null, request);
    }

    @PutMapping(value = "/{id}/steps/{stepId}/deadline", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TaskResponse> setStepDeadline(@PathVariable("id") long id, @PathVariable("stepId") long stepId,
                                                        HttpServletRequest request) throws IOException {
        return updateDeadline(id, stepId, request);
    }

    private ResponseEntity<TaskResponse> updateDeadline(long id, Long stepId, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        byte[] body = request.getInputStream().readNBytes(1025);
        if (body.length > 1024) throw new IllegalArgumentException("Deadline request is too large");
        var deadline = TaskDeadline.fromEdit(json.readTree(body));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(TaskResponse.from(service.updateDeadline(id, stepId, deadline)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<TaskResponse> get(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        var details = service.getTask(id).orElseThrow(() -> new BusinessDataException(BusinessDataException.Reason.NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TaskResponse.from(details));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<TaskResponse> completeTask(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TaskResponse.from(service.completeTask(id)));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<TaskResponse> cancelTask(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TaskResponse.from(service.cancelTask(id)));
    }

    @PostMapping(value = "/{id}/feedback", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<FeedbackResponse> reportFeedback(@PathVariable("id") long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, HttpServletRequest request)
            throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Feedback request is too large");
        var input = FeedbackRequest.from(json.readTree(body));
        if (key != null && !UUID_KEY.matcher(key).matches()) throw new IllegalArgumentException("Invalid request key");
        var event = key == null ? service.reportFeedback(id, input) : service.reportFeedback(id, input, UUID.fromString(key));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(FeedbackResponse.from(event));
    }

    @GetMapping("/{id}/feedback/requests/{requestId}")
    public ResponseEntity<FeedbackResponse> feedbackRequest(@PathVariable("id") long id,
            @PathVariable("requestId") String key, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (!UUID_KEY.matcher(key).matches()) throw new IllegalArgumentException("Invalid request key");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(FeedbackResponse.from(service.feedbackRequest(id, UUID.fromString(key))));
    }

    @GetMapping("/{id}/feedback")
    public ResponseEntity<FeedbackListResponse> listFeedback(@PathVariable("id") long id,
                                                             @RequestParam(value = "limit", defaultValue = "10") int limit,
                                                             HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        if (limit < 1 || limit > BusinessDataService.MAX_FEEDBACK_READ) throw new IllegalArgumentException("Invalid feedback read size");
        var items = service.listFeedback(id, limit).stream().map(FeedbackResponse::from).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("FocusBuddy-Feedback-Keys", "v1")
                .body(new FeedbackListResponse(items));
    }

    @PostMapping("/{id}/steps/{stepId}/complete")
    public ResponseEntity<TaskResponse> completeStep(@PathVariable("id") long id, @PathVariable("stepId") long stepId,
                                                     HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid task ID");
        if (stepId <= 0) throw new IllegalArgumentException("Invalid step ID");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(TaskResponse.from(service.completeStep(id, stepId)));
    }

}
