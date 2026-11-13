package com.sharkat.aiagent.focusbuddy.dto;

/** One exact category and a small evidence budget; never an unbounded history export. */
public record TaskHistoryQuery(String category, int limit) {
    public static final int MAX_LIMIT = 10;

    public TaskHistoryQuery {
        category = BusinessText.required(category, 64, "category");
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("Invalid history limit");
    }
}
