package com.sharkat.aiagent.focusbuddy.service;

import java.util.UUID;

/** Called once for a new, committed PENDING job, outside the database transaction. */
@FunctionalInterface
public interface AiJobAdmission {
    Decision authorize(long userId, UUID jobId);

    default Result evaluate(long userId, UUID jobId) {
        Decision decision = authorize(userId, jobId);
        if (decision == null) return Result.unavailable();
        return switch (decision) {
            case ALLOW -> Result.allow(null);
            case RATE_LIMITED -> Result.rateLimited();
            case DENY -> Result.deny();
            case UNAVAILABLE -> Result.unavailable();
        };
    }

    enum Decision { ALLOW, RATE_LIMITED, DENY, UNAVAILABLE }

    record Result(Decision decision, String redisRunId) {
        public static Result allow(String redisRunId) { return new Result(Decision.ALLOW, redisRunId); }
        public static Result rateLimited() { return new Result(Decision.RATE_LIMITED, null); }
        public static Result deny() { return new Result(Decision.DENY, null); }
        public static Result unavailable() { return new Result(Decision.UNAVAILABLE, null); }
    }
}
