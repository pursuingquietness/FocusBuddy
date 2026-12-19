package com.sharkat.aiagent.focusbuddy.service;

import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog;

@FunctionalInterface
public interface TaskSuggestionModel {
    String generate(String description);

    default String generate(String description, ModelCallLog call) {
        return generate(description);
    }

    default String repair(String description, String previousOutput, String feedback, ModelCallLog call) {
        return generate(description, call);
    }
}
