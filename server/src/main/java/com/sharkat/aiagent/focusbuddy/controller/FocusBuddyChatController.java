package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse.Availability;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse;
import com.sharkat.aiagent.focusbuddy.service.FocusBuddyChatJobService;
import com.sharkat.aiagent.focusbuddy.controller.FocusBuddyChatExceptionHandler.ChatHttpFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/chat", produces = MediaType.APPLICATION_JSON_VALUE)
public class FocusBuddyChatController {
    private final FocusBuddyAgent agent;
    private static final String JOBS_PATH = "/focusbuddy/chat/jobs/";
    private final FocusBuddyChatJobService jobs;
    private final ObjectReader json;
    private final ObjectMapper mapper;
    private final FocusBuddyChatExceptionHandler errors;

    public FocusBuddyChatController(FocusBuddyAgent agent, ObjectMapper mapper, FocusBuddyChatExceptionHandler errors,
                                    ObjectProvider<FocusBuddyChatJobService> jobs) {
        this.agent = agent;
        this.jobs = jobs.getIfAvailable();
        this.mapper = mapper;
        this.errors = errors;
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> chat(HttpServletRequest request) throws IOException {
        var input = read(request);
        UUID key = requestKey(request);
        if (key == null) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(agent.chat(input));
        var job = jobs.submit(key, input, null);
        if (job.pending()) return ResponseEntity.accepted().location(location(request, key))
                .cacheControl(CacheControl.noStore()).body(job);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(delivery(job));
    }

    @GetMapping("/jobs/{requestId}")
    public ResponseEntity<FocusBuddyChatJobResponse> find(@PathVariable String requestId, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (jobs == null) throw new ChatHttpFailure(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到对话作业。");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jobs.find(uuid(requestId)));
    }

    @PostMapping(value = "/stream", consumes = MediaType.APPLICATION_JSON_VALUE, produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public void stream(HttpServletRequest request, HttpServletResponse response) throws IOException {
        var input = read(request);
        UUID key = requestKey(request);
        var wire = new EventWriter(response, mapper);
        // Keep the request thread for trusted tool identity. The bounded agent workers own model I/O.
        try {
            if (key == null) {
                wire.heartbeat();
                agent.chatStream(input, wire);
                return;
            }
            // Replay completes its PG validation before the writer has a chance to commit SSE.
            var job = jobs.submit(key, input, wire);
            if (job.pending() && !response.isCommitted()) {
                response.setStatus(HttpStatus.ACCEPTED.value());
                response.setHeader("Location", location(request, key).toString());
                response.setHeader("Cache-Control", "no-store");
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                mapper.writeValue(response.getOutputStream(), job);
            } else if (job.pending()) {
                throw new ChatHttpFailure(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "请查询本次对话作业。");
            } else {
                var delivered = delivery(job);
                if (response.isCommitted() && delivered.status() == TaskSuggestionJobResponse.Status.PARTIALLY_SUCCEEDED
                        && wire.lastRound() > 0) {
                    wire.stage(new FocusBuddyAgent.StageEvent(FocusBuddyAgent.AgentStage.FINALIZING,
                            wire.lastRound(), FocusBuddyAgent.STAGE_CODE_PARTIAL_RESULT, wire.elapsedMs()));
                }
                wire.event("done", delivered);
            }
        } catch (UncheckedIOException disconnected) {
            // The peer is gone. The agent cancels its model subscription on the way out.
        } catch (Exception failure) {
            if (!response.isCommitted()) throw failure;
            try { wire.event("app_error", errors.streamFailure(failure)); }
            catch (UncheckedIOException disconnected) { /* No terminal event can reach a closed peer. */ }
        }
    }

    private UUID requestKey(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (jobs == null) {
            if (keys.isEmpty()) return null;
            throw new ChatHttpFailure(HttpStatus.SERVICE_UNAVAILABLE, "CHAT_JOBS_DISABLED", "对话作业未启用。");
        }
        if (keys.size() != 1) throw new IllegalArgumentException("Exactly one idempotency key required");
        return uuid(keys.getFirst());
    }

    private static UUID uuid(String key) {
        UUID id = UUID.fromString(key);
        if (!id.toString().equalsIgnoreCase(key)) throw new IllegalArgumentException("Invalid idempotency key");
        return id;
    }

    private static URI location(HttpServletRequest request, UUID key) {
        return URI.create(request.getContextPath() + JOBS_PATH + key);
    }

    private static FocusBuddyChatJobResponse.Delivery delivery(FocusBuddyChatJobResponse job) {
        if (job.resultAvailability() == Availability.EXPIRED) {
            throw new ChatHttpFailure(HttpStatus.GONE, "CHAT_RESULT_EXPIRED", "对话结果已过期。");
        }
        if (job.resultAvailability() == Availability.INVALIDATED) {
            throw new ChatHttpFailure(HttpStatus.GONE, "CHAT_RESULT_UNAVAILABLE", "对话结果已失效。");
        }
        if (job.errorCode() != null) throw ChatHttpFailure.jobError(job);
        if (job.result() == null) throw new ChatHttpFailure(HttpStatus.SERVICE_UNAVAILABLE,
                "STORAGE_UNAVAILABLE", "请查询本次对话作业。");
        return job.result();
    }

    private FocusBuddyChatRequest read(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        byte[] body = request.getInputStream().readNBytes(16385);
        if (body.length > 16384) throw new IllegalArgumentException("Chat request is too large");
        return FocusBuddyChatRequest.from(json.readTree(body));
    }

    private static final class EventWriter implements FocusBuddyAgent.StreamEvents {
        private final HttpServletResponse response;
        private final ObjectMapper json;
        private final long startNanos = System.nanoTime();
        private int lastRound;

        private EventWriter(HttpServletResponse response, ObjectMapper json) {
            this.response = response;
            this.json = json;
        }

        @Override
        public void stage(FocusBuddyAgent.StageEvent stage) {
            Objects.requireNonNull(stage);
            lastRound = stage.round();
            event("stage", stage);
        }

        int lastRound() { return lastRound; }

        long elapsedMs() {
            return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
        }

        @Override public void reasoning(String text, int round) { event("reasoning", new ReasoningEvent(text, round)); }
        @Override public void delta(String text) { event("delta", Map.of("text", text)); }
        @Override public void tool(String name, String phase) { event("tool", new ToolEvent(name, phase)); }
        @Override public void heartbeat() { write(": keep-alive\n\n"); }
        @Override public void done(FocusBuddyAgent.Reply reply) { event("done", reply); }

        private void event(String name, Object data) {
            try {
                // A compact JSON value keeps untrusted newlines inside the event's data field.
                write("event: " + name + "\ndata: " + json.writer()
                        .without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                        .writeValueAsString(data) + "\n\n");
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        private void write(String frame) {
            try {
                if (!response.isCommitted()) {
                    response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setHeader("Cache-Control", "no-store, no-transform");
                    response.setHeader("X-Accel-Buffering", "no");
                }
                var output = response.getOutputStream();
                output.write(frame.getBytes(StandardCharsets.UTF_8));
                output.flush();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private record ReasoningEvent(String text, int round) { }
    private record ToolEvent(String toolName, String phase) { }
}
