package com.sharkat.aiagent.focusbuddy.dto;

public record TaskOrderCursor(long version, boolean terminal, long rank, long id) {
    public String encode(String mode) {
        return mode + "." + version + "." + (terminal ? "1" : "0") + "." + rank + "." + id;
    }

    public static TaskOrderCursor decode(String token, String mode) {
        if (token == null) return null;
        if (token.length() > 100) throw new IllegalArgumentException("Invalid order cursor");
        var parts = token.split("\\.", -1);
        if (parts.length != 5 || !mode.equals(parts[0]) || !("0".equals(parts[2]) || "1".equals(parts[2]))) {
            throw new IllegalArgumentException("Invalid order cursor");
        }
        long version = Long.parseLong(parts[1]);
        long rank = Long.parseLong(parts[3]);
        long id = Long.parseLong(parts[4]);
        if (version < 0 || rank <= 0 || id <= 0) throw new IllegalArgumentException("Invalid order cursor");
        return new TaskOrderCursor(version, "1".equals(parts[2]), rank, id);
    }
}
