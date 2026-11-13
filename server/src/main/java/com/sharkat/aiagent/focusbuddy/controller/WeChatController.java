package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.auth.AuthLimits;
import com.sharkat.aiagent.focusbuddy.auth.AuthSecurity;
import com.sharkat.aiagent.focusbuddy.auth.AuthSession;
import com.sharkat.aiagent.focusbuddy.auth.PasswordAccounts;
import com.sharkat.aiagent.focusbuddy.auth.WeChatTickets;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile(AuthSecurity.PROFILE)
@RequestMapping(AuthSecurity.API + "/wechat")
public class WeChatController {
    private final WeChatTickets tickets;
    private final AuthSession sessions;
    private final AuthLimits limits;
    private final PasswordAccounts passwords;

    public WeChatController(WeChatTickets tickets, AuthSession sessions, AuthLimits limits, PasswordAccounts passwords) {
        this.tickets = tickets;
        this.sessions = sessions;
        this.limits = limits;
        this.passwords = passwords;
    }

    @PostMapping("/tickets")
    @ResponseStatus(HttpStatus.CREATED)
    WeChatTickets.Created loginTicket(HttpServletRequest request) {
        AuthSession.requireAnonymous();
        return tickets.create(sessionId(request), request.getRemoteAddr(), null);
    }

    @PostMapping(value = "/bindings", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    WeChatTickets.Created bindTicket(@RequestBody BindRequest body, HttpServletRequest request) {
        var target = AuthSession.requirePrincipal();
        limits.take("wechat-bind-password", target.getName(), 8, 900);
        passwords.requirePassword(target, body.password());
        return tickets.create(sessionId(request), request.getRemoteAddr(), target);
    }

    @GetMapping("/tickets/{scene}")
    WeChatTickets.State status(@PathVariable String scene, HttpServletRequest request) {
        return tickets.status(scene, sessionId(request), AuthSession.principal());
    }

    @DeleteMapping("/tickets/{scene}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable String scene, HttpServletRequest request) {
        tickets.cancel(scene, sessionId(request), AuthSession.principal());
    }

    @PostMapping("/tickets/{scene}/consume")
    WeChatTickets.State consume(@PathVariable String scene, HttpServletRequest request, HttpServletResponse response) {
        var result = tickets.consume(scene, sessionId(request), AuthSession.principal());
        if (result.principal() != null) sessions.establish(result.principal(), request, response);
        return new WeChatTickets.State(result.state());
    }

    @PostMapping(value = "/scan", consumes = MediaType.APPLICATION_JSON_VALUE)
    WeChatTickets.Scanned scan(@RequestBody ScanRequest body, HttpServletRequest request) {
        return tickets.scan(body.scene(), body.code(), request.getRemoteAddr());
    }

    @PostMapping(value = "/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decide(@RequestBody Decision body, HttpServletRequest request) {
        tickets.decide(body.scene(), body.proof(), body.approve(), request.getRemoteAddr());
    }

    private static String sessionId(HttpServletRequest request) {
        var session = request.getSession(false);
        return session == null ? null : session.getId();
    }

    public record BindRequest(String password) {
        @Override public String toString() { return "BindRequest[redacted]"; }
    }

    public record ScanRequest(String scene, String code) {
        @Override public String toString() { return "ScanRequest[redacted]"; }
    }

    public record Decision(String scene, String proof, Boolean approve) {
        @Override public String toString() { return "Decision[redacted]"; }
    }
}
