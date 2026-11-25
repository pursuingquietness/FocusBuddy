package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.controller.TaskSuggestionExceptionHandler.ApiError;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionJobConfiguration;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionJobService;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionJobService.RequestFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@Profile(TaskSuggestionJobConfiguration.PROFILE)
@ConditionalOnProperty(name = TaskSuggestionJobConfiguration.ENABLED, havingValue = "true")
@RequestMapping(value = TaskSuggestionJobController.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
public class TaskSuggestionJobController {
    static final String PATH = "/focusbuddy/task-suggestions/jobs";
    private static final Pattern UUID_KEY = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);
    private final TaskSuggestionJobService jobs;
    private final ObjectReader json;

    public TaskSuggestionJobController(TaskSuggestionJobService jobs, ObjectMapper json) {
        this.jobs = jobs;
        this.json = TaskSuggestionController.strictJson(json);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> submit(HttpServletRequest request) throws IOException {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.size() != 1) throw new IllegalArgumentException("Exactly one idempotency key required");
        UUID requestId = uuid(keys.getFirst());
        var job = jobs.submit(requestId, TaskSuggestionJobRequest.from(TaskSuggestionController.readJson(request, json)));
        return switch (job.status()) {
            case PENDING, RUNNING -> ResponseEntity.accepted()
                    .location(URI.create(request.getContextPath() + PATH + "/" + requestId))
                    .cacheControl(CacheControl.noStore()).body(job);
            case SUCCEEDED -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(job.result());
            case FAILED, REJECTED -> jobError(job.errorCode());
            case PARTIALLY_SUCCEEDED -> throw new IllegalStateException("Partial result on a suggestion job");
        };
    }

    @GetMapping("/{requestId}")
    public ResponseEntity<TaskSuggestionJobResponse> find(@PathVariable String requestId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.find(uuid(requestId)));
    }

    @ExceptionHandler({IllegalArgumentException.class, IOException.class})
    ResponseEntity<ApiError> invalidRequest() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "任务描述或请求键格式不正确。");
    }

    @ExceptionHandler(RequestFailure.class)
    ResponseEntity<ApiError> requestFailure(RequestFailure failure) {
        return switch (failure.reason()) {
            case FORBIDDEN -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前身份不可用。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到可访问的生成作业。");
            case CONFLICT -> error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "请求键已用于其他输入。");
            case EXPIRED -> error(HttpStatus.GONE, "RESULT_EXPIRED", "生成结果已过期，可以重新生成。");
        };
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError> storageUnavailable() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "暂时无法确认作业状态，请重试同一次请求。");
    }

    private static UUID uuid(String key) {
        if (!UUID_KEY.matcher(key).matches()) throw new IllegalArgumentException("Invalid request key");
        return UUID.fromString(key);
    }

    private static ResponseEntity<ApiError> jobError(ErrorCode code) {
        return switch (code) {
            case GLOBAL_RATE_LIMITED -> error(HttpStatus.TOO_MANY_REQUESTS, code.name(), "AI 请求较多，请稍后再试。");
            case GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, code.name(), "本次 AI 请求未发出，请稍后再试。");
            case USER_RATE_LIMITED ->
                    error(HttpStatus.TOO_MANY_REQUESTS, code.name(), "每分钟最多发起 5 次新的 AI 生成，请稍后再试，也可以先手动填写任务。");
            case ADMISSION_DENIED -> error(HttpStatus.FORBIDDEN, code.name(), "生成作业未获准执行。");
            case ADMISSION_UNAVAILABLE, ADMISSION_EXPIRED, MODEL_BUSY ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, code.name(), "生成暂不可用，可以手动填写或重新生成。");
            case MODEL_TIMEOUT -> error(HttpStatus.GATEWAY_TIMEOUT, code.name(), "模型等待超时。");
            case PROVIDER_OUTCOME_UNKNOWN ->
                    error(HttpStatus.BAD_GATEWAY, code.name(), "模型调用结果暂无法确认。");
            case MODEL_UNAVAILABLE, MODEL_NOT_SENT, INVALID_MODEL_OUTPUT ->
                    error(HttpStatus.BAD_GATEWAY, code.name(), "模型暂时无法提供有效建议。");
            case SCHEDULE_CONFLICT, MODEL_DISCONNECTED, CLIENT_DISCONNECTED, AGENT_INTERRUPTED,
                 AGENT_LIMIT_REACHED, TOOL_NOT_ALLOWED, TOOL_FAILURE, INVALID_EVIDENCE, EVIDENCE_UNAVAILABLE,
                 STORAGE_UNAVAILABLE -> throw new IllegalStateException("Schedule failure on a suggestion job");
        };
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }
}
