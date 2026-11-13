package com.sharkat.aiagent.focusbuddy.service;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boundary checks for the shared timer arithmetic. A fixed clock keeps every case deterministic
 * without sleeping, and the deadline edge (remaining 0, due exactly now) is covered explicitly.
 */
class FocusTimingTest {
    private static final Instant NOW = Instant.parse("2026-10-31T12:00:00Z");
    private static final OffsetDateTime NOW_UTC = OffsetDateTime.parse("2026-10-31T12:00:00Z");

    private final FocusTiming timing = new FocusTiming(Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void readsTheInjectedClock() {
        assertThat(timing.now()).isEqualTo(NOW);
        assertThat(timing.nowUtc()).isEqualTo(NOW_UTC);
    }

    @Test
    void deadlineIsTheConfiguredDurationAfterTheGivenStart() {
        assertThat(timing.dueAtAfter(300)).isEqualTo(NOW_UTC.plusSeconds(300));
        assertThat(FocusTiming.dueAt(NOW_UTC, 60)).isEqualTo(NOW_UTC.plusSeconds(60));
    }

    @Test
    void remainingSecondsRoundPartialSecondsUp() {
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusNanos(1)), 300)).isEqualTo(1);
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusNanos(500_000)), 300)).isEqualTo(1);
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusSeconds(1).plusNanos(1)), 300)).isEqualTo(2);
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusMillis(1)), 300)).isEqualTo(1);
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusMillis(1500)), 300)).isEqualTo(2);
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusSeconds(300)), 300)).isEqualTo(300);
    }

    @Test
    void remainingSecondsAreZeroAtAndAfterTheDeadline() {
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW), 300)).isZero();
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.minusMillis(1)), 300)).isZero();
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.minusSeconds(120)), 300)).isZero();
    }

    @Test
    void remainingSecondsAreClampedToTheConfiguredDuration() {
        assertThat(FocusTiming.remainingSeconds(NOW, utc(NOW.plusSeconds(3600)), 300)).isEqualTo(300);
    }

    @Test
    void expiryBoundaryIsInclusiveAndNullDeadlineIsNotExpired() {
        assertThat(FocusTiming.expired(NOW, utc(NOW))).isTrue();
        assertThat(FocusTiming.expired(NOW, utc(NOW.minusMillis(1)))).isTrue();
        assertThat(FocusTiming.expired(NOW, utc(NOW.plusMillis(1)))).isFalse();
        assertThat(FocusTiming.expired(NOW, null)).isFalse();
    }

    @Test
    void fixedClockKeepsTheDeadlineEdgeStable() {
        OffsetDateTime dueAt = utc(NOW.plusSeconds(60));

        assertThat(FocusTiming.remainingSeconds(timing.now(), dueAt, 60)).isEqualTo(60);
        assertThat(FocusTiming.remainingSeconds(timing.now(), dueAt.minusSeconds(60), 60)).isZero();
        assertThat(FocusTiming.expired(timing.now(), dueAt.minusSeconds(60))).isTrue();
    }

    private static OffsetDateTime utc(Instant instant) {
        return FocusTiming.utc(instant);
    }
}
