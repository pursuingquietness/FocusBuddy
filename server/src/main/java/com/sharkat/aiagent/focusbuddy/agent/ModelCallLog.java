package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.dashscope.api.DashScopeApi;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Denied;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter.Permit;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import org.slf4j.Logger;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.netty.Connection;
import reactor.netty.http.client.PrematureCloseException;

import java.net.ConnectException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Only allowlisted metadata crosses the logging boundary. */
public final class ModelCallLog {
    static final String UNAVAILABLE = "unavailable";
    private static final Set<String> FINISH_REASONS = Set.of(
            "stop", "tool_calls", "length", "content_filter", "function_call", "tool_call");

    private final long start = System.nanoTime();
    private final EntryPoint entryPoint;
    private final String traceId;
    private final int round;
    private final Mode mode;
    private final List<HttpAttempt> attempts = new ArrayList<>();
    private Long submitted;
    private Long workerStarted;
    private Long firstProviderFrame;
    private Long firstVisibleToken;
    private int logicalAttempts;
    private UUID latestAttemptId;
    private boolean sealed;
    private boolean finished;
    private Long sendBeforeNanos;
    private Connection streamConnection;
    private String finishReason = UNAVAILABLE;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;
    private boolean providerUsage;
    private Long outputChars;
    private Long toolCalls;
    private String model;
    private String exceptionType = UNAVAILABLE;
    private Failure failure = Failure.NONE;
    private Failure finalFailure = Failure.NONE;

    public enum EntryPoint {
        CHAT("chat"), CHAT_STREAM("chat_stream"), TASK_SUGGESTION("task_suggestion"),
        SCHEDULE_GENERATE("schedule_generate");

        private final String label;

        EntryPoint(String label) { this.label = label; }
    }

    public enum Mode { SYNC, STREAM }
    public enum ProviderOutcome {
        NOT_SENT("not_sent"), UNKNOWN("unknown"), RESPONSE_OBSERVED("response_observed");

        private final String label;

        ProviderOutcome(String label) { this.label = label; }
    }

    public enum Failure {
        NONE, WORKER_REJECTED, BUSINESS_DEADLINE, CANCELLED, CONNECT_TIMEOUT, CONNECT_FAILED,
        READ_IDLE_TIMEOUT, TRANSPORT_TIMEOUT, HTTP_RATE_LIMITED, HTTP_ERROR, UPSTREAM_DISCONNECT, MODEL_FAILED,
        INVALID_RESPONSE, GLOBAL_RATE_LIMITED, GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED
    }

    private volatile java.util.function.ToLongFunction<UUID> beforeSend;

    void beforeSend(java.util.function.ToLongFunction<UUID> fence) {
        beforeSend = fence;
    }

    boolean hasSendFence() { return beforeSend != null; }

    void fenceSend(UUID attemptId) {
        var fence = beforeSend;
        if (fence != null && !limitSendingUntil(fence.applyAsLong(attemptId))) {
            throw new java.util.concurrent.CancellationException();
        }
    }

    private ModelCallLog(EntryPoint entryPoint, String traceId, int round, Mode mode) {
        this.entryPoint = entryPoint;
        this.traceId = traceId;
        this.round = round;
        this.mode = mode;
    }

    public static ModelCallLog start(EntryPoint entryPoint, String traceId, int round, Mode mode) {
        String safeId = traceId == null ? UNAVAILABLE : traceId;
        try {
            safeId = UUID.fromString(safeId).toString();
        } catch (IllegalArgumentException invalidId) {
            safeId = UNAVAILABLE;
        }
        return new ModelCallLog(entryPoint, safeId, round, mode);
    }

    public synchronized void model(String name) { model = modelName(name); }

    public synchronized void submitting() { submitted = System.nanoTime(); }

    public synchronized boolean startWorker() {
        if (sealed) return false;
        workerStarted = System.nanoTime();
        return true;
    }

    public synchronized boolean limitSendingUntil(long deadlineNanos) {
        if (sealed || System.nanoTime() - deadlineNanos >= 0) return false;
        sendBeforeNanos = deadlineNanos;
        return true;
    }

    synchronized boolean started() { return workerStarted != null; }

    public synchronized void failed(Failure category, Throwable cause) {
        if (finished) return;
        failure = category;
        if (cause != null) exceptionType = cause.getClass().getSimpleName();
    }

    public synchronized void failedIfUnset(Failure category, Throwable cause) {
        if (failure == Failure.NONE) failed(category, cause);
    }

    synchronized String exceptionType() { return exceptionType; }

    public void abort() {
        Connection connection;
        synchronized (this) {
            sealed = true;
            connection = streamConnection;
            streamConnection = null;
        }
        if (connection != null) connection.dispose();
    }

    synchronized int beginLogicalAttempt(UUID attemptId) {
        if (sealed) throw new java.util.concurrent.CancellationException();
        latestAttemptId = attemptId;
        return ++logicalAttempts;
    }

    synchronized HttpAttempt beginHttpAttempt(int logicalAttempt, UUID attemptId, Connection connection) {
        if (sealed) throw new java.util.concurrent.CancellationException();
        if (mode == Mode.STREAM) streamConnection = connection;
        var attempt = new HttpAttempt(logicalAttempt, attempts.size() + 1, attemptId);
        attempts.add(attempt);
        return attempt;
    }

    synchronized void providerFrame(Integer input, Integer output, Integer total) {
        if (finished) return;
        if (firstProviderFrame == null) firstProviderFrame = System.nanoTime();
        if (input != null || output != null || total != null) {
            providerUsage = true;
            promptTokens = input;
            completionTokens = output;
            totalTokens = total;
        }
    }

    synchronized void visibleToken() {
        if (!finished && firstVisibleToken == null) firstVisibleToken = System.nanoTime();
    }

    public synchronized void observe(ChatResponse response) {
        if (response == null || finished) return;
        var reportedUsage = response.getMetadata().getUsage();
        if (!providerUsage && reportedUsage != null && !(reportedUsage instanceof EmptyUsage)) {
            if (reportedUsage.getNativeUsage() instanceof DashScopeApi.TokenUsage nativeUsage) {
                promptTokens = validTokenCount(nativeUsage.inputTokens());
                completionTokens = validTokenCount(nativeUsage.outputTokens());
                totalTokens = validTokenCount(nativeUsage.totalTokens());
            } else {
                promptTokens = validTokenCount(reportedUsage.getPromptTokens());
                completionTokens = validTokenCount(reportedUsage.getCompletionTokens());
                totalTokens = validTokenCount(reportedUsage.getTotalTokens());
            }
        }
        if (response.getResults().size() != 1) return;
        var result = response.getResult();
        String finish = result.getMetadata().getFinishReason();
        if (finish != null && !finish.isBlank() && !"null".equalsIgnoreCase(finish)) {
            String normalized = finish.toLowerCase(Locale.ROOT);
            finishReason = FINISH_REASONS.contains(normalized) ? normalized : "other";
        }
        var output = result.getOutput();
        if (output == null) return;
        if (output.getText() != null) outputChars = (outputChars == null ? 0L : outputChars) + output.getText().length();
        if (output.getToolCalls() != null) toolCalls = (toolCalls == null ? 0L : toolCalls) + output.getToolCalls().size();
    }

    public synchronized ProviderOutcome providerOutcome() {
        if (attempts.stream().anyMatch(attempt -> attempt.outcome() == ProviderOutcome.UNKNOWN)) {
            return ProviderOutcome.UNKNOWN;
        }
        return attempts.stream().anyMatch(attempt -> attempt.outcome() == ProviderOutcome.RESPONSE_OBSERVED)
                ? ProviderOutcome.RESPONSE_OBSERVED : ProviderOutcome.NOT_SENT;
    }

    public synchronized Long ttftMs() {
        Long firstWrite = attempts.stream().map(attempt -> attempt.writing).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        if (firstWrite == null || firstVisibleToken == null) return null;
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(firstVisibleToken - firstWrite));
    }

    public synchronized Integer promptTokens() { return promptTokens; }

    public synchronized Integer completionTokens() { return completionTokens; }

    public synchronized Integer totalTokens() { return totalTokens; }

    public synchronized void finish(Logger logger, String status, boolean complete) {
        if (finished) return;
        finished = true;
        sealed = true;
        var last = attempts.isEmpty() ? null : attempts.getLast();
        if (complete && last != null && last.httpStatus != null) last.responseFinished = true;
        Long firstWrite = attempts.stream().map(attempt -> attempt.writing).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        long sent = attempts.stream().filter(attempt -> attempt.sent).count();
        Failure resolved = failure;
        if ((resolved == Failure.NONE || resolved == Failure.MODEL_FAILED)
                && last != null && last.httpStatus != null && last.httpStatus >= 400) {
            resolved = last.httpStatus == 429 ? Failure.HTTP_RATE_LIMITED : Failure.HTTP_ERROR;
        }
        if (resolved == Failure.NONE && !complete && !"SUCCESS".equals(status)) resolved = Failure.MODEL_FAILED;
        finalFailure = resolved;
        for (var attempt : attempts) {
            logger.info("event=focusbuddy_qwen_http_attempt entryPoint={} requestId={} round={} mode={} logicalAttempt={} "
                            + "httpAttempt={} transportAttempt={} sendStage={} providerOutcome={} httpStatus={} elapsedMs={} attemptId={}",
                    entryPoint.label, traceId, round, mode, attempt.logical, attempt.number, attempt.transport,
                    attempt.stage(), attempt.outcome().label, available(attempt.httpStatus),
                    since(attempt.prepared, attempt.ended == null ? System.nanoTime() : attempt.ended), attempt.id);
        }
        logger.info("event=focusbuddy_model_call entryPoint={} requestId={} round={} model={} status={} elapsedMs={} "
                        + "finishReason={} outputChars={} toolCalls={} promptTokens={} completionTokens={} totalTokens={} "
                        + "modelCallStarted={} responseComplete={} exceptionType={} mode={} submitMs={} handoffMs={} "
                        + "logicalAttempts={} httpAttempts={} sentRequests={} sendStage={} providerOutcome={} "
                        + "httpStatus={} failureCategory={} firstProviderFrameMs={} ttftMs={} usageStatus={} latestAttemptId={}",
                entryPoint.label, traceId, round, modelName(model), status, elapsedMs(start), finishReason,
                available(outputChars), available(toolCalls), available(promptTokens), available(completionTokens),
                available(totalTokens), started(), complete, exceptionType, mode, since(start, submitted),
                since(submitted, workerStarted), logicalAttempts, attempts.size(), sent,
                last == null ? "NOT_SENT" : last.stage(), last == null ? ProviderOutcome.NOT_SENT.label : last.outcome().label,
                available(last == null ? null : last.httpStatus), finalFailure, since(firstWrite, firstProviderFrame),
                since(firstWrite, firstVisibleToken),
                usageStatus(), latestAttemptId == null ? UNAVAILABLE : latestAttemptId);
    }

    public synchronized CallSummary summary() {
        return new CallSummary(round, modelName(model), providerOutcome(),
                finished ? finalFailure : failure, promptTokens, completionTokens, totalTokens, usageStatus());
    }

    public record CallSummary(int round, String model, ProviderOutcome providerOutcome, Failure failure,
                              Integer promptTokens, Integer completionTokens, Integer totalTokens,
                              String usageStatus) {}

    private String usageStatus() {
        if (promptTokens == null && completionTokens == null && totalTokens == null) return "unknown";
        return promptTokens == null || completionTokens == null || totalTokens == null ? "partial" : "reported";
    }

    private static Integer validTokenCount(Integer value) {
        return value != null && value >= 0 ? value : null;
    }

    private static Object since(Long from, Long until) {
        return from == null || until == null ? UNAVAILABLE : TimeUnit.NANOSECONDS.toMillis(until - from);
    }

    private static Object available(Number value) {
        return value == null ? UNAVAILABLE : value;
    }

    private static String modelName(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,79}") ? value : UNAVAILABLE;
    }

    static long elapsedMs(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    static boolean isTimeout(Throwable failure) {
        var category = classify(failure);
        return category == Failure.CONNECT_TIMEOUT || category == Failure.READ_IDLE_TIMEOUT
                || category == Failure.TRANSPORT_TIMEOUT;
    }

    public static Failure classify(Throwable failure) {
        var denied = Denied.find(failure);
        if (denied != null) return Failure.valueOf(denied.reason().name());
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectTimeoutException || cause instanceof java.net.http.HttpConnectTimeoutException)
                return Failure.CONNECT_TIMEOUT;
            if (cause instanceof ReadTimeoutException || cause instanceof java.net.http.HttpTimeoutException
                    || cause instanceof java.net.SocketTimeoutException)
                return Failure.READ_IDLE_TIMEOUT;
            // A pool acquire timeout also extends TimeoutException, without any provider read.
            if (cause instanceof java.util.concurrent.TimeoutException) return Failure.TRANSPORT_TIMEOUT;
            if (cause instanceof ConnectException || cause instanceof java.net.UnknownHostException) return Failure.CONNECT_FAILED;
            if (cause instanceof PrematureCloseException) return Failure.UPSTREAM_DISCONNECT;
            if (cause instanceof org.springframework.web.client.RestClientResponseException http && http.getStatusCode().isError())
                return http.getStatusCode().value() == 429 ? Failure.HTTP_RATE_LIMITED : Failure.HTTP_ERROR;
            if (cause instanceof org.springframework.web.reactive.function.client.WebClientResponseException http && http.getStatusCode().isError())
                return http.getStatusCode().value() == 429 ? Failure.HTTP_RATE_LIMITED : Failure.HTTP_ERROR;
        }
        return Failure.MODEL_FAILED;
    }

    final class HttpAttempt {
        private final long prepared = System.nanoTime();
        private final int logical;
        private final int number;
        private final UUID id;
        private final long transport;
        private Long writing;
        private boolean sent;
        private Integer httpStatus;
        private boolean responseFinished;
        private Long ended;

        private HttpAttempt(int logical, int number, UUID id) {
            this.logical = logical;
            this.number = number;
            this.id = id;
            this.transport = 1 + attempts.stream().filter(previous -> previous.logical == logical).count();
        }

        boolean startWriting(Permit permit) {
            synchronized (ModelCallLog.this) {
                long now = System.nanoTime();
                if (sealed || (sendBeforeNanos != null && now - sendBeforeNanos >= 0)) return false;
                permit.startSending();
                writing = now;
                return true;
            }
        }

        void sent() {
            synchronized (ModelCallLog.this) {
                if (!finished) sent = true;
            }
        }

        void response(int status) {
            synchronized (ModelCallLog.this) {
                if (finished) return;
                httpStatus = status;
            }
        }

        void responseFinished() {
            synchronized (ModelCallLog.this) {
                if (finished) return;
                responseFinished = true;
                ended = System.nanoTime();
            }
        }

        void failed() {
            synchronized (ModelCallLog.this) {
                if (!finished && ended == null) ended = System.nanoTime();
            }
        }

        private String stage() {
            return sent ? "SENT" : writing == null ? "NOT_SENT" : "WRITE_STARTED";
        }

        private ProviderOutcome outcome() {
            if (responseFinished || (httpStatus != null && httpStatus >= 400)) return ProviderOutcome.RESPONSE_OBSERVED;
            return writing != null || sent ? ProviderOutcome.UNKNOWN : ProviderOutcome.NOT_SENT;
        }
    }
}
