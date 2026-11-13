package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutput;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvidenceValidationServiceTest {
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final EvidenceValidationService service = new EvidenceValidationService(identity, users, events);
    private final TaskHistoryEntry stored = new TaskHistoryEntry(81, OffsetDateTime.parse("2026-11-01T03:00:00Z"),
            "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes", TaskStatus.COMPLETED, false, null, null);
    private final List<RecentTaskRecordsTool.Evidence> supplied = List.of(RecentTaskRecordsTool.Evidence.from(stored));

    private FocusBuddyAgentOutput output(boolean started, long taskId) {
        return new FocusBuddyAgentOutput("建议先打开资料。", List.of("81"), List.of(new FocusBuddyAgentOutput.Claim("81", taskId, started)));
    }

    @BeforeEach
    void activeUser() {
        var user = new AppUser(7, "private", UserStatus.ACTIVE);
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(7)).thenReturn(Optional.of(user));
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(stored));
    }

    @Test
    void validatesEachCurrentUsersReferenceAndReturnsOnlyDatabaseFactsWithoutWrites() {
        assertThat(service.validate(output(false, 41), supplied)).containsExactly(RecentTaskRecordsTool.Evidence.from(stored));
        verify(identity).currentUser();
        verify(users).findById(7);
        verify(events).findFeedbackEvidence(7, 81);
        verifyNoMoreInteractions(identity, users, events);
    }

    @Test
    void emptyReferencesAreAllowedWithoutInventingOrReadingEvents() {
        assertThat(service.validate(new FocusBuddyAgentOutput("通用建议", List.of(), List.of()), List.of())).isEmpty();
        verifyNoInteractions(events);
    }

    @Test
    void neverShownReferenceIsRejectedEvenIfTheUserOwnsIt() {
        invalid(() -> service.validate(output(false, 41), List.of()));
        verifyNoInteractions(events);
    }

    @Test
    void missingDeletedOrForeignReferencesAreIndistinguishableAndNeverCached() {
        assertThat(service.validate(output(false, 41), supplied)).hasSize(1);
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.empty());
        invalid(() -> service.validate(output(false, 41), supplied));
        verify(events, times(2)).findFeedbackEvidence(7, 81);
    }

    @Test
    void claimsMustMatchTheActualTaskAndOriginalSelfReport() {
        invalid(() -> service.validate(output(true, 41), supplied));
        invalid(() -> service.validate(output(false, 42), supplied));
    }

    @Test
    void changedEventOrTaskContextInvalidatesTheOriginalSnapshot() {
        var changed = new TaskHistoryEntry(81, stored.eventTime(), stored.eventType(), 41, "study", "Changed title",
                stored.currentTaskStatus(), false, null, null);
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(changed));
        invalid(() -> service.validate(output(false, 41), supplied));
    }

    @Test
    void aMixedBatchCannotReturnPartialVerifiedEvidence() {
        var second = new RecentTaskRecordsTool.Evidence("82", stored.eventTime().toString(), stored.eventType(),
                41, "study", "Read notes", TaskStatus.COMPLETED, false, null, null);
        var output = new FocusBuddyAgentOutput("advice", List.of("81", "82"), List.of(
                new FocusBuddyAgentOutput.Claim("81", 41, false), new FocusBuddyAgentOutput.Claim("82", 41, false)));
        invalid(() -> service.validate(output, List.of(supplied.getFirst(), second)));
    }

    @Test
    void identityAndPersistentUserMustStillBeActiveAfterTheModelReturns() {
        var user = new AppUser(7, "private", UserStatus.ACTIVE);
        when(identity.currentUser()).thenReturn(null, new AppUser(7, "private", UserStatus.DISABLED), user, user);
        when(users.findById(7)).thenReturn(Optional.empty(), Optional.of(new AppUser(7, "private", UserStatus.DISABLED)));
        for (int i = 0; i < 4; i++) assertThatThrownBy(() -> service.validate(output(false, 41), supplied))
                .isInstanceOfSatisfying(BusinessDataException.class, failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        verifyNoInteractions(events);
    }

    @Test
    void storageFailureCannotBecomeVerifiedOrEmptySuccess() {
        var failure = new DataAccessResourceFailureException("private SQL secret");
        when(events.findFeedbackEvidence(7, 81)).thenThrow(failure);
        assertThatThrownBy(() -> service.validate(output(false, 41), supplied)).isSameAs(failure);
    }

    @Test
    void ordinaryProfilesDoNotRegisterTheValidator() {
        new ApplicationContextRunner().withUserConfiguration(EvidenceValidationService.class)
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(EvidenceValidationService.class));
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.NOT_FOUND));
    }
}
