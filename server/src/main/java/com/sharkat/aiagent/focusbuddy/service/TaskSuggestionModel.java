package com.sharkat.aiagent.focusbuddy.service;

@FunctionalInterface
public interface TaskSuggestionModel {
    String generate(String description);
}
