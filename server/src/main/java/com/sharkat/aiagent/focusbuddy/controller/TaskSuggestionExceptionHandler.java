package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

@RestControllerAdvice(assignableTypes = TaskSuggestionController.class)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class TaskSuggestionExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(TaskSuggestionExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, IOException.class})
    public ResponseEntity<ApiError> invalidRequest(Exception failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请输入不超过 2000 字的任务描述。");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> unavailableIdentity(ResponseStatusException failure) {
        if (failure.getStatusCode().value() == 403) return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。");
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法生成建议。");
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ApiError> unavailableStorage(DataAccessException failure) {
        LOG.warn("Suggestion identity storage unavailable: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "身份存储暂时不可用，请稍后重试。");
    }

    @ExceptionHandler(TaskSuggestionException.class)
    public ResponseEntity<ApiError> modelFailure(TaskSuggestionException failure) {
        return switch (failure.reason()) {
            case GLOBAL_RATE_LIMITED -> error(HttpStatus.TOO_MANY_REQUESTS, failure.reason().name(), "AI 请求较多，请稍后再试。");
            case GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, failure.reason().name(), "本次 AI 请求未发出，请稍后再试。");
            case INVALID_MODEL_OUTPUT -> error(HttpStatus.BAD_GATEWAY, "INVALID_MODEL_OUTPUT", "模型建议格式不合要求，请手动填写或重新尝试。");
            case MODEL_UNAVAILABLE -> error(HttpStatus.BAD_GATEWAY, "MODEL_UNAVAILABLE", "模型服务暂时不可用，仍可手动保存任务。");
            case MODEL_TIMEOUT -> error(HttpStatus.GATEWAY_TIMEOUT, "MODEL_TIMEOUT", "模型等待超时，仍可手动保存任务。");
            case MODEL_BUSY -> error(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_BUSY", "建议服务正在处理其他请求，请稍后再试。");
        };
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpectedFailure(Exception failure) {
        LOG.error("Unexpected suggestion failure: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法生成建议。");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    public record ApiError(String code, String message) { }
}
