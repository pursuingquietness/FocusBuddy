package com.sharkat.aiagent.focusbuddy.model;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;

public record TaskEvent(long id, long taskId, long userId, Long sessionId, String eventType,
                        String actorType, JsonNode payload, OffsetDateTime createdAt) { }
