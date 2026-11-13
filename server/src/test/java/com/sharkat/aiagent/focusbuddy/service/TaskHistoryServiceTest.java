package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.NotStartedFeedbackEvidence;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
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

class TaskHistoryServiceTest {
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final TaskHistoryService service = new TaskHistoryService(identity, users, events);
    private final AppUser user = new AppUser(42, "History owner", UserStatus.ACTIVE);

    @Test
    void readsNormalizedCategoryWithTrustedOwnerAndPreservesRealFeedbackReferences() {
        var entry = new TaskHistoryEntry(81, OffsetDateTime.parse("2026-11-01T01:00:00Z"),
                "USER_REPORTED_NOT_STARTED", 7, "study", "Read notes", TaskStatus.TODO, false, null, null);
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user));
        when(events.findRecentFeedback(user.id(), "study", 5)).thenReturn(List.of(entry));
        assertThat(service.findRecent(" study ", 5)).containsExactly(entry);
        verify(identity).currentUser();
        verify(users).findById(user.id());
        verify(events).findRecentFeedback(user.id(), "study", 5);
        verifyNoMoreInteractions(identity, users, events);
    }

    @Test
    void noMatchingFeedbackReturnsEmptyHistory() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user));
        when(events.findRecentFeedback(user.id(), "study", 10)).thenReturn(List.of());
        assertThat(service.findRecent("study", 10)).isEmpty();
    }

    @Test
    void readsOnlyTheSelectedFeedbackWithTrustedOwner() {
        var evidence = new NotStartedFeedbackEvidence(81, 7, 8L, 9L,
                OffsetDateTime.parse("2026-11-01T01:00:00Z"), "USER_REPORTED_NOT_STARTED");
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user));
        when(events.findNotStartedFeedbackEvidence(user.id(), 81)).thenReturn(Optional.of(evidence));

        assertThat(service.findNotStartedFeedbackEvidence(81)).contains(evidence);
        verify(events).findNotStartedFeedbackEvidence(user.id(), 81);
        verifyNoMoreInteractions(events);
    }

    @Test
    void invalidFeedbackIdAndDisabledStoredOwnerCannotReadEvidence() {
        assertThatIllegalArgumentException().isThrownBy(() -> service.findNotStartedFeedbackEvidence(0));
        verifyNoInteractions(identity, users, events);

        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
        assertThatThrownBy(() -> service.findNotStartedFeedbackEvidence(81)).isInstanceOfSatisfying(
                BusinessDataException.class, failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        verifyNoInteractions(events);
    }

    @Test
    void rejectsUnboundedLimitsAndInvalidCategoriesBeforeReadingAnyUserData() {
        for (int limit : new int[] {-1, 0, 11, Integer.MAX_VALUE}) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.findRecent("study", limit));
        }
        for (String category : new String[] {null, "", " \t", "x".repeat(65), "study\0"}) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.findRecent(category, 5));
        }
        verifyNoInteractions(identity, users, events);
    }

    @Test
    void missingDisabledOrDeletedIdentityCannotRetrieveHistory() {
        when(identity.currentUser()).thenReturn(null, new AppUser(42, "Disabled", UserStatus.DISABLED), user, user);
        when(users.findById(user.id())).thenReturn(Optional.empty(),
                Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
        for (int attempt = 0; attempt < 4; attempt++) {
            assertThatThrownBy(() -> service.findRecent("study", 5)).isInstanceOfSatisfying(BusinessDataException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        }
        verifyNoInteractions(events);
    }

    @Test
    void storageFailureCannotMasqueradeAsAnEmptyHistory() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user));
        var failure = new DataAccessResourceFailureException("Test history failure");
        when(events.findRecentFeedback(user.id(), "study", 5)).thenThrow(failure);
        assertThatThrownBy(() -> service.findRecent("study", 5)).isSameAs(failure);
    }

    @Test
    void ordinaryProfilesDoNotRegisterTheHistoryServiceOrRequireAnIdentityProvider() {
        new ApplicationContextRunner().withUserConfiguration(TaskHistoryService.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TaskHistoryService.class));
    }
}
