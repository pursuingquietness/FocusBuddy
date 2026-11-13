package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.dto.TaskEventResponse;
import com.sharkat.aiagent.focusbuddy.service.TaskEventService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/events", produces = MediaType.APPLICATION_JSON_VALUE)
public class TaskEventController {
    private final TaskEventService service;

    public TaskEventController(TaskEventService service) {
        this.service = service;
    }

    @GetMapping("/{eventId}")
    public ResponseEntity<TaskEventResponse> get(@PathVariable("eventId") String eventId, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (!request.getParameterMap().isEmpty() || request.getInputStream().readNBytes(1).length != 0
                || !eventId.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid event request");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(Long.parseLong(eventId)));
    }
}
