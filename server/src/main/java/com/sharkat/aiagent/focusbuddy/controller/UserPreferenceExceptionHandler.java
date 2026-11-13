package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.core.NestedRuntimeException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLException;
import java.io.IOException;

@RestControllerAdvice(assignableTypes = UserPreferenceController.class)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class UserPreferenceExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(UserPreferenceExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, IOException.class})
    public ResponseEntity<ApiError> invalidRequest(Exception failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查偏好键、允许值和来源，不要传入额外字段或参数。");
    }

    @ExceptionHandler(BusinessDataException.class)
    public ResponseEntity<ApiError> businessFailure(BusinessDataException failure) {
        if (failure.reason() == BusinessDataException.Reason.FORBIDDEN) {
            return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。");
        }
        return unexpectedFailure(failure);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> identityFailure(ResponseStatusException failure) {
        if (failure.getStatusCode().value() == 403) {
            return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。");
        }
        return unexpectedFailure(failure);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    public ResponseEntity<ApiError> storageFailure(NestedRuntimeException failure) {
        Throwable cause = failure.getMostSpecificCause();
        LOG.warn("Preference storage failure: type={}, sqlState={}", failure.getClass().getSimpleName(),
                cause instanceof SQLException sql ? sql.getSQLState() : "unavailable");
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "存储服务暂时不可用，请稍后重试。");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpectedFailure(Exception failure) {
        LOG.error("Unexpected preference request failure: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法处理偏好，请稍后重试。");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    public record ApiError(String code, String message) { }
}
