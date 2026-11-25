package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.JsonNode;

public record TaskConfirmationResponse(String operationId, JsonNode toolResult) { }
