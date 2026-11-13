package com.sharkat.aiagent.focusbuddy.repository;

final class FocusBuddySql {
    private FocusBuddySql() { }

    // SQL identifiers cannot be bound; callers supply only internal table-name constants.
    static String table(String schema, String table) {
        if (schema == null || !schema.matches("[a-z][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Invalid FocusBuddy database schema");
        }
        return schema + "." + table;
    }
}
