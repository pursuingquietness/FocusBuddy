package com.sharkat.aiagent.focusbuddy.dto;

final class BusinessText {
    private BusinessText() { }

    static String normalize(String value) {
        return value == null ? "" : value.replaceAll("(?U)^\\s+|\\s+$", "").strip();
    }

    static String required(String value, int maximum, String field) {
        String normalized = normalize(value);
        if (normalized.isBlank() || normalized.indexOf('\0') >= 0
                || normalized.codePointCount(0, normalized.length()) > maximum) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return normalized;
    }
}
