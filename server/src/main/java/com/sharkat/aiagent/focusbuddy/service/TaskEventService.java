package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sharkat.aiagent.focusbuddy.dto.*;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.TaskEvent;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public final class TaskEventService {
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskEventRepository events;
    private final ObjectMapper json;

    public TaskEventService(CurrentUserProvider identity, AppUserRepository users, TaskEventRepository events, ObjectMapper json) {
        this.identity = identity;
        this.users = users;
        this.events = events;
        // Do not change the shared model/chat mapper; stored facts must not gain meaning through coercion.
        this.json = json.copy().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public TaskEventResponse get(long eventId) {
        if (eventId <= 0) throw new IllegalArgumentException("Invalid event ID");
        var current = identity.currentUser();
        if (current == null || current.id() <= 0 || current.status() != UserStatus.ACTIVE) throw forbidden();
        var user = users.findById(current.id()).filter(stored -> stored.status() == UserStatus.ACTIVE)
                .orElseThrow(this::forbidden);
        var details = events.findVisibleDetails(user.id(), eventId).orElseThrow(this::notFound);
        return TaskEventResponse.from(details, publicPayload(details.event()));
    }

    private ObjectNode publicPayload(TaskEvent event) {
        var raw = event.payload();
        if (raw == null || !raw.isObject()) throw notFound();
        Class<?> type = switch (event.eventType()) {
            case "TASK_CREATED" -> CreationEventPayload.TaskCreated.class;
            case "SESSION_CREATED" -> CreationEventPayload.SessionCreated.class;
            case "SESSION_STARTED" -> SessionEventPayload.Started.class;
            case "SESSION_PAUSED" -> SessionEventPayload.Paused.class;
            case "SESSION_RESUMED" -> SessionEventPayload.Resumed.class;
            case "SESSION_ENDED" -> SessionEventPayload.Ended.class;
            case "SESSION_CANCELLED" -> SessionEventPayload.Cancelled.class;
            case "STEP_COMPLETED" -> StepCompletionPayload.class;
            case "TASK_COMPLETED" -> TaskCompletionPayload.class;
            case "TASK_CANCELLED" -> TaskCancellationPayload.class;
            case "USER_REPORTED_STARTED", "USER_REPORTED_NOT_STARTED" -> UserReportedPayload.class;
            default -> throw notFound();
        };
        try {
            // Re-serialize existing validated audit DTOs: unknown keys and arbitrary text never escape.
            ObjectNode safe = json.valueToTree(json.treeToValue(raw, type));
            var fields = safe.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!field.getValue().isNull() && !raw.has(field.getKey())) throw notFound();
            }
            if (safe.has("task_id") && (!raw.path("task_id").isIntegralNumber()
                    || !raw.path("task_id").canConvertToLong() || safe.path("task_id").longValue() != event.taskId())) throw notFound();
            if (safe.has("session_id")) {
                var session = raw.get("session_id");
                if (session != null && !session.isNull() && (!session.isIntegralNumber() || !session.canConvertToLong())) throw notFound();
                Long payloadSession = session == null || session.isNull() ? null : session.longValue();
                if (!Objects.equals(payloadSession, event.sessionId())) throw notFound();
            }
            boolean timer = event.eventType().startsWith("SESSION_");
            if (timer && event.sessionId() == null) throw notFound();
            if (!timer && !event.eventType().startsWith("USER_REPORTED_") && event.sessionId() != null) throw notFound();
            boolean systemExpiry = "SESSION_ENDED".equals(event.eventType()) && "EXPIRED".equals(safe.path("end_reason").textValue());
            if (!(systemExpiry ? "SYSTEM" : "USER").equals(event.actorType())) throw notFound();
            if (type == UserReportedPayload.class && (!raw.path("reported_started").isBoolean()
                    || raw.path("reported_started").booleanValue() != "USER_REPORTED_STARTED".equals(event.eventType()))) throw notFound();
            // References come from joined columns. Step IDs are not needed for this evidence card.
            safe.remove(List.of("task_id", "session_id", "step_id", "step_ids"));
            return safe;
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            throw notFound();
        }
    }

    private BusinessDataException notFound() {
        return new BusinessDataException(BusinessDataException.Reason.NOT_FOUND);
    }

    private BusinessDataException forbidden() {
        return new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
    }
}
