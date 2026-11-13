package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/chat", produces = MediaType.APPLICATION_JSON_VALUE)
public class FocusBuddyChatController {
    private final FocusBuddyAgent agent;
    private final ObjectReader json;
    private final ObjectMapper mapper;
    private final FocusBuddyChatExceptionHandler errors;

    public FocusBuddyChatController(FocusBuddyAgent agent, ObjectMapper mapper, FocusBuddyChatExceptionHandler errors) {
        this.agent = agent;
        this.mapper = mapper;
        this.errors = errors;
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<FocusBuddyAgent.Reply> chat(HttpServletRequest request) throws IOException {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(agent.chat(read(request)));
    }

    @PostMapping(value = "/stream", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void stream(HttpServletRequest request, HttpServletResponse response) throws IOException {
        var input = read(request);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-store, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        var wire = new EventWriter(response.getOutputStream(), mapper);
        // Keep the request thread for trusted tool identity. The bounded agent workers own model I/O.
        try {
            wire.heartbeat();
            agent.chatStream(input, wire);
        } catch (UncheckedIOException disconnected) {
            // The peer is gone. The agent cancels its model subscription on the way out.
        } catch (Exception failure) {
            try { wire.event("app_error", errors.streamFailure(failure)); }
            catch (UncheckedIOException disconnected) { /* No terminal event can reach a closed peer. */ }
        }
    }

    private FocusBuddyChatRequest read(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        byte[] body = request.getInputStream().readNBytes(16385);
        if (body.length > 16384) throw new IllegalArgumentException("Chat request is too large");
        return FocusBuddyChatRequest.from(json.readTree(body));
    }

    private record EventWriter(OutputStream output, ObjectMapper json) implements FocusBuddyAgent.StreamEvents {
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
                output.write(frame.getBytes(StandardCharsets.UTF_8));
                output.flush();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private record ToolEvent(String toolName, String phase) { }
}
