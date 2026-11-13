package com.sharkat.aiagent.focusbuddy.schedule;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.ScheduleReminderRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static com.sharkat.aiagent.focusbuddy.schedule.ReminderData.*;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.FORBIDDEN;

@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class ScheduleReminderService {
    private static final List<Integer> MINUTES = List.of(5, 10, 15);
    private static final int MAX_LEAD = 15;
    private static final int LATE_MINUTES = 30;
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final ScheduleReminderRepository reminders;
    private final Clock clock;
    private final TransactionTemplate tx;

    public ScheduleReminderService(CurrentUserProvider identity, AppUserRepository users,
                                   ScheduleReminderRepository reminders, Clock clock, PlatformTransactionManager manager) {
        this.identity = identity;
        this.users = users;
        this.reminders = reminders;
        this.clock = clock;
        tx = new TransactionTemplate(manager);
    }

    public State get() {
        return tx.execute(status -> {
            long user = user(false);
            return state(user, reminders.leadMinutes(user), clock.instant());
        });
    }

    public State setLead(Lead lead) {
        if (lead == null || lead.minutes() == null || (lead.minutes() != 0 && !MINUTES.contains(lead.minutes()))) {
            throw new IllegalArgumentException("请选择到点提醒或提前 5、10、15 分钟。");
        }
        return tx.execute(status -> {
            long user = user(true);
            reminders.setLead(user, lead.minutes());
            return state(user, lead.minutes(), clock.instant());
        });
    }

    public State change(long id, Change change) {
        if (id <= 0 || change == null || change.action() == null || change.version() == null || change.version() < 0) {
            throw new IllegalArgumentException("缺少有效的提醒操作或版本。");
        }
        boolean snooze = change.action() == Action.SNOOZE;
        if (snooze ? change.minutes() == null || !MINUTES.contains(change.minutes()) : change.minutes() != null) {
            throw new IllegalArgumentException("请选择有效的稍后提醒时长。");
        }
        return tx.execute(status -> {
            long user = user(true);
            Instant now = clock.instant();
            int lead = reminders.leadMinutes(user);
            Notice current = due(user, id, lead, now);
            if (current == null || current.version() != change.version()) throw new BusinessDataException(CONFLICT);
            Instant next = snooze ? now.plus(change.minutes(), ChronoUnit.MINUTES) : null;
            if (next != null && !next.isBefore(expires(current))) throw new BusinessDataException(CONFLICT);
            String nextStatus = switch (change.action()) {
                case OPEN -> "OPENED";
                case SNOOZE -> "PENDING";
                case SKIP -> "SKIPPED";
                case DISMISS -> "DISMISSED";
            };
            if (!reminders.change(user, id, current.version(), nextStatus, next)) throw new BusinessDataException(CONFLICT);
            return state(user, lead, now);
        });
    }

    private State state(long user, int lead, Instant now) {
        Notice next = due(user, null, lead, now);
        var options = next == null ? List.<Integer>of() : MINUTES.stream()
                .filter(minutes -> now.plus(minutes, ChronoUnit.MINUTES).isBefore(expires(next))).toList();
        return new State(lead, now, next, options);
    }

    private Notice due(long user, Long id, int lead, Instant now) {
        return reminders.due(user, id, lead, now, now.minus(LATE_MINUTES, ChronoUnit.MINUTES),
                now.plus(MAX_LEAD, ChronoUnit.MINUTES)).orElse(null);
    }

    private static Instant expires(Notice notice) {
        return notice.startsAt().plus(LATE_MINUTES, ChronoUnit.MINUTES);
    }

    private long user(boolean write) {
        var user = identity.currentUser();
        if (user == null || user.status() != UserStatus.ACTIVE) throw new BusinessDataException(FORBIDDEN);
        // A reminder action and changes to the originating schedule/task serialize on the same account.
        var active = write ? users.findActiveByIdForNoKeyUpdate(user.id()) : users.findActiveByIdForShare(user.id());
        return active.orElseThrow(() -> new BusinessDataException(FORBIDDEN)).id();
    }
}
