package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException.Reason.*;

/** Collect a single provider round before the shared tool validation and execution checks. */
final class StreamedAgentRound {
    private static final ObjectReader ARGUMENTS = new ObjectMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final int MAX_REASONING_CHARS = 24576;
    private int reasoningChars;
    private final StringBuilder text = new StringBuilder();
    private final List<AssistantMessage.ToolCall> calls = new ArrayList<>();
    private final ReplyPreview preview = new ReplyPreview();
    private String finish;

    void accept(ChatResponse chunk, int maxTools, Consumer<String> delta) {
        accept(chunk, maxTools, delta, ignored -> {});
    }

    void accept(ChatResponse chunk, int maxTools, Consumer<String> delta, Consumer<String> reasoning) {
        if (chunk.getResults().isEmpty()) return; // Usage-only frame.
        if (chunk.getResults().size() != 1 || chunk.getResult().getOutput() == null) throw invalid();
        var result = chunk.getResult();
        var output = result.getOutput();
        String part = output.getText();
        Object rawReasoning = output.getMetadata().get("reasoningContent");
        String reasoningPart = rawReasoning instanceof String s && !s.isEmpty() ? s : null;
        if (reasoningPart != null || (part != null && !part.isEmpty()) || output.hasToolCalls()) {
            if (finish != null) throw invalid();
        }
        if (reasoningPart != null && reasoningChars < MAX_REASONING_CHARS) {
            int allow = MAX_REASONING_CHARS - reasoningChars;
            String forwarded = reasoningPart.length() <= allow ? reasoningPart : reasoningPart.substring(0, allow);
            reasoningChars += forwarded.length();
            reasoning.accept(forwarded);
        }
        collectCalls(output.getToolCalls(), maxTools);
        if (part != null && !part.isEmpty()) {
            if (part.length() > 24576 - text.length()) throw invalid();
            text.append(part);
            if (calls.isEmpty()) {
                String visible = preview.append(part);
                if (!visible.isEmpty()) delta.accept(visible);
            }
        }
        String reason = result.getMetadata().getFinishReason();
        if (reason != null && !reason.isBlank() && !"null".equalsIgnoreCase(reason)) {
            if (finish != null && !finish.equalsIgnoreCase(reason)) throw invalid();
            finish = reason;
        }
    }

    // DashScope 1.0.0.2 starts a new list entry for every nonblank ID, even when a
    // provider repeats the same ID on each argument delta within a single chunk.
    private void collectCalls(List<ToolCall> entries, int maxTools) {
        for (int i = 0; i < entries.size(); i++) {
            if (calls.size() >= maxTools) throw new FocusBuddyAgentException(AGENT_LIMIT_REACHED);
            ToolCall first = entries.get(i);
            if (first.id() != null && !first.id().isBlank() && i + 1 < entries.size()
                    && first.id().equals(entries.get(i + 1).id()) && !completeObject(first.arguments())) {
                var arguments = new StringBuilder();
                do {
                    ToolCall part = entries.get(i);
                    if (!"function".equals(part.type()) || (part.name() != null && !part.name().isBlank()
                            && !part.name().equals(first.name()))) throw invalid();
                    if (part.arguments() != null) {
                        if (part.arguments().length() > 16384 - arguments.length()) throw invalid();
                        arguments.append(part.arguments());
                    }
                    i++;
                } while (i < entries.size() && first.id().equals(entries.get(i).id()));
                i--;
                String merged = arguments.toString();
                if (!completeObject(merged)) throw invalid();
                first = new ToolCall(first.id(), first.type(), first.name(), merged);
            }
            calls.add(first);
        }
    }

    private static boolean completeObject(String arguments) {
        if (arguments == null || arguments.isBlank()) return false;
        try {
            return ARGUMENTS.readTree(arguments).isObject();
        } catch (JsonProcessingException malformed) {
            return false;
        }
    }

    ChatResponse result() {
        if (finish == null) throw invalid();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text.toString(), Map.of(), calls),
                ChatGenerationMetadata.builder().finishReason(finish).build())));
    }

    private static FocusBuddyAgentException invalid() {
        return new FocusBuddyAgentException(INVALID_MODEL_OUTPUT);
    }
}
