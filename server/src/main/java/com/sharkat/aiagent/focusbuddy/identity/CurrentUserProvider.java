package com.sharkat.aiagent.focusbuddy.identity;

import com.sharkat.aiagent.focusbuddy.model.AppUser;

/** Trusted identity entry point; client user IDs and chat IDs are not identities. */
public interface CurrentUserProvider {
    AppUser currentUser();
}
