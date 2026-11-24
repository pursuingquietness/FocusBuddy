package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestion;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionRequest;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/task-suggestions", produces = MediaType.APPLICATION_JSON_VALUE)
public class TaskSuggestionController {
    private final TaskSuggestionService service;
    private final ObjectReader json;

    public TaskSuggestionController(TaskSuggestionService service, ObjectMapper mapper) {
        this.service = service;
        json = strictJson(mapper);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TaskSuggestion> suggest(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        var input = TaskSuggestionRequest.from(readJson(request, json));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.suggest(input.description()));
    }

    static ObjectReader strictJson(ObjectMapper mapper) {
        return mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    static JsonNode readJson(HttpServletRequest request, ObjectReader json) throws IOException {
        byte[] body = request.getInputStream().readNBytes(16385);
        if (body.length > 16384) throw new IllegalArgumentException("Suggestion request is too large");
        return json.readTree(body);
    }
}
