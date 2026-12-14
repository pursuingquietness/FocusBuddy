package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse;
import com.sharkat.aiagent.focusbuddy.service.FocusBuddyChatJobService.RequestKeyConflict;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.UUID;
import org.springframework.transaction.TransactionException;

@RestControllerAdvice(assignableTypes = FocusBuddyChatController.class)
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class FocusBuddyChatExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(FocusBuddyChatExceptionHandler.class);

    @ExceptionHandler({IllegalArgumentException.class, IOException.class})
    ResponseEntity<ApiError> invalidRequest(Exception failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请输入不超过 2000 字的 message。");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiError> identityFailure(ResponseStatusException failure) {
        return switch (failure.getStatusCode().value()) {
            case 403 -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前身份或请求来源不可用。");
            case 404 -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到对话作业。");
            case 409 -> error(HttpStatus.CONFLICT, "HELP_CONTEXT_STALE", "任务、步骤或专注已变化，请重新选择。");
            default -> error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法处理对话。");
        };
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError> storageFailure(Exception failure) {
        LOG.warn("FocusBuddy identity storage failed: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "身份存储暂时不可用，仍可稍后重试。");
    }

    @ExceptionHandler(FocusBuddyAgentException.class)
    ResponseEntity<ApiError> agentFailure(FocusBuddyAgentException failure) {
        return switch (failure.reason()) {
            case GLOBAL_RATE_LIMITED -> error(HttpStatus.TOO_MANY_REQUESTS, failure.reason().name(), "AI 请求较多，请稍后再试。");
            case GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED ->
                    error(HttpStatus.SERVICE_UNAVAILABLE, failure.reason().name(), "本次 AI 请求未发出，请稍后再试。");
            case MODEL_TIMEOUT -> error(HttpStatus.GATEWAY_TIMEOUT, "MODEL_TIMEOUT", "模型等待超时，仍可使用手动业务接口。");
            case MODEL_BUSY -> error(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_BUSY", "对话服务繁忙，请稍后重试。");
            case EVIDENCE_UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE, "EVIDENCE_UNAVAILABLE", "历史依据暂时无法复验，请稍后重试。");
            default -> error(HttpStatus.BAD_GATEWAY, failure.reason().name(), "对话或工具请求未完成，仍可使用手动业务接口。");
        };
    }

    @ExceptionHandler(RequestKeyConflict.class)
    ResponseEntity<ApiError> conflict() {
        return error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "该请求键已用于其他输入。");
    }

    @ExceptionHandler(ChatHttpFailure.class)
    ResponseEntity<ApiError> chatFailure(ChatHttpFailure failure) {
        return ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(failure.error);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpectedFailure(Exception failure) {
        LOG.error("Unexpected FocusBuddy chat failure: type={}", failure.getClass().getSimpleName());
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "暂时无法处理对话。");
    }

    ApiError streamFailure(Exception failure) {
        if (failure instanceof FocusBuddyAgentException agent) return agentFailure(agent).getBody();
        if (failure instanceof ResponseStatusException identity) return identityFailure(identity).getBody();
        if (failure instanceof ChatHttpFailure chat) return chat.error;
        if (failure instanceof DataAccessException || failure instanceof TransactionException) return storageFailure(failure).getBody();
        return unexpectedFailure(failure).getBody();
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(new ApiError(code, message, null, null, null));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApiError(String code, String message, UUID requestId, UUID jobId, String status) { }

    static final class ChatHttpFailure extends RuntimeException {
        private final HttpStatus status;
        private final ApiError error;

        ChatHttpFailure(HttpStatus status, String code, String message) {
            this(status, new ApiError(code, message, null, null, null));
        }

        private ChatHttpFailure(HttpStatus status, ApiError error) {
            super(error.code());
            this.status = status;
            this.error = error;
        }

        static ChatHttpFailure jobError(FocusBuddyChatJobResponse job) {
            var code = job.errorCode();
            HttpStatus status = switch (code) {
                case USER_RATE_LIMITED, GLOBAL_RATE_LIMITED -> HttpStatus.TOO_MANY_REQUESTS;
                case ADMISSION_DENIED -> HttpStatus.FORBIDDEN;
                case CLIENT_DISCONNECTED -> HttpStatus.CONFLICT;
                case MODEL_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
                case GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED, ADMISSION_UNAVAILABLE, ADMISSION_EXPIRED,
                     MODEL_BUSY, EVIDENCE_UNAVAILABLE, STORAGE_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
                default -> HttpStatus.BAD_GATEWAY;
            };
            String message = switch (status) {
                case TOO_MANY_REQUESTS -> "AI 请求较多，请稍后再试。";
                case GATEWAY_TIMEOUT -> "模型等待超时。";
                default -> "本次对话未完成，仍可手动操作。";
            };
            return new ChatHttpFailure(status,
                    new ApiError(code.name(), message, job.requestId(), job.jobId(), job.status().name()));
        }
    }
}
