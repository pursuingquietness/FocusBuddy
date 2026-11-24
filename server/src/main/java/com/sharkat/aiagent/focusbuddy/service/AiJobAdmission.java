package com.sharkat.aiagent.focusbuddy.service;

import java.util.UUID;

/** Called once for a new, committed PENDING job, outside the database transaction. */
@FunctionalInterface
public interface AiJobAdmission {
    Decision authorize(long userId, UUID jobId);

    enum Decision { ALLOW, DENY }
}
