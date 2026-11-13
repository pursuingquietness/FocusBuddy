package com.sharkat.aiagent.focusbuddy.agent;

import java.util.regex.Pattern;

/** Emits only the first top-level reply string. The complete JSON is still parsed and verified independently. */
final class ReplyPreview {
    private static final Pattern PREFIX = Pattern.compile("[ \\t\\r\\n]*\\{[ \\t\\r\\n]*\"reply\"[ \\t\\r\\n]*:[ \\t\\r\\n]*\"");
    private final StringBuilder header = new StringBuilder();
    private boolean started;
    private boolean closed;
    private boolean escape;
    private int digits;
    private int unicode;
    private char highSurrogate;
    private int shown;

    String append(String part) {
        if (closed) return "";
        if (!started) {
            var prefix = PREFIX.matcher(header.append(part));
            if (!prefix.lookingAt()) {
                closed = !prefix.hitEnd() || header.length() > 256;
                return "";
            }
            part = header.substring(prefix.end());
            header.setLength(0);
            started = true;
        }
        var delta = new StringBuilder();
        for (int i = 0; i < part.length() && !closed; i++) {
            char c = part.charAt(i);
            if (digits > 0) {
                int digit = c < 128 ? Character.digit(c, 16) : -1;
                if (digit < 0) closed = true;
                else {
                    unicode = unicode * 16 + digit;
                    if (--digits == 0) emit((char) unicode, delta);
                }
            } else if (escape) {
                escape = false;
                switch (c) {
                    case 'u' -> { digits = 4; unicode = 0; }
                    case '"', '\\', '/' -> emit(c, delta);
                    case 'b' -> emit('\b', delta);
                    case 'f' -> emit('\f', delta);
                    case 'n' -> emit('\n', delta);
                    case 'r' -> emit('\r', delta);
                    case 't' -> emit('\t', delta);
                    default -> closed = true;
                }
            } else if (c == '"') closed = true;
            else if (c == '\\') escape = true;
            else if (c < 0x20) closed = true;
            else emit(c, delta);
        }
        return delta.toString();
    }

    private void emit(char c, StringBuilder delta) {
        if (c == 0 || shown >= 4000) {
            closed = true;
        } else if (highSurrogate != 0) {
            if (Character.isLowSurrogate(c)) {
                delta.append(highSurrogate).append(c);
                highSurrogate = 0;
                shown++;
            } else closed = true;
        } else if (Character.isHighSurrogate(c)) {
            highSurrogate = c;
        } else if (Character.isLowSurrogate(c)) {
            closed = true;
        } else {
            delta.append(c);
            shown++;
        }
    }
}
