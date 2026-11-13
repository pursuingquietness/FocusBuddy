package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.service.StatisticsService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/stats", produces = MediaType.APPLICATION_JSON_VALUE)
public class StatisticsController {
    private final StatisticsService service;

    public StatisticsController(StatisticsService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public ResponseEntity<StatisticsResponse> overview(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        var from = request.getParameterValues("from");
        var to = request.getParameterValues("to");
        if (request.getParameterMap().size() != 2 || from == null || to == null || from.length != 1 || to.length != 1
                || from[0].length() > 40 || to[0].length() > 40 || request.getInputStream().readNBytes(1).length != 0) {
            throw new IllegalArgumentException("One from and to required without extra input");
        }
        try {
            var range = new StatisticsRange(OffsetDateTime.parse(from[0]), OffsetDateTime.parse(to[0]));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.overview(range));
        } catch (DateTimeParseException failure) {
            throw new IllegalArgumentException("Invalid statistics timestamps");
        }
    }
}
