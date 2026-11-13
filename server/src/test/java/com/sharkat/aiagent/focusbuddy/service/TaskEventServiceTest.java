package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.dto.*;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskEventServiceTest {
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final TaskEventService service = new TaskEventService(identity, users, events, json);
    private final AppUser active = new AppUser(42, "Local owner", UserStatus.ACTIVE);
    private final OffsetDateTime now = OffsetDateTime.parse("2026-11-01T01:00:00Z");

    private void active() {
        when(identity.currentUser()).thenReturn(active);
        when(users.findById(42)).thenReturn(Optional.of(active));
    }

    private void stored(String type, String actor, Long session, Object payload) {
        when(events.findVisibleDetails(42, 9007199254740993L)).thenReturn(Optional.of(new TaskEventDetails(
                new TaskEvent(9007199254740993L, 7, 42, session, type, actor, json.valueToTree(payload), now),
                "Current title", "study", TaskStatus.COMPLETED)));
    }

    @Test
    void returnsRealIdsAndOriginalReportWithCurrentTaskStateAndOnlyPublicPayload() throws Exception {
        active();
        var payload = json.valueToTree(new UserReportedPayload(1, 7, null, false, "USER"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) payload).put("conversation", "private text").put("user_id", 999);
        stored("USER_REPORTED_NOT_STARTED", "USER", null, payload);
        var result = service.get(9007199254740993L);
        assertThat(result.eventId()).isEqualTo("9007199254740993");
        assertThat(result.taskId()).isEqualTo("7");
        assertThat(result.eventTime()).isEqualTo(now.toString());
        assertThat(result.currentTaskStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(result.payload()).isEqualTo(json.readTree("{\"schema_version\":1,\"reported_started\":false,\"source\":\"USER\"}"));
        assertThat(json.writeValueAsString(result)).doesNotContain("private text", "user_id", "actor_type");
        verify(events).findVisibleDetails(42, 9007199254740993L);
        verifyNoMoreInteractions(events);
    }

    @Test
    void allCurrentlyProducedEventPayloadsKeepValidatedPublicFacts() {
        active();
        record Sample(String type, String actor, Long session, Object payload, String field) { }
        var samples = List.of(
                new Sample("TASK_CREATED", "USER", null, new CreationEventPayload.TaskCreated(1, "TODO", "USER_CONFIRMATION", 7, List.of(1L, 2L)), "initial_status"),
                new Sample("SESSION_CREATED", "USER", 8L, new CreationEventPayload.SessionCreated(1, "CREATED", 7, 8, null, 60), "duration_seconds"),
                new Sample("SESSION_STARTED", "USER", 8L, new SessionEventPayload.Started(now, now.plusSeconds(60)), "due_at"),
                new Sample("SESSION_PAUSED", "USER", 8L, new SessionEventPayload.Paused(30, now, now.plusSeconds(30)), "paused_at"),
                new Sample("SESSION_RESUMED", "USER", 8L, new SessionEventPayload.Resumed(now.plusSeconds(30), 30), "due_at"),
                new Sample("SESSION_ENDED", "USER", 8L, new SessionEventPayload.Ended(20, "USER_ENDED", null, now), "end_reason"),
                new Sample("SESSION_ENDED", "SYSTEM", 8L, new SessionEventPayload.Ended(0, "EXPIRED", now, now.plusSeconds(1)), "scheduled_due_at"),
                new Sample("SESSION_CANCELLED", "USER", 8L, new SessionEventPayload.Cancelled(30, "PAUSED", null, now), "previous_status"),
                new Sample("STEP_COMPLETED", "USER", null, new StepCompletionPayload(1, 7, 3, "TODO", "COMPLETED", "USER"), "to_status"),
                new Sample("TASK_COMPLETED", "USER", null, new TaskCompletionPayload(1, 7, "TODO", "COMPLETED", "USER"), "to_status"),
                new Sample("TASK_CANCELLED", "USER", null, new TaskCancellationPayload(1, 7, "TODO", "CANCELLED", "USER"), "to_status"),
                new Sample("USER_REPORTED_STARTED", "USER", 8L, new UserReportedPayload(1, 7, 8L, true, "USER"), "reported_started"));
        for (var sample : samples) {
            stored(sample.type(), sample.actor(), sample.session(), sample.payload());
            var result = service.get(9007199254740993L);
            assertThat(result.eventType()).isEqualTo(sample.type());
            assertThat(result.payload().has(sample.field())).as(sample.type()).isTrue();
            assertThat(result.payload().has("task_id") || result.payload().has("step_ids")).isFalse();
        }
    }

    @Test
    void unknownTypeMalformedPayloadWrongActorAndMismatchedReferencesAreNotEvidence() throws Exception {
        active();
        for (String payload : List.of("{}", "{\"schema_version\":1,\"task_id\":99,\"reported_started\":false,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":7,\"reported_started\":true,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":7,\"reported_started\":\"false\",\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":7,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":7,\"session_id\":99,\"reported_started\":false,\"source\":\"USER\"}")) {
            stored("USER_REPORTED_NOT_STARTED", "USER", null, json.readTree(payload));
            missing();
        }
        stored("TASK_UPDATED", "USER", null, json.createObjectNode().put("private_text", "secret"));
        missing();
        stored("USER_REPORTED_NOT_STARTED", "SYSTEM", null, new UserReportedPayload(1, 7, null, false, "USER"));
        missing();
        stored("SESSION_STARTED", "USER", null, new SessionEventPayload.Started(now, now.plusSeconds(60)));
        missing();
    }

    private void missing() {
        assertThatThrownBy(() -> service.get(9007199254740993L)).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.NOT_FOUND));
    }

    @Test
    void missingDeletedAndForeignRecordsHaveTheSameFailureAndAreNeverCached() {
        active();
        stored("USER_REPORTED_NOT_STARTED", "USER", null, new UserReportedPayload(1, 7, null, false, "USER"));
        service.get(9007199254740993L);
        when(events.findVisibleDetails(42, 9007199254740993L)).thenReturn(Optional.empty());
        missing();
        missing();
        verify(events, times(3)).findVisibleDetails(42, 9007199254740993L);
    }

    @Test
    void rejectsInvalidIdsBeforeReadingAndUnavailableIdentitiesBeforeEventLookup() {
        assertThatIllegalArgumentException().isThrownBy(() -> service.get(0));
        assertThatIllegalArgumentException().isThrownBy(() -> service.get(-1));
        verifyNoInteractions(identity, users, events);
        when(identity.currentUser()).thenReturn(null, new AppUser(42, "Disabled", UserStatus.DISABLED), active, active);
        when(users.findById(42)).thenReturn(Optional.empty(), Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
        for (int index = 0; index < 4; index++) {
            assertThatThrownBy(() -> service.get(1)).isInstanceOfSatisfying(BusinessDataException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        }
        verifyNoInteractions(events);
    }

    @Test
    void storageFailuresPropagateInsteadOfBecomingMissingEvidence() {
        active();
        var failure = new DataAccessResourceFailureException("private SQL");
        when(events.findVisibleDetails(42, 1)).thenThrow(failure);
        assertThatThrownBy(() -> service.get(1)).isSameAs(failure);
    }

    @Test
    void ordinaryProfilesDoNotRegisterTheService() {
        new ApplicationContextRunner().withUserConfiguration(TaskEventService.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TaskEventService.class));
    }
}
