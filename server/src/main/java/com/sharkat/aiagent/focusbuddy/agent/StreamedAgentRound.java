package com.sharkat.aiagent.focusbuddy.agent;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentException.Reason.*;

/** DashScope merges fragmented tool calls in its adapter. Only complete calls reach the shared agent checks. */
final class StreamedAgentRound {
    private final StringBuilder text = new StringBuilder();
    private final List<AssistantMessage.ToolCall> calls = new ArrayList<>();
    private final ReplyPreview preview = new ReplyPreview();
    private String finish;

    void accept(ChatResponse chunk, int maxTools, Consumer<String> delta) {
        if (chunk.getResults().isEmpty()) return; // Usage-only frame.
        if (chunk.getResults().size() != 1 || chunk.getResult().getOutput() == null) throw invalid();
        var result = chunk.getResult();
        var output = result.getOutput();
        String part = output.getText();
        if ((part != null && !part.isEmpty()) || output.hasToolCalls()) {
            if (finish != null) throw invalid();
        }
        calls.addAll(output.getToolCalls());
        if (calls.size() > maxTools) throw new FocusBuddyAgentException(AGENT_LIMIT_REACHED);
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

    ChatResponse result() {
        if (finish == null) throw invalid();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text.toString(), Map.of(), calls),
                ChatGenerationMetadata.builder().finishReason(finish).build())));
    }

    private static FocusBuddyAgentException invalid() {
        return new FocusBuddyAgentException(INVALID_MODEL_OUTPUT);
    }
}
