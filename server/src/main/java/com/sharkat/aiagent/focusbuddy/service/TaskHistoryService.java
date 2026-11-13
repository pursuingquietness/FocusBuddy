package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.TaskHistoryQuery;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.NotStartedFeedbackEvidence;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/** Current user's bounded feedback evidence; no model calls, mutation or cached history. */
@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public final class TaskHistoryService {
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskEventRepository events;

    public TaskHistoryService(CurrentUserProvider identity, AppUserRepository users, TaskEventRepository events) {
        this.identity = identity;
        this.users = users;
        this.events = events;
    }

    public List<TaskHistoryEntry> findRecent(String category, int limit) {
        var query = new TaskHistoryQuery(category, limit);
        return events.findRecentFeedback(activeUserId(), query.category(), query.limit());
    }

    /** Reads exactly the selected event; unavailable and ineligible events are indistinguishable. */
    public Optional<NotStartedFeedbackEvidence> findNotStartedFeedbackEvidence(long eventId) {
        if (eventId <= 0) throw new IllegalArgumentException("Invalid event ID");
        return events.findNotStartedFeedbackEvidence(activeUserId(), eventId);
    }

    private long activeUserId() {
        var current = identity.currentUser();
        if (current == null || current.status() != UserStatus.ACTIVE) {
            throw new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
        }
        return users.findById(current.id()).filter(stored -> stored.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new BusinessDataException(BusinessDataException.Reason.FORBIDDEN)).id();
    }
}
