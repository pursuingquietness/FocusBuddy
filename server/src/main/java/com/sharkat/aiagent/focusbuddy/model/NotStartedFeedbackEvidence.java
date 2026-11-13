package com.sharkat.aiagent.focusbuddy.model;

import java.time.OffsetDateTime;

/** A stored user self-report. The optional step comes from the explicitly linked session. */
public record NotStartedFeedbackEvidence(long eventId, long taskId, Long stepId, Long sessionId,
                                         OffsetDateTime eventTime, String eventType) { }
