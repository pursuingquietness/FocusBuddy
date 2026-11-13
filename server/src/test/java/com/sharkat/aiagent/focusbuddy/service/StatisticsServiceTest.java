package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.OffsetDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StatisticsServiceTest {
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final FocusSessionRepository sessions = mock(FocusSessionRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final StatisticsService service = new StatisticsService(identity, users, tasks, sessions, events, transactions);
    private final AppUser user = new AppUser(42, "Owner", UserStatus.ACTIVE);
    private final StatisticsRange range = new StatisticsRange(OffsetDateTime.parse("2026-11-01T00:00Z"), OffsetDateTime.parse("2026-11-02T00:00Z"));

    private void active() {
        when(identity.currentUser()).thenReturn(user);
        when(users.findById(42)).thenReturn(Optional.of(user));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    }

    @Test
    void returnsThreeSeparateUnitsForTheTrustedUserWithinOneReadOnlySnapshot() {
        active();
        when(tasks.countCompleted(42, range)).thenReturn(2L);
        when(sessions.countEnded(42, range)).thenReturn(new StatisticsResponse.Sessions(3, 4));
        when(events.countSelfReports(42, range)).thenReturn(new StatisticsResponse.SelfReports(5, 6));
        var result = service.overview(range);
        assertThat(result.tasks().completedCount()).isEqualTo(2);
        assertThat(result.sessions()).isEqualTo(new StatisticsResponse.Sessions(3, 4));
        assertThat(result.selfReports()).isEqualTo(new StatisticsResponse.SelfReports(5, 6));
        assertThat(result.from()).isEqualTo("2026-11-01T00:00Z");
        verify(transactions).getTransaction(argThat(definition -> definition.isReadOnly()
                && definition.getIsolationLevel() == TransactionDefinition.ISOLATION_REPEATABLE_READ));
        verify(transactions).commit(any());
        verify(tasks).countCompleted(42, range);
        verify(sessions).countEnded(42, range);
        verify(events).countSelfReports(42, range);
        verifyNoMoreInteractions(tasks, sessions, events);
    }

    @Test
    void validEmptyAggregatesRemainZeroWithoutDerivedScores() {
        active();
        when(sessions.countEnded(42, range)).thenReturn(new StatisticsResponse.Sessions(0, 0));
        when(events.countSelfReports(42, range)).thenReturn(new StatisticsResponse.SelfReports(0, 0));
        var result = service.overview(range);
        assertThat(result.tasks().completedCount()).isZero();
        assertThat(result.sessions()).isEqualTo(new StatisticsResponse.Sessions(0, 0));
        assertThat(result.selfReports()).isEqualTo(new StatisticsResponse.SelfReports(0, 0));
    }

    @Test
    void normalizesOffsetsAndAcceptsExactly366DaysButRejectsInvalidRanges() {
        var start = OffsetDateTime.parse("2024-01-01T08:00+08:00");
        var year = new StatisticsRange(start, start.plusDays(366));
        assertThat(year.from()).isEqualTo(OffsetDateTime.parse("2024-01-01T00:00Z"));
        assertThat(year.to()).isEqualTo(OffsetDateTime.parse("2025-01-01T00:00Z"));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(null, start));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start, start));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start, start.minusSeconds(1)));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start, start.plusDays(366).plusNanos(1000)));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start.plusNanos(1), start.plusDays(1)));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start, start.plusDays(1).plusNanos(1)));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start.withYear(0), start));
        assertThatIllegalArgumentException().isThrownBy(() -> new StatisticsRange(start.withYear(9999), start.withYear(10000)));
        assertThatIllegalArgumentException().isThrownBy(() -> service.overview(null));
        verifyNoInteractions(identity, users, tasks, sessions, events, transactions);
    }

    @Test
    void missingDisabledAndStaleIdentityCannotReadAnyAggregate() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(identity.currentUser()).thenReturn(null, new AppUser(42, "Disabled", UserStatus.DISABLED), user, user);
        when(users.findById(42)).thenReturn(Optional.empty(), Optional.of(new AppUser(42, "Disabled", UserStatus.DISABLED)));
        for (int attempt = 0; attempt < 4; attempt++) {
            assertThatThrownBy(() -> service.overview(range)).isInstanceOfSatisfying(BusinessDataException.class,
                    failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
        }
        verifyNoInteractions(tasks, sessions, events);
    }

    @Test
    void aFailedAggregateCannotReturnPartialCountsOrFakeZeros() {
        active();
        when(tasks.countCompleted(42, range)).thenReturn(1L);
        var failure = new DataAccessResourceFailureException("private SQL");
        when(sessions.countEnded(42, range)).thenThrow(failure);
        assertThatThrownBy(() -> service.overview(range)).isSameAs(failure);
        verify(transactions).rollback(any());
        verifyNoInteractions(events);
    }

    @Test
    void ordinaryProfilesDoNotRegisterTheService() {
        new ApplicationContextRunner().withUserConfiguration(StatisticsService.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(StatisticsService.class));
    }
}
