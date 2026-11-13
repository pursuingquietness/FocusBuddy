package com.sharkat.aiagent.focusbuddy.dto;

import com.sharkat.aiagent.focusbuddy.model.UserPreference;

/** Public preference projection; database IDs and ownership fields stay internal. */
public record UserPreferenceResponse(String key, String value, String source) {
    public static UserPreferenceResponse from(UserPreference preference) {
        return new UserPreferenceResponse(preference.prefKey(), preference.prefValue(), preference.source());
    }
}
