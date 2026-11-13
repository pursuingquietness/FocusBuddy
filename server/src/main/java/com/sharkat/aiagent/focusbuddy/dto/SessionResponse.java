package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import com.sharkat.aiagent.focusbuddy.service.FocusTiming;

import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * HTTP view of a session. Remaining time is derived from the server clock for RUNNING sessions so
 * a browser clock or a stale page can never become the timer's source of truth. {@code serverTime}
 * is the server instant those values were computed with, so a client can offset its own display.
 */
public record SessionResponse(long id, long taskId, Long stepId, SessionStatus status, int durationSeconds,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime startAt,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime dueAt,
                              int remainingSeconds,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime serverTime,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime endedAt,
                              String endReason, long version,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime createdAt,
                              @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime updatedAt) {
    public static SessionResponse from(FocusSession session, Instant now) {
        return new SessionResponse(session.id(), session.taskId(), session.stepId(), session.status(),
                session.durationSeconds(), session.startAt(), session.dueAt(), remaining(session, now),
                FocusTiming.utc(now), session.endedAt(), session.endReason(), session.version(),
                session.createdAt(), session.updatedAt());
    }

    static int remaining(FocusSession session, Instant now) {
        if (session.status() == SessionStatus.RUNNING) {
            return FocusTiming.remainingSeconds(now, session.dueAt(), session.durationSeconds());
        }
        return session.remainingSeconds() == null ? 0 : session.remainingSeconds();
    }
}
