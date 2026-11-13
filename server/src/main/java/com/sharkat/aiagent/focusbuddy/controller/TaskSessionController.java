package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.SessionResponse;
import com.sharkat.aiagent.focusbuddy.dto.SessionStartRequest;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Clock;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Confirmed create-and-start: one explicit user action persists the CREATED session record and moves
 * it to RUNNING in the same transaction. Saving alone still does not start a timer; the request key
 * makes the whole action safe to retry.
 */
@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/tasks/{taskId}/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
public class TaskSessionController {
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final Pattern UUID_KEY = Pattern.compile("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final FocusSessionService sessions;
    private final ObjectReader json;
    private final Clock clock;

    public TaskSessionController(FocusSessionService sessions, ObjectMapper mapper, Clock clock) {
        this.sessions = sessions;
        this.clock = clock;
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SessionResponse> start(@PathVariable("taskId") long taskId,
                                                 @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                 HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (taskId <= 0) throw new IllegalArgumentException("Invalid task ID");
        if (key == null || !UUID_KEY.matcher(key).matches()) throw new IllegalArgumentException("Invalid request key");
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Session request is too large");
        var input = SessionStartRequest.from(json.readTree(body));
        FocusSession started = sessions.startNew(taskId, input.stepId(), input.durationSeconds(), UUID.fromString(key));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(SessionResponse.from(started, clock.instant()));
    }
}
