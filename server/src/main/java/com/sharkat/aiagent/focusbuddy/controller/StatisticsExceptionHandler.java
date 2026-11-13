package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

@RestControllerAdvice(assignableTypes = StatisticsController.class)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class StatisticsExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(StatisticsExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, IOException.class})
    public ResponseEntity<ApiError> invalid(Exception failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请提供带时区且精确到微秒以内的 from、to，区间须大于零且不超过 366 天，不接受额外输入。");
    }

    @ExceptionHandler(BusinessDataException.class)
    public ResponseEntity<ApiError> business(BusinessDataException failure) {
        return failure.reason() == BusinessDataException.Reason.FORBIDDEN
                ? error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。") : unexpected(failure);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> identity(ResponseStatusException failure) {
        return failure.getStatusCode().value() == 403
                ? error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。") : unexpected(failure);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    public ResponseEntity<ApiError> storage(Exception failure) {
        LOG.warn("Statistics storage failure: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "存储服务暂时不可用，请稍后重试。");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception failure) {
        LOG.error("Unexpected statistics failure: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法读取统计，请稍后重试。");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    public record ApiError(String code, String message) { }
}
