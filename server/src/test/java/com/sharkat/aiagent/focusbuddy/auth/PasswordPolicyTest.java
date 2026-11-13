package com.sharkat.aiagent.focusbuddy.auth;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PasswordPolicyTest {
    @Test
    void usernamesAreCaseInsensitiveAndLimitedToSafeCharacters() {
        assertThat(PasswordAccounts.username("Alice_01")).isEqualTo("alice_01");
        for (String invalid : new String[]{"al", " alice", "alice@example", "用户一", "a".repeat(33)}) {
            assertThatThrownBy(() -> PasswordAccounts.username(invalid)).isInstanceOf(ResponseStatusException.class);
        }
    }

    @Test
    void bcryptLimitIsMeasuredInUtf8Bytes() {
        PasswordAccounts.checkNewPassword("专".repeat(24));
        assertThatThrownBy(() -> PasswordAccounts.checkNewPassword("专".repeat(25)))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> PasswordAccounts.checkNewPassword("short"))
                .isInstanceOf(ResponseStatusException.class);
    }
}
