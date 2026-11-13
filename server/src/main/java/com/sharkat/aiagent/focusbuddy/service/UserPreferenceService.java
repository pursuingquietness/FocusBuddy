package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.dto.UserPreferenceWriteRequest;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.UserPreferenceRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/** Shared business boundary; callers cannot choose the preference owner. */
@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public final class UserPreferenceService {
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final UserPreferenceRepository preferences;
    private final TransactionTemplate transactions;

    public UserPreferenceService(CurrentUserProvider identity, AppUserRepository users, UserPreferenceRepository preferences,
                                 PlatformTransactionManager transactionManager) {
        this.identity = identity;
        this.users = users;
        this.preferences = preferences;
        transactions = new TransactionTemplate(transactionManager);
    }

    public List<UserPreference> listPreferences() {
        return preferences.findAllByUserId(activeUser(false));
    }

    /** REST user confirmation is the only registered entry; no model tool calls this write. */
    public UserPreference savePreference(UserPreferenceWriteRequest request) {
        if (request == null) throw new IllegalArgumentException("Preference setting is required");
        return transactions.execute(status -> preferences.save(activeUser(true), request.key(), request.value()));
    }

    /** Clear one exact saved key, including legacy keys; missing rows are an idempotent success. */
    public void deletePreference(String key) {
        if (key == null || key.isBlank() || key.codePointCount(0, key.length()) > 64) {
            throw new IllegalArgumentException("Invalid preference key");
        }
        transactions.executeWithoutResult(status -> preferences.deleteByKey(activeUser(true), key));
    }

    private long activeUser(boolean lockForWrite) {
        var current = identity.currentUser();
        if (current == null || current.status() != UserStatus.ACTIVE) {
            throw new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
        }
        // Recheck persistent status rather than trusting a possibly cached identity snapshot.
        var stored = lockForWrite ? users.findActiveByIdForShare(current.id()) : users.findById(current.id());
        var user = stored.filter(found -> found.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new BusinessDataException(BusinessDataException.Reason.FORBIDDEN));
        return user.id();
    }
}
