package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.dto.UserPreferenceResponse;
import com.sharkat.aiagent.focusbuddy.dto.UserPreferenceWriteRequest;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.io.IOException;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping(value = "/focusbuddy/preferences", produces = MediaType.APPLICATION_JSON_VALUE)
public class UserPreferenceController {
    private static final int MAX_BODY_BYTES = 8 * 1024;
    private final UserPreferenceService service;
    private final ObjectReader json;

    public UserPreferenceController(UserPreferenceService service, ObjectMapper mapper) {
        this.service = service;
        json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @GetMapping
    public ResponseEntity<List<UserPreferenceResponse>> list(HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (!request.getParameterMap().isEmpty()) throw new IllegalArgumentException("Preference reads accept no query parameters");
        var items = service.listPreferences().stream().map(UserPreferenceResponse::from).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(items);
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<UserPreferenceResponse> save(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        if (!request.getParameterMap().isEmpty()) throw new IllegalArgumentException("Preference writes accept no query parameters");
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) throw new IllegalArgumentException("Preference request is too large");
        var input = UserPreferenceWriteRequest.from(json.readTree(body));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(UserPreferenceResponse.from(service.savePreference(input)));
    }

    @DeleteMapping
    public ResponseEntity<Void> delete(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        var keys = request.getParameterValues("key");
        if (request.getParameterMap().size() != 1 || keys == null || keys.length != 1
                || request.getInputStream().readNBytes(1).length != 0) {
            throw new IllegalArgumentException("Preference deletion requires one key and no body");
        }
        service.deletePreference(keys[0]);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
