package com.sharkat.aiagent.focusbuddy.dto;

import java.util.List;

public record StepOrderResponse(long version, List<Integer> links, List<Long> customIds, List<Long> randomIds) { }
