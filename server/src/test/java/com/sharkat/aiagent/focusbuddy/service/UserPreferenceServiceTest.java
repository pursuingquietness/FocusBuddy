package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.dto.UserPreferenceWriteRequest;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.UserPreferenceRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserPreferenceServiceTest {
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final UserPreferenceRepository preferences = mock(UserPreferenceRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final UserPreferenceService service = new UserPreferenceService(identity, users, preferences, transactions);
    private final AppUser user = new AppUser(42, "Current user", UserStatus.ACTIVE);

    @BeforeEach
    void provideTransactionStatus() {
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @Test
    void savesExplicitChoiceUnderTrustedOwnerInsideTheUserLockTransaction() {
        var input = new UserPreferenceWriteRequest("reply_style", "详细", "USER");
        var saved = new UserPreference(7, user.id(), input.key(), input.value(), "USER", OffsetDateTime.now());
        when(identity.currentUser()).thenReturn(user);
        when(users.findActiveByIdForShare(user.id())).thenReturn(Optional.of(user));
        when(preferences.save(user.id(), input.key(), input.value())).thenReturn(saved);
        assertThat(service.savePreference(input)).isEqualTo(saved);
        var ordered = inOrder(transactions, identity, users, preferences);
        ordered.verify(transactions).getTransaction(any());
        ordered.verify(identity).currentUser();
        ordered.verify(users).findActiveByIdForShare(user.id());
        ordered.verify(preferences).save(user.id(), "reply_style", "详细");
        ordered.verify(transactions).commit(any());
        verifyNoMoreInteractions(identity, users, preferences);
    }

    @Test
    void missingOrDisabledIdentityAndFailedActiveUserLockCannotWrite() {
        var input = new UserPreferenceWriteRequest("reply_style", "简短", "USER");
        when(identity.currentUser()).thenReturn(null, new AppUser(user.id(), "Disabled", UserStatus.DISABLED), user);
        when(users.findActiveByIdForShare(user.id())).thenReturn(Optional.empty());
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThatThrownBy(() -> service.savePreference(input)).isInstanceOfSatisfying(BusinessDataException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        }
        verifyNoInteractions(preferences);
        verify(transactions, times(3)).rollback(any());
    }

    @Test
    void persistenceFailureRollsBackAndIsNeverConvertedIntoSuccess() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findActiveByIdForShare(user.id())).thenReturn(Optional.of(user));
        var failure = new DataAccessResourceFailureException("Test storage failure");
        when(preferences.save(user.id(), "reply_style", "简短")).thenThrow(failure);
        assertThatThrownBy(() -> service.savePreference(new UserPreferenceWriteRequest("reply_style", "简短", "USER")))
                .isSameAs(failure);
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }

    @Test
    void nullWriteIsRejectedWithoutStartingAnyBusinessOperation() {
        assertThatIllegalArgumentException().isThrownBy(() -> service.savePreference(null));
        verifyNoInteractions(identity, users, preferences);
        verify(transactions, never()).getTransaction(any());
    }

    @Test
    void deletesOnlyOneTrustedOwnersExactKeyWithTheExistingWriteLockAndTransaction() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findActiveByIdForShare(user.id())).thenReturn(Optional.of(user));
        // Deletion can clear legacy keys too; it does not grant permission to write those keys.
        when(preferences.deleteByKey(user.id(), "focus_minutes")).thenReturn(1, 0);
        service.deletePreference("focus_minutes");
        service.deletePreference("focus_minutes");
        var ordered = inOrder(transactions, identity, users, preferences);
        for (int attempt = 0; attempt < 2; attempt++) {
            ordered.verify(transactions).getTransaction(any());
            ordered.verify(identity).currentUser();
            ordered.verify(users).findActiveByIdForShare(user.id());
            ordered.verify(preferences).deleteByKey(user.id(), "focus_minutes");
            ordered.verify(transactions).commit(any());
        }
        verifyNoMoreInteractions(identity, users, preferences);
    }

    @Test
    void rejectsInvalidDeleteKeysBeforeStartingAUserOrStorageOperation() {
        for (String key : new String[] {null, "", " \t\n", "k".repeat(65)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.deletePreference(key));
        }
        verifyNoInteractions(identity, users, preferences);
        verify(transactions, never()).getTransaction(any());
    }

    @Test
    void deletingRequiresAnActiveIdentityAndThePersistentUserLock() {
        when(identity.currentUser()).thenReturn(null, new AppUser(user.id(), "Disabled", UserStatus.DISABLED), user);
        when(users.findActiveByIdForShare(user.id())).thenReturn(Optional.empty());
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThatThrownBy(() -> service.deletePreference("reply_style")).isInstanceOfSatisfying(BusinessDataException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        }
        verifyNoInteractions(preferences);
        verify(transactions, times(3)).rollback(any());
    }

    @Test
    void deletionFailureRollsBackAndCannotPretendThePreferenceWasCleared() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findActiveByIdForShare(user.id())).thenReturn(Optional.of(user));
        var failure = new DataAccessResourceFailureException("Test deletion failure");
        when(preferences.deleteByKey(user.id(), "reply_style")).thenThrow(failure);
        assertThatThrownBy(() -> service.deletePreference("reply_style")).isSameAs(failure);
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }

    @Test
    void readsOnlyTheCurrentTrustedUsersPreferencesWithoutWriting() {
        var saved = new UserPreference(7, user.id(), "reply_style", "简短", "USER", OffsetDateTime.now());
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user));
        when(preferences.findAllByUserId(user.id())).thenReturn(List.of(saved));

        assertThat(service.listPreferences()).containsExactly(saved);
        verify(identity).currentUser();
        verify(users).findById(user.id());
        verify(preferences).findAllByUserId(user.id());
        verifyNoMoreInteractions(identity, users, preferences);
    }

    @Test
    void returnsEmptyCollectionWhenCurrentUserHasNoPreferences() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user));
        when(preferences.findAllByUserId(user.id())).thenReturn(List.of());
        assertThat(service.listPreferences()).isEmpty();
    }

    @Test
    void rejectsMissingOrDisabledTrustedIdentityBeforeReadingPreferences() {
        when(identity.currentUser()).thenReturn(null, new AppUser(user.id(), "Disabled", UserStatus.DISABLED));
        assertForbidden();
        assertForbidden();
        verifyNoInteractions(users, preferences);
    }

    @Test
    void rechecksStoredUserOnEveryReadAndRejectsDisabledOrDeletedAccount() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(user.id())).thenReturn(Optional.of(user),
                Optional.of(new AppUser(user.id(), "Disabled", UserStatus.DISABLED)), Optional.empty());
        when(preferences.findAllByUserId(user.id())).thenReturn(List.of());
        assertThat(service.listPreferences()).isEmpty();
        assertForbidden();
        assertForbidden();
        verify(preferences, times(1)).findAllByUserId(user.id());
    }

    private void assertForbidden() {
        assertThatThrownBy(service::listPreferences).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
    }
}
