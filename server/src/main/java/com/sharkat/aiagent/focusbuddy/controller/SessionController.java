package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.dto.SessionResponse;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;

/**
 * Read and lifecycle endpoints for an already-started session. Starting a timer happens only through
 * the single confirmed action in {@link TaskSessionController}; nothing here can create a session or
 * bypass its idempotency and single-active-session rules.
 */
@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
public class SessionController {
    private final FocusSessionService sessions;
    private final Clock clock;

    public SessionController(FocusSessionService sessions, Clock clock) {
        this.sessions = sessions;
        this.clock = clock;
    }

    @PostMapping("/{id}/pause")
    public ResponseEntity<SessionResponse> pause(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid session ID");
        return ok(sessions.pause(id));
    }

    @PostMapping("/{id}/resume")
    public ResponseEntity<SessionResponse> resume(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid session ID");
        return ok(sessions.resume(id));
    }

    @PostMapping("/{id}/end")
    public ResponseEntity<SessionResponse> end(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid session ID");
        return ok(sessions.end(id));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<SessionResponse> cancel(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid session ID");
        return ok(sessions.cancel(id));
    }

    @GetMapping("/active")
    public ResponseEntity<SessionResponse> active(HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return ok(sessions.active().orElseThrow(() -> new BusinessDataException(BusinessDataException.Reason.NOT_FOUND)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<SessionResponse> get(@PathVariable("id") long id, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (id <= 0) throw new IllegalArgumentException("Invalid session ID");
        return ok(sessions.find(id).orElseThrow(() -> new BusinessDataException(BusinessDataException.Reason.NOT_FOUND)));
    }

    private ResponseEntity<SessionResponse> ok(FocusSession session) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(SessionResponse.from(session, clock.instant()));
    }
}
