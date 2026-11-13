package com.sharkat.aiagent.focusbuddy.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FocusSessionExpiryJobTest {

    @Test
    void oneRunAsksTheServiceForOneBoundedBatch() {
        FocusSessionService sessions = mock(FocusSessionService.class);
        when(sessions.expireDueSessions(7)).thenReturn(2);

        new FocusSessionExpiryJob(sessions, 7).expireDueSessions();

        verify(sessions).expireDueSessions(7);
    }

    @Test
    void aFailingScanIsLeftForTheNextRunInsteadOfBreakingTheScheduler() {
        FocusSessionService sessions = mock(FocusSessionService.class);
        when(sessions.expireDueSessions(5)).thenThrow(new IllegalStateException("database busy"));

        assertThatCode(() -> new FocusSessionExpiryJob(sessions, 5).expireDueSessions()).doesNotThrowAnyException();
    }
}
