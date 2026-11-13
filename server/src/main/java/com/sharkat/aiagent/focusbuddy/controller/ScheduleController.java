package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.schedule.ReminderData;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleReminderService;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleService;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.LocalDate;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;

@RestController
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
@RequestMapping("/focusbuddy/schedule")
public class ScheduleController {
    private final ScheduleService service;
    private final ScheduleReminderService reminders;
    private final ObjectMapper json;

    public ScheduleController(ScheduleService service, ScheduleReminderService reminders, ObjectMapper json) {
        this.service = service;
        this.reminders = reminders;
        this.json = json;
    }

    @GetMapping("/reminders")
    public ResponseEntity<ReminderData.State> reminders(HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(reminders.get());
    }

    @PutMapping(value = "/reminders/lead", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReminderData.State> reminderLead(HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(reminders.setLead(read(request, ReminderData.Lead.class)));
    }

    @PostMapping(value = "/reminders/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReminderData.State> reminderAction(@PathVariable long id, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(reminders.change(id, read(request, ReminderData.Change.class)));
    }

    @GetMapping("/{date}")
    public ResponseEntity<View> get(@PathVariable LocalDate date, @RequestParam String zone, HttpServletRequest request) {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.get(date, zone));
    }

    @PostMapping(value = "/{date}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> change(@PathVariable LocalDate date, HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.change(date, read(request, Change.class)));
    }

    @PutMapping(value = "/{date}/estimate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<View> estimate(@PathVariable LocalDate date, @RequestParam String zone,
                                         HttpServletRequest request) throws IOException {
        LocalRequestGuard.requireLocalHostAndOrigin(request);
        return response(service.estimate(date, zone, read(request, Estimate.class)));
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        var bytes = request.getInputStream().readNBytes(65_537);
        if (bytes.length > 65_536) throw new IllegalArgumentException("日程请求过大。");
        return json.readerFor(type).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(bytes);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<TaskExceptionHandler.ApiError> invalid(IllegalArgumentException failure) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_SCHEDULE", failure.getMessage());
    }

    @ExceptionHandler({IOException.class, TypeMismatchException.class})
    ResponseEntity<TaskExceptionHandler.ApiError> malformed() {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请检查日期和日程请求格式。");
    }

    @ExceptionHandler(BusinessDataException.class)
    ResponseEntity<TaskExceptionHandler.ApiError> business(BusinessDataException failure) {
        return switch (failure.reason()) {
            case CONFLICT -> error(HttpStatus.CONFLICT, "SCHEDULE_CONFLICT", "日程或提醒状态已变化，请刷新后核对。");
            case FORBIDDEN -> error(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前账号不可用。");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "NOT_FOUND", "未找到可访问的日程。");
        };
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    ResponseEntity<TaskExceptionHandler.ApiError> storage() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", "日程存储暂时不可用，请稍后重试。");
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<TaskExceptionHandler.ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new TaskExceptionHandler.ApiError(code, message));
    }
}
