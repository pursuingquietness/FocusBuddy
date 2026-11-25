package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService.ConfirmationFailure;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.core.NestedRuntimeException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.TransactionException;

import java.io.IOException;
import java.sql.SQLException;

@RestControllerAdvice(assignableTypes = TaskController.class)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class TaskExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(TaskExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, TypeMismatchException.class,
            HttpMessageNotReadableException.class, IOException.class})
    public ResponseEntity<ApiError> invalidRequest(Exception failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查请求编号、任务标题和步骤。");
    }

    @ExceptionHandler(BusinessDataException.class)
    public ResponseEntity<ApiError> businessFailure(BusinessDataException failure) {
        return switch (failure.reason()) {
            case FORBIDDEN -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到可访问的任务。");
            case CONFLICT -> error(HttpStatus.CONFLICT, "CONFLICT", "请求编号已用于其他内容，请核对本次操作。");
        };
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> identityFailure(ResponseStatusException failure) {
        if (failure.getStatusCode().value() == 403) return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前开发身份不可用。");
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法处理请求。");
    }

    @ExceptionHandler(ConfirmationFailure.class)
    public ResponseEntity<ApiError> confirmationFailure(ConfirmationFailure failure) {
        return switch (failure.reason()) {
            case CONFLICT -> error(HttpStatus.CONFLICT, "CONFIRMATION_CONFLICT", "此确认编号已被占用，请核对原候选。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "CONFIRMATION_NOT_FOUND", "未找到可确认的候选。");
            case INVALIDATED -> error(HttpStatus.GONE, "CONFIRMATION_INVALIDATED", "候选已过期或原任务已不可访问。");
        };
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<ApiError> storageFailure(NestedRuntimeException failure, HttpServletRequest request) {
        Throwable cause = failure.getMostSpecificCause();
        LOG.warn("Task storage failure: type={}, sqlState={}", failure.getClass().getSimpleName(),
                cause instanceof SQLException sql ? sql.getSQLState() : "unavailable");
        String code = TaskController.CREATE_MICRO_TASK.equals(request.getHeader(TaskController.CONFIRMATION_HEADER))
                ? "CONFIRMATION_UNAVAILABLE" : "STORAGE_UNAVAILABLE";
        return error(HttpStatus.SERVICE_UNAVAILABLE, code, "存储服务暂时不可用，请稍后重试。");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpectedFailure(Exception failure) {
        LOG.error("Unexpected task request failure: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法处理请求。");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    public record ApiError(String code, String message) { }
}
