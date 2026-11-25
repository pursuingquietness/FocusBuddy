package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.CreateSessionCommand;
import com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload;
import com.sharkat.aiagent.focusbuddy.dto.SessionEventPayload;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.FORBIDDEN;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.NOT_FOUND;

/**
 * Authoritative timer state machine. The database row plus the injected clock decide every
 * remaining second; a start request key makes "start" safe to retry, and terminal states never
 * return to RUNNING. Lazy expiry keeps an already-due RUNNING session from blocking a new start;
 * {@link #expireIfDue(long)} is the reusable single-session version of that settlement.
 */
public final class FocusSessionService {
    private static final String START_KEY_PREFIX = "focus-session-start:v1:";
    private static final Logger log = LoggerFactory.getLogger(FocusSessionService.class);

    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskRepository tasks;
    private final FocusSessionRepository sessions;
    private final TaskEventRepository events;
    private final TransactionTemplate transactions;
    private final FocusTiming timing;

    public FocusSessionService(CurrentUserProvider identity, AppUserRepository users, TaskRepository tasks,
                               FocusSessionRepository sessions, TaskEventRepository events,
                               PlatformTransactionManager transactionManager, Clock clock) {
        this.identity = identity;
        this.users = users;
        this.tasks = tasks;
        this.sessions = sessions;
        this.events = events;
        this.timing = new FocusTiming(clock);
        transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * One confirmed action: persist the CREATED session row, then atomically move it to RUNNING with
     * the server clock, the start request key and its content fingerprint. Retrying the same key with
     * the same content returns the original session; a different content under that key is rejected.
     * An existing active session is never ended implicitly — a not-yet-due one stays a conflict.
     */
    public FocusSession startNew(long taskId, Long stepId, int durationSeconds, UUID requestId) {
        var command = new CreateSessionCommand(taskId, stepId, durationSeconds);
        if (requestId == null) throw new IllegalArgumentException("Session start key is required");
        String fingerprint = startFingerprint(taskId, stepId, durationSeconds);
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var replay = sessions.findByStartRequestId(userId, requestId);
            if (replay.isPresent()) {
                var original = replay.get();
                if (!fingerprint.equals(original.startRequestFingerprint())) throw new BusinessDataException(CONFLICT);
                return original;
            }
            var task = tasks.findByIdForShare(userId, taskId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.CANCELLED) throw new BusinessDataException(CONFLICT);
            if (stepId != null && tasks.findStep(userId, taskId, stepId).isEmpty()) {
                throw new BusinessDataException(NOT_FOUND);
            }
            settleOverdueActiveSession(userId);
            if (sessions.findActive(userId).isPresent()) throw new BusinessDataException(CONFLICT);
            var created = sessions.insertCreated(userId, command);
            events.insertSessionCreated(userId, new CreationEventPayload.SessionCreated(1, "CREATED",
                    created.taskId(), created.id(), command.stepId(), command.durationSeconds()));
            Instant now = timing.now();
            OffsetDateTime startAt = FocusTiming.utc(now);
            OffsetDateTime dueAt = FocusTiming.dueAt(startAt, command.durationSeconds());
            var started = sessions.start(userId, created.id(), created.version(), startAt, dueAt, requestId, fingerprint)
                    .orElseThrow(() -> new BusinessDataException(CONFLICT));
            events.insertSessionEvent(userId, started.taskId(), started.id(), "SESSION_STARTED",
                    new SessionEventPayload.Started(startAt, dueAt));
            return started;
        });
    }

    /**
     * Reusable single-session expiry: a due RUNNING session becomes ENDED / EXPIRED exactly once.
     * The row is locked before the conditional (status, version) update, so concurrent or repeated
     * calls observe ENDED and write no second event. Task and report state are left untouched.
     */
    public FocusSession expireIfDue(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            return expireIfDue(userId, locked(userId, sessionId), timing.now());
        });
    }

    /**
     * Bounded background-scan entry. One call handles at most {@code limit} due RUNNING rows, so the
     * scheduler never loops: the next run simply scans again (including after an application restart,
     * because the query reads the database). Each row is settled in its own transaction through the
     * same single-session expiry path, which means repeated or concurrent scans write no second
     * event, and a failing row stays due for the next round.
     */
    public int expireDueSessions(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("Invalid expiry batch size");
        }
        var due = transactions.execute(status -> sessions.findDueRunning(FocusTiming.utc(timing.now()), limit));
        int settled = 0;
        for (var candidate : due) {
            try {
                var transitioned = transactions.execute(status -> {
                    var current = locked(candidate.userId(), candidate.id());
                    // The helper returns the locked instance unchanged when no transition occurs.
                    return expireIfDue(candidate.userId(), current, timing.now()) != current;
                });
                if (Boolean.TRUE.equals(transitioned)) {
                    settled++;
                }
            } catch (RuntimeException failure) {
                log.warn("Focus session expiry failed for session id {} ({}); retrying next round",
                        candidate.id(), failure.getClass().getSimpleName());
            }
        }
        return settled;
    }

    public FocusSession pause(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var session = locked(userId, sessionId);
            Instant now = timing.now();
            var settled = expireIfDue(userId, session, now);
            if (settled != session) return settled;
            if (session.status() == SessionStatus.PAUSED) return session;
            if (session.status() != SessionStatus.RUNNING || session.dueAt() == null) {
                throw new BusinessDataException(CONFLICT);
            }
            int remaining = FocusTiming.remainingSeconds(now, session.dueAt(), session.durationSeconds());
            var paused = sessions.pause(userId, sessionId, session.version(), remaining)
                    .orElseThrow(() -> new BusinessDataException(CONFLICT));
            events.insertSessionEvent(userId, paused.taskId(), paused.id(), "SESSION_PAUSED",
                    new SessionEventPayload.Paused(remaining, FocusTiming.utc(now), session.dueAt()));
            return paused;
        });
    }

    public FocusSession resume(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var candidate = sessions.findById(userId, sessionId)
                    .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            var task = tasks.findByIdForShare(userId, candidate.taskId())
                    .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            if (task.status() == TaskStatus.CANCELLED) throw new BusinessDataException(CONFLICT);
            var session = locked(userId, sessionId);
            if (session.status() == SessionStatus.RUNNING) return session;
            if (session.status() != SessionStatus.PAUSED || session.remainingSeconds() == null
                    || session.remainingSeconds() <= 0) {
                throw new BusinessDataException(CONFLICT);
            }
            int remaining = session.remainingSeconds();
            OffsetDateTime dueAt = timing.dueAtAfter(remaining);
            var resumed = sessions.resume(userId, sessionId, session.version(), dueAt)
                    .orElseThrow(() -> new BusinessDataException(CONFLICT));
            events.insertSessionEvent(userId, resumed.taskId(), resumed.id(), "SESSION_RESUMED",
                    new SessionEventPayload.Resumed(dueAt, remaining));
            return resumed;
        });
    }

    public FocusSession end(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var session = locked(userId, sessionId);
            if (session.status() == SessionStatus.ENDED) return session;
            Instant now = timing.now();
            var settled = expireIfDue(userId, session, now);
            if (settled != session) return settled;
            if (session.status() != SessionStatus.RUNNING && session.status() != SessionStatus.PAUSED) {
                throw new BusinessDataException(CONFLICT);
            }
            int remaining;
            OffsetDateTime scheduledDueAt = null;
            if (session.status() == SessionStatus.RUNNING) {
                remaining = FocusTiming.remainingSeconds(now, session.dueAt(), session.durationSeconds());
                scheduledDueAt = session.dueAt();
            } else {
                remaining = session.remainingSeconds() == null ? 0 : session.remainingSeconds();
            }
            var ended = sessions.finish(userId, sessionId, session.version(), SessionStatus.ENDED, remaining,
                            FocusTiming.utc(now), "USER_ENDED")
                    .orElseThrow(() -> new BusinessDataException(CONFLICT));
            events.insertSessionEvent(userId, ended.taskId(), ended.id(), "SESSION_ENDED",
                    new SessionEventPayload.Ended(remaining, "USER_ENDED", scheduledDueAt, FocusTiming.utc(now)));
            return ended;
        });
    }

    public FocusSession cancel(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return transactions.execute(status -> {
            long userId = activeUser(true);
            var session = locked(userId, sessionId);
            if (session.status() == SessionStatus.CANCELLED) return session;
            if (session.status() == SessionStatus.ENDED) throw new BusinessDataException(CONFLICT);
            Instant now = timing.now();
            var settled = expireIfDue(userId, session, now);
            if (settled != session) return settled;
            int remaining = switch (session.status()) {
                case CREATED -> session.durationSeconds();
                case PAUSED -> session.remainingSeconds() == null ? 0 : session.remainingSeconds();
                default -> session.dueAt() == null ? 0
                        : FocusTiming.remainingSeconds(now, session.dueAt(), session.durationSeconds());
            };
            var cancelled = sessions.finish(userId, sessionId, session.version(), SessionStatus.CANCELLED, remaining,
                            FocusTiming.utc(now), "USER_CANCELLED")
                    .orElseThrow(() -> new BusinessDataException(CONFLICT));
            events.insertSessionEvent(userId, cancelled.taskId(), cancelled.id(), "SESSION_CANCELLED",
                    new SessionEventPayload.Cancelled(remaining, session.status().name(),
                            session.status() == SessionStatus.RUNNING ? session.dueAt() : null, FocusTiming.utc(now)));
            return cancelled;
        });
    }

    public Optional<FocusSession> active() {
        return transactions.execute(status -> sessions.findActive(activeUser(false)));
    }

    public Optional<FocusSession> find(long sessionId) {
        if (sessionId <= 0) throw new IllegalArgumentException("Invalid session ID");
        return transactions.execute(status -> sessions.findById(activeUser(false), sessionId));
    }

    /**
     * Finishes an already-due RUNNING session before a new timer is allowed. The row is locked
     * again before settling so a concurrent request cannot write a second expiry event.
     */
    private void settleOverdueActiveSession(long userId) {
        Instant now = timing.now();
        sessions.findActive(userId)
                .filter(active -> active.status() == SessionStatus.RUNNING
                        && FocusTiming.expired(now, active.dueAt()))
                .flatMap(overdue -> sessions.findByIdForUpdate(userId, overdue.id()))
                .ifPresent(locked -> expireIfDue(userId, locked, timing.now()));
    }

    /**
     * Ends one due RUNNING session: conditional update on (status, version) plus a SYSTEM event
     * carrying both the scheduled deadline and the processing time. Any other state is returned
     * unchanged, so replaying the same expiry never writes a second SESSION_ENDED.
     */
    private FocusSession expireIfDue(long userId, FocusSession session, Instant now) {
        if (session.status() != SessionStatus.RUNNING || session.dueAt() == null
                || !FocusTiming.expired(now, session.dueAt())) {
            return session;
        }
        var ended = sessions.finish(userId, session.id(), session.version(), SessionStatus.ENDED, 0,
                        session.dueAt(), "EXPIRED")
                .orElseThrow(() -> new BusinessDataException(CONFLICT));
        events.insertSystemSessionEvent(userId, ended.taskId(), ended.id(), "SESSION_ENDED",
                new SessionEventPayload.Ended(0, "EXPIRED", session.dueAt(), FocusTiming.utc(now)));
        return ended;
    }

    private FocusSession locked(long userId, long sessionId) {
        return sessions.findByIdForUpdate(userId, sessionId).orElseThrow(() -> new BusinessDataException(NOT_FOUND));
    }

    private long activeUser(boolean lockForWrite) {
        var current = identity.currentUser();
        if (current == null || current.status() != UserStatus.ACTIVE) throw new BusinessDataException(FORBIDDEN);
        // Lock before looking up the request key, so a concurrent retry sees the committed original.
        var stored = lockForWrite ? users.findActiveByIdForNoKeyUpdate(current.id()) : users.findById(current.id());
        return stored.filter(user -> user.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new BusinessDataException(FORBIDDEN)).id();
    }

    /** Content fingerprint of one confirmed create-and-start request; identity is never part of it. */
    private static String startFingerprint(long taskId, Long stepId, int durationSeconds) {
        return sha256(START_KEY_PREFIX + "task:" + taskId + ":" + stepId + ":" + durationSeconds);
    }

    private static String sha256(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }
}
