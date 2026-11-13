package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class UserPreferenceWriteRequestTest {
    @Test
    void permitsOnlyTheTwoConfirmedReplyStylesFromExplicitUserInput() throws Exception {
        for (String value : new String[] {"简短", "详细"}) {
            var expected = new UserPreferenceWriteRequest("reply_style", value, "USER");
            var body = new ObjectMapper().readTree("{\"key\":\"reply_style\",\"value\":\"" + value + "\",\"source\":\"USER\"}");
            assertThat(UserPreferenceWriteRequest.from(body)).isEqualTo(expected);
        }
    }

    @Test
    void rejectsUnapprovedBlankMissingOrOversizedKeys() {
        for (String key : new String[] {null, "", " ", "REPLY_STYLE", " reply_style", "focus_minutes", "health_label", "k".repeat(65)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new UserPreferenceWriteRequest(key, "简短", "USER"));
        }
    }

    @Test
    void rejectsValuesOutsideTheExactAllowlistIncludingLengthBoundaries() {
        for (String value : new String[] {null, "", " ", " 简短", "详细 ", "short", "简短 😀", "x".repeat(1000), "x".repeat(1001)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new UserPreferenceWriteRequest("reply_style", value, "USER"));
        }
    }

    @Test
    void rejectsMissingInferredOrOversizedSources() {
        for (String source : new String[] {null, "", "user", "MODEL", "INFERRED", "USER ", "s".repeat(17)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new UserPreferenceWriteRequest("reply_style", "简短", source));
        }
    }
}
