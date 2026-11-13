package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public final class StatisticsService {
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskRepository tasks;
    private final FocusSessionRepository sessions;
    private final TaskEventRepository events;
    private final TransactionTemplate transactions;

    public StatisticsService(CurrentUserProvider identity, AppUserRepository users, TaskRepository tasks,
                             FocusSessionRepository sessions, TaskEventRepository events, PlatformTransactionManager manager) {
        this.identity = identity;
        this.users = users;
        this.tasks = tasks;
        this.sessions = sessions;
        this.events = events;
        transactions = new TransactionTemplate(manager);
        transactions.setReadOnly(true);
        // All three independent aggregates describe the same database snapshot without row locks.
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public StatisticsResponse overview(StatisticsRange range) {
        if (range == null) throw new IllegalArgumentException("Statistics range is required");
        var current = identity.currentUser();
        if (current == null || current.id() <= 0 || current.status() != UserStatus.ACTIVE) throw forbidden();
        return transactions.execute(status -> {
            var user = users.findById(current.id()).filter(stored -> stored.status() == UserStatus.ACTIVE)
                    .orElseThrow(this::forbidden);
            var completed = new StatisticsResponse.Tasks(tasks.countCompleted(user.id(), range));
            var ended = sessions.countEnded(user.id(), range);
            var reports = events.countSelfReports(user.id(), range);
            return new StatisticsResponse(range.from().toString(), range.to().toString(), completed, ended, reports);
        });
    }

    private BusinessDataException forbidden() {
        return new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
    }
}
