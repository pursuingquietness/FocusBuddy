package com.sharkat.aiagent.focusbuddy.tool;

import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;

import java.util.Objects;

/**
 * Backend-only, request-scoped evidence of an explicit user confirmation, not a model argument or token.
 * The caller must have accepted the user's confirmation of this exact command before creating it.
 * Never deserialize this object from client/model JSON or infer confirmation from model text.
 */
public final class TaskCreationConfirmation {
    public static final String CONTEXT_KEY = "focusbuddy.confirmedTaskCreation";
    private final long userId;
    private final CreateTaskCommand command;

    private TaskCreationConfirmation(long userId, CreateTaskCommand command) {
        this.userId = userId;
        this.command = command;
    }

    public static TaskCreationConfirmation afterExplicitUserConfirmation(CurrentUserProvider identity,
                                                                         CreateTaskCommand command) {
        Objects.requireNonNull(command, "Confirmed task command is required");
        var user = identity.currentUser();
        if (user == null || user.id() <= 0 || user.status() != UserStatus.ACTIVE) {
            throw new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
        }
        return new TaskCreationConfirmation(user.id(), command);
    }

    boolean matches(long currentUserId, CreateTaskCommand candidate) {
        return userId == currentUserId && command.fingerprint().equals(candidate.fingerprint());
    }

    public CreateTaskCommand commandFor(long currentUserId) {
        if (userId != currentUserId) throw new BusinessDataException(BusinessDataException.Reason.FORBIDDEN);
        return command;
    }
}
