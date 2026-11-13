package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;

/** Maps session failures to stable HTTP codes without leaking SQL or ownership details. */
@RestControllerAdvice(assignableTypes = {SessionController.class, TaskSessionController.class})
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class SessionExceptionHandler {

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class, MethodArgumentNotValidException.class, IOException.class})
    ResponseEntity<ApiError> invalid() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请求内容无效，请核对后重试。");
    }

    @ExceptionHandler(BusinessDataException.class)
    ResponseEntity<ApiError> business(BusinessDataException failure) {
        return switch (failure.reason()) {
            case FORBIDDEN -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "无权操作该专注会话。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到可访问的专注会话。");
            case CONFLICT -> error(HttpStatus.CONFLICT, "CONFLICT", "当前专注状态不允许该操作，请刷新后重试。");
        };
    }

    // The partial unique index is the last line of defence for concurrent starts.
    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ApiError> duplicate() {
        return error(HttpStatus.CONFLICT, "CONFLICT", "已有进行中的专注或本次请求已处理，请刷新后重试。");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiError> rejected(ResponseStatusException failure) {
        if (failure.getStatusCode().value() == HttpStatus.FORBIDDEN.value()) {
            return error(HttpStatus.FORBIDDEN, "FORBIDDEN", "仅允许本机开发模式访问。");
        }
        return error(HttpStatus.valueOf(failure.getStatusCode().value()), "INVALID_REQUEST", "请求被拒绝。");
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    ResponseEntity<ApiError> storage() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "暂时无法保存专注状态，请稍后重试。");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected() {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务器处理失败，请稍后重试。");
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new ApiError(code, message));
    }

    public record ApiError(String code, String message) { }
}
