package com.sharkat.aiagent.focusbuddy.agent;

import org.slf4j.Logger;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Only allowlisted metadata crosses the logging boundary. */
final class ModelCallLog {
    static final String UNAVAILABLE = "unavailable";
    private static final Set<String> FINISH_REASONS = Set.of(
            "stop", "tool_calls", "length", "content_filter", "function_call", "tool_call");

    private final long start = System.nanoTime();
    private String finishReason = UNAVAILABLE;
    private Usage usage;
    private Long outputChars;
    private Long toolCalls;
    volatile boolean started;
    String exceptionType = UNAVAILABLE;

    void observe(ChatResponse response) {
        if (response == null) return;
        var reportedUsage = response.getMetadata().getUsage();
        if (reportedUsage != null && !(reportedUsage instanceof EmptyUsage)) usage = reportedUsage;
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

    void log(Logger logger, String entryPoint, String requestId, int round, String model, String status,
             boolean complete) {
        logger.info("event=focusbuddy_model_call entryPoint={} requestId={} round={} model={} status={} elapsedMs={} "
                        + "finishReason={} outputChars={} toolCalls={} promptTokens={} completionTokens={} totalTokens={} "
                        + "modelCallStarted={} responseComplete={} exceptionType={}",
                entryPoint, requestId, round, modelName(model), status, elapsedMs(start), finishReason,
                available(outputChars), available(toolCalls), available(usage == null ? null : usage.getPromptTokens()),
                available(usage == null ? null : usage.getCompletionTokens()),
                available(usage == null ? null : usage.getTotalTokens()), started, complete, exceptionType);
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
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.http.HttpTimeoutException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.util.concurrent.TimeoutException) return true;
        }
        return false;
    }
}
