package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.dto.UserPreferenceResponse;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicLong;

/** Fresh SQL business facts and a separate, process-local, bounded plain-message window. */
public final class FocusBuddyPromptContext {
    private static final Logger LOG = LoggerFactory.getLogger(FocusBuddyPromptContext.class);
    private final UserPreferenceService preferences;
    private final TaskHistoryService history;
    private final ObjectMapper json;
    private final ChatMemory memory;
    private final int historyLimit;
    private final int maxConversations;
    private final Map<String, WindowState> windows = new LinkedHashMap<>(16, 0.75f, true);
    private final AtomicLong generations = new AtomicLong();

    public FocusBuddyPromptContext(UserPreferenceService preferences, TaskHistoryService history, ObjectMapper json,
                                  int maxMessages, int historyLimit, int maxConversations) {
        if (maxMessages < 2 || maxMessages > 12 || maxMessages % 2 != 0 || historyLimit < 1 || historyLimit > 5
                || maxConversations < 1 || maxConversations > 256) throw new IllegalArgumentException("Invalid context limits");
        this.preferences = preferences;
        this.history = history;
        this.json = json;
        this.historyLimit = historyLimit;
        this.maxConversations = maxConversations;
        memory = MessageWindowChatMemory.builder().chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(maxMessages).build();
    }

    /** trustedUserId is supplied only by the agent's CurrentUserProvider, never by request JSON. */
    public Prepared prepare(long trustedUserId, FocusBuddyChatRequest request) {
        if (trustedUserId <= 0) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        UUID conversation = request.conversationId() == null ? UUID.randomUUID() : request.conversationId();
        String key = trustedUserId + ":" + conversation;
        if (request.context() != null) key += ":help:" + request.context();
        // Allocate before SQL reads: a slow older read must not roll back a newer prepared window.
        long generation = generations.incrementAndGet();
        var saved = load(preferences::listPreferences, "preferences");
        var visiblePreferences = saved.values().stream()
                .filter(pref -> "reply_style".equals(pref.prefKey()) && "USER".equals(pref.source())
                        && Set.of("简短", "详细").contains(pref.prefValue()))
                .limit(1).map(UserPreferenceResponse::from).toList();
        var records = new ArrayList<RecentTaskRecordsTool.Evidence>();
        String historyStatus = "NOT_REQUESTED";
        if (request.category() != null) {
            var recent = load(() -> history.findRecent(request.category(), historyLimit), "history");
            historyStatus = recent.status();
            recent.values().stream().limit(historyLimit).map(RecentTaskRecordsTool.Evidence::from).forEach(records::add);
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("preferences_status", saved.status());
        facts.put("preferences", visiblePreferences);
        facts.put("history_status", historyStatus);
        facts.put("category", request.category());
        facts.put("records", records);
        facts.put("use_generic_start", records.isEmpty());
        String data = encode(facts);
        // Drop whole evidence records, never truncate an ID, title or factual field.
        while (data.length() > 8192 && !records.isEmpty()) {
            records.removeLast();
            facts.put("use_generic_start", records.isEmpty());
            data = encode(facts);
        }
        String fingerprint = fingerprint(data);
        var messages = new ArrayList<>(recentMessages(key, fingerprint, generation));
        messages.add(new UserMessage("FOCUSBUDDY_CONTEXT_DATA\n" + data));
        messages.add(new UserMessage(request.message()));
        return new Prepared(conversation, key, fingerprint, generation, List.copyOf(messages), List.copyOf(records));
    }

    private synchronized List<Message> recentMessages(String key, String fingerprint, long generation) {
        var current = windows.get(key);
        if (current != null && current.generation() > generation) return List.of();
        if (current == null || !fingerprint.equals(current.fingerprint())) memory.clear(key);
        windows.put(key, new WindowState(fingerprint, generation));
        while (windows.size() > maxConversations) {
            String oldest = windows.keySet().iterator().next();
            windows.remove(oldest);
            memory.clear(oldest);
        }
        var recent = new ArrayList<>(memory.get(key));
        int characters = recent.stream().mapToInt(message -> message.getText().length()).sum();
        while (characters > 12000 && recent.size() >= 2) {
            characters -= recent.removeFirst().getText().length();
            characters -= recent.removeFirst().getText().length();
        }
        return recent;
    }

    /** Only completed plain exchanges are retained; no system prompt, business facts or tool traces. */
    public synchronized void remember(Prepared prepared, String message, String reply) {
        var current = windows.get(prepared.memoryKey());
        if (current != null && current.generation() == prepared.generation()
                && prepared.fingerprint().equals(current.fingerprint())) {
            memory.add(prepared.memoryKey(), List.of(new UserMessage(message), new AssistantMessage(reply)));
        }
    }

    private <T> Loaded<T> load(Supplier<List<T>> read, String label) {
        try {
            return new Loaded<>("OK", read.get());
        } catch (BusinessDataException failure) {
            if (failure.reason() == BusinessDataException.Reason.FORBIDDEN) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            throw failure;
        } catch (DataAccessException failure) {
            LOG.warn("FocusBuddy context {} unavailable ({})", label, failure.getClass().getSimpleName());
            return new Loaded<>("UNAVAILABLE", List.of());
        }
    }

    private String encode(Map<String, Object> facts) {
        try { return json.writeValueAsString(facts); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Context serialization failed"); }
    }

    private static String fingerprint(String data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    private record Loaded<T>(String status, List<T> values) { }
    private record WindowState(String fingerprint, long generation) { }
    public record Prepared(UUID conversationId, String memoryKey, String fingerprint, long generation, List<Message> messages,
                           List<RecentTaskRecordsTool.Evidence> evidenceRecords) { }
}
