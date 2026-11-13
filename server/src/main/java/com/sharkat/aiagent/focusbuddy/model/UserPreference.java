package com.sharkat.aiagent.focusbuddy.model;

import java.time.OffsetDateTime;

public record UserPreference(long id, long userId, String prefKey, String prefValue,
                             String source, OffsetDateTime updatedAt) { }
