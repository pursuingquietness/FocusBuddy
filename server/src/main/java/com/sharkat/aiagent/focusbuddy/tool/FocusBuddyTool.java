package com.sharkat.aiagent.focusbuddy.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.function.Supplier;

public interface FocusBuddyTool extends ToolCallback {
    Invocation prepare(String input, ToolContext context);

    @Override
    default String call(String input) {
        return call(input, null);
    }

    @Override
    default String call(String input, ToolContext context) {
        return prepare(input, context).result().get();
    }

    /** A null key represents rejected input. Its result can be serialized without touching business data. */
    record Invocation(Object key, Supplier<String> result) { }
}
