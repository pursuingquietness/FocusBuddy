package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleGenerationJob;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.schedule.ReminderData;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleReminderService;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleService;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.UUID;
import java.util.regex.Pattern;
import java.time.LocalDate;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping("/focusbuddy/schedule")
public class ScheduleController {
    private static final Pattern UUID_KEY = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);
    private final ScheduleService service;
    private final ScheduleReminderService reminders;
    private final ObjectMapper json;

    public ScheduleController(ScheduleService service, ScheduleReminderService reminders, ObjectMapper json) {
        this.service = service;
        this.reminders = reminders;
        this.json = json;
    }

    @GetMapping("/reminders")
    public ResponseEntity<ReminderData.State> reminders(HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(reminders.get());
    }

    @PutMapping(value = "/reminders/lead", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReminderData.State> reminderLead(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(reminders.setLead(read(request, ReminderData.Lead.class)));
    }

    @PostMapping(value = "/reminders/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReminderData.State> reminderAction(@PathVariable long id, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(reminders.change(id, read(request, ReminderData.Change.class)));
    }

    @GetMapping("/{date}")
    public ResponseEntity<View> get(@PathVariable LocalDate date, @RequestParam String zone, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.get(date, zone));
    }

    @PostMapping(value = "/{date}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> change(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (!service.jobsEnabled()) return response(service.change(date, read(request, Change.class)));
        var body = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(requestBytes(request));
        if (!(body instanceof ObjectNode fields)) throw new IOException("Expected a schedule request object");
        var force = fields.remove("forceNew");
        Change command = json.readerFor(Change.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(fields.traverse(json));
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        boolean aiGeneration = command.action() == Action.GENERATE && Boolean.TRUE.equals(command.ai());
        if (force != null && (!aiGeneration || !force.isBoolean())) throw new IllegalArgumentException("forceNew 须为 JSON 布尔值。");
        if (command.action() != Action.GENERATE ||
                (!aiGeneration && (keys.size() != 1 || !UUID_KEY.matcher(keys.getFirst()).matches()))) {
            return response(service.change(date, command));
        }
        if (aiGeneration && !fields.path("ai").isBoolean()) throw new IllegalArgumentException("ai 须为 JSON 布尔值。");
        if (keys.size() > 1) throw new IllegalArgumentException("只允许一个日程请求键。");
        UUID key = keys.isEmpty() ? null : uuid(keys.getFirst());
        ScheduleGenerationJob.Submission submission;
        try {
            submission = service.submitGeneration(date, command, key, force != null && force.booleanValue());
        } catch (TransactionException failure) {
            return storage();
        }
        if (submission.job() == null) return response(submission.view());
        var job = submission.job();
        return switch (job.status()) {
            case PENDING, RUNNING -> ResponseEntity.accepted().location(
                            URI.create(request.getContextPath() + "/focusbuddy/schedule/jobs/" + key))
                    .cacheControl(CacheControl.noStore()).body(job);
            case SUCCEEDED -> response(job);
            case FAILED, REJECTED -> jobError(job.errorCode());
            case PARTIALLY_SUCCEEDED -> throw new IllegalStateException("Partial result on a schedule job");
        };
    }

    @GetMapping("/jobs/{requestId}")
    public ResponseEntity<?> job(@PathVariable String requestId, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (!service.jobsEnabled()) throw new BusinessDataException(BusinessDataException.Reason.NOT_FOUND);
        try {
            return response(service.findGeneration(uuid(requestId)));
        } catch (TransactionException failure) {
            return storage();
        }
    }

    private static UUID uuid(String key) {
        if (!UUID_KEY.matcher(key).matches()) throw new IllegalArgumentException("日程请求键须为 UUID。");
        return UUID.fromString(key);
    }

    @PutMapping(value = "/{date}/estimate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> estimate(@PathVariable LocalDate date, @RequestParam String zone,
                                         HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.estimate(date, zone, read(request, Estimate.class)));
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        return json.readerFor(type).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(requestBytes(request));
    }

    private static byte[] requestBytes(HttpServletRequest request) throws IOException {
        var bytes = request.getInputStream().readNBytes(65_537);
        if (bytes.length > 65_536) throw new IllegalArgumentException("日程请求过大。");
        return bytes;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<TaskExceptionHandler.ApiError> invalid(IllegalArgumentException failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULE", failure.getMessage());
    }

    @ExceptionHandler({IOException.class, TypeMismatchException.class})
    ResponseEntity<TaskExceptionHandler.ApiError> malformed() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查日期和日程请求格式。");
    }

    @ExceptionHandler(BusinessDataException.class)
    ResponseEntity<TaskExceptionHandler.ApiError> business(BusinessDataException failure) {
        return switch (failure.reason()) {
            case CONFLICT -> error(HttpStatus.CONFLICT, "SCHEDULE_CONFLICT", "日程或提醒状态已变化，请刷新后核对。");
            case FORBIDDEN -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前账号不可用。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到可访问的日程。");
        };
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    ResponseEntity<TaskExceptionHandler.ApiError> storage() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "日程存储暂时不可用，请稍后重试。");
    }

    @ExceptionHandler(ScheduleGenerationJob.Unavailable.class)
    ResponseEntity<TaskExceptionHandler.ApiError> unavailable(ScheduleGenerationJob.Unavailable failure) {
        var expired = failure.reason() == ScheduleGenerationJob.Unavailable.Reason.EXPIRED;
        return error(HttpStatus.GONE, expired ? "RESULT_EXPIRED" : "RESULT_UNAVAILABLE",
                expired ? "日程作业结果已过期。" : "日程作业引用的内容已失效，请刷新日程。");
    }

    private static ResponseEntity<TaskExceptionHandler.ApiError> jobError(ErrorCode code) {
        return switch (code) {
            case SCHEDULE_CONFLICT -> error(HttpStatus.CONFLICT, code.name(), "日程或反馈依据已变化，请刷新后核对。");
            case GLOBAL_RATE_LIMITED -> error(HttpStatus.TOO_MANY_REQUESTS, code.name(), "AI 请求较多，请稍后再试。");
            case GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, code.name(), "本次 AI 请求未发出，请稍后再试。");
            case USER_RATE_LIMITED ->
                    error(HttpStatus.TOO_MANY_REQUESTS, code.name(), "每分钟最多发起 5 次新的 AI 生成，请稍后再试，也可以先使用规则排程。");
            case ADMISSION_DENIED -> error(HttpStatus.FORBIDDEN, code.name(), "日程作业未获准执行。");
            case ADMISSION_UNAVAILABLE, ADMISSION_EXPIRED, MODEL_BUSY ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, code.name(), "日程生成暂不可用，可以重新生成。");
            case MODEL_TIMEOUT -> error(HttpStatus.GATEWAY_TIMEOUT, code.name(), "模型等待超时。");
            case PROVIDER_OUTCOME_UNKNOWN, MODEL_NOT_SENT, MODEL_UNAVAILABLE, INVALID_MODEL_OUTPUT ->
                    error(HttpStatus.BAD_GATEWAY, code.name(), "本次日程模型调用未生成可确认结果。");
            case MODEL_DISCONNECTED, CLIENT_DISCONNECTED, AGENT_INTERRUPTED, AGENT_LIMIT_REACHED,
                 TOOL_NOT_ALLOWED, TOOL_FAILURE, INVALID_EVIDENCE, EVIDENCE_UNAVAILABLE, STORAGE_UNAVAILABLE ->
                    throw new IllegalStateException("Agent failure on a schedule job");
        };
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<TaskExceptionHandler.ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new TaskExceptionHandler.ApiError(code, message));
    }
}
