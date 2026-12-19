package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping("/focusbuddy/today-plan")
public class TodayPlanController {
    private static final Pattern UUID_KEY = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);
    private final TodayPlanService service;
    private final ObjectMapper json;

    public TodayPlanController(TodayPlanService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @GetMapping("/{date}")
    public ResponseEntity<View> get(@PathVariable LocalDate date, @RequestParam String zone, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.get(date, zone));
    }

    @PostMapping(value = "/{date}/generate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> generate(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        UUID key = optionalKey(request);
        return response(service.generate(date, read(request, GenerateCommand.class), key));
    }

    @PostMapping(value = "/{date}/adjust", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> adjust(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        UUID key = optionalKey(request);
        return response(service.adjust(date, read(request, AdjustCommand.class), key));
    }

    @PostMapping(value = "/{date}/reorder", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> reorder(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.reorder(date, read(request, ReorderCommand.class)));
    }

    @PostMapping(value = "/{date}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> confirm(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        UUID key = optionalKey(request);
        return response(service.confirm(date, read(request, ActionCommand.class), key));
    }

    @PostMapping(value = "/{date}/discard", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> discard(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.discard(date, read(request, ActionCommand.class)));
    }

    @PutMapping(value = "/{date}/estimate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> estimate(@PathVariable LocalDate date, @RequestParam String zone,
                                         HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.estimate(date, zone, read(request, EstimateCommand.class)));
    }

    private static UUID optionalKey(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.isEmpty()) return null;
        if (keys.size() > 1) throw new IllegalArgumentException("只允许一个请求键。");
        String raw = keys.getFirst();
        if (!UUID_KEY.matcher(raw).matches()) throw new IllegalArgumentException("请求键须为 UUID。");
        return UUID.fromString(raw);
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(65_537);
        if (bytes.length > 65_536) throw new IllegalArgumentException("今日计划请求过大。");
        return json.readerFor(type)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(bytes);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<TaskExceptionHandler.ApiError> invalid(IllegalArgumentException failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_TODAY_PLAN", failure.getMessage());
    }

    @ExceptionHandler({IOException.class, TypeMismatchException.class})
    ResponseEntity<TaskExceptionHandler.ApiError> malformed() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查日期和今日计划请求格式。");
    }

    @ExceptionHandler(BusinessDataException.class)
    ResponseEntity<TaskExceptionHandler.ApiError> business(BusinessDataException failure) {
        return switch (failure.reason()) {
            case CONFLICT -> error(HttpStatus.CONFLICT, "TODAY_PLAN_CONFLICT", "今日计划状态已变化，请刷新后核对。");
            case FORBIDDEN -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前账号不可用。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到可访问的今日计划。");
        };
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    ResponseEntity<TaskExceptionHandler.ApiError> storage() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "今日计划存储暂时不可用，请稍后重试。");
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<TaskExceptionHandler.ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new TaskExceptionHandler.ApiError(code, message));
    }
}
