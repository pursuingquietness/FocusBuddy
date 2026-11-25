package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutput;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** No cache or model judgement: every claimed reference is rechecked under the live trusted identity. */
@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public final class EvidenceValidationService {
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskEventRepository events;

    public EvidenceValidationService(CurrentUserProvider identity, AppUserRepository users, TaskEventRepository events) {
        this.identity = identity;
        this.users = users;
        this.events = events;
    }

    public List<RecentTaskRecordsTool.Evidence> validate(FocusBuddyAgentOutput output,
                                                        List<RecentTaskRecordsTool.Evidence> supplied) {
        var current = identity.currentUser();
        if (current == null || current.id() <= 0 || current.status() != UserStatus.ACTIVE) throw forbidden();
        var user = users.findById(current.id()).filter(stored -> stored.status() == UserStatus.ACTIVE).orElseThrow(this::forbidden);
        var shown = new HashMap<String, RecentTaskRecordsTool.Evidence>();
        supplied.forEach(record -> shown.put(record.eventId(), record));
        var verified = new ArrayList<RecentTaskRecordsTool.Evidence>();
        for (var claim : output.evidenceClaims()) {
            var original = shown.get(claim.eventId());
            if (original == null) throw invalid();
            var stored = events.findFeedbackEvidence(user.id(), Long.parseLong(claim.eventId())).orElseThrow(this::invalid);
            var actual = RecentTaskRecordsTool.Evidence.from(stored);
            if (!actual.equals(original) || actual.taskId() != claim.taskId() || actual.reportedStarted() != claim.reportedStarted()) {
                throw invalid();
            }
            verified.add(actual);
        }
        return List.copyOf(verified);
    }

    public boolean stillVisible(long userId, List<RecentTaskRecordsTool.Evidence> records) {
        return records.stream().distinct().allMatch(record ->
                events.findFeedbackEvidence(userId, Long.parseLong(record.eventId()))
                        .map(RecentTaskRecordsTool.Evidence::from).filter(record::equals).isPresent());
    }

    private BusinessDataException invalid() {
        return new BusinessDataException(BusinessDataException.Reason.NOT_FOUND);
    }

    private BusinessDataException forbidden() {
        return new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
    }
}
