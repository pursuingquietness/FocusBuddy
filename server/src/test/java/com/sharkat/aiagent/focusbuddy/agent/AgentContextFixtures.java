package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Unrelated tool/model tests still assemble real bounded context without accessing SQL. */
public final class AgentContextFixtures {
    private AgentContextFixtures() { }

    public static FocusBuddyPromptContext empty(ObjectMapper json) {
        return new FocusBuddyPromptContext(mock(UserPreferenceService.class), mock(TaskHistoryService.class), json, 6, 3, 64);
    }

    public static EvidenceValidationService validator() {
        var user = new AppUser(7, "fixture", UserStatus.ACTIVE);
        var users = mock(AppUserRepository.class);
        when(users.findById(7)).thenReturn(Optional.of(user));
        return new EvidenceValidationService(() -> user, users, mock(TaskEventRepository.class));
    }

    public static String output(String reply) {
        try {
            return new ObjectMapper().writeValueAsString(Map.of("reply", reply, "evidence_record_ids", List.of(), "evidence_claims", List.of()));
        } catch (Exception failure) { throw new AssertionError(failure); }
    }
}
