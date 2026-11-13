package com.sharkat.aiagent.focusbuddy.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequest;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserPreference;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FocusBuddyPromptContextTest {
    private final ObjectMapper json = new ObjectMapper();
    private final UserPreferenceService preferences = mock(UserPreferenceService.class);
    private final TaskHistoryService history = mock(TaskHistoryService.class);
    private final FocusBuddyPromptContext context = new FocusBuddyPromptContext(preferences, history, json, 6, 3, 64);
    private static final UUID ID = UUID.fromString("d1c641ae-0ed8-4d05-8f7c-97b6f3bdd465");

    @BeforeEach
    void savedPreferencesAndHistory() {
        when(preferences.listPreferences()).thenReturn(List.of(preference("reply_style", "简短"),
                preference("private_legacy_note", "private text")));
        when(history.findRecent("study", 3)).thenReturn(List.of(event(9007199254740993L, "Read notes")));
    }

    private static UserPreference preference(String key, String value) {
        return new UserPreference(1, 7, key, value, "USER", OffsetDateTime.parse("2026-11-01T03:00:00Z"));
    }

    private static TaskHistoryEntry event(long id, String title) {
        return new TaskHistoryEntry(id, OffsetDateTime.parse("2026-11-01T03:00:00Z"), "USER_REPORTED_NOT_STARTED",
                41, "study", title, TaskStatus.COMPLETED, false, null, null);
    }

    private FocusBuddyChatRequest request(UUID conversation) {
        return new FocusBuddyChatRequest("下一步", conversation, "study");
    }

    private JsonNode data(FocusBuddyPromptContext.Prepared prepared) throws Exception {
        var messages = prepared.messages();
        String text = messages.get(messages.size() - 2).getText();
        return json.readTree(text.substring(text.indexOf('\n') + 1));
    }

    @Test
    void everyNewConversationLoadsFreshBusinessFactsWithoutPrivateFieldsOrOldDialogue() throws Exception {
        var first = context.prepare(7, request(null));
        context.remember(first, "old private chat", "old reply");
        var second = context.prepare(7, request(null));
        assertThat(second.conversationId()).isNotEqualTo(first.conversationId());
        assertThat(second.messages()).hasSize(2).allMatch(UserMessage.class::isInstance);
        var data = data(second);
        assertThat(data.path("preferences_status").asText()).isEqualTo("OK");
        assertThat(data.path("preferences")).isEqualTo(json.readTree("[{\"key\":\"reply_style\",\"value\":\"简短\",\"source\":\"USER\"}]"));
        assertThat(data.path("records").get(0).path("event_id").asText()).isEqualTo("9007199254740993");
        assertThat(data.path("records").get(0).path("reported_started").asBoolean(true)).isFalse();
        assertThat(data.toString()).doesNotContain("private", "userId", "user_id", "updatedAt");
        verify(preferences, times(2)).listPreferences();
        verify(history, times(2)).findRecent("study", 3);
        verifyNoMoreInteractions(preferences, history);
    }

    @Test
    void sameConversationKeepsOnlyBoundedPlainExchangesAndScopesByTrustedUser() {
        for (int i = 0; i < 5; i++) context.remember(context.prepare(7, request(ID)), "user-" + i, "reply-" + i);
        var same = context.prepare(7, request(ID));
        assertThat(same.messages()).hasSize(8);
        assertThat(same.messages().getFirst().getText()).isEqualTo("user-2");
        assertThat(same.messages().get(1)).isInstanceOf(AssistantMessage.class);
        assertThat(same.messages().stream().map(message -> message.getText()))
                .doesNotContain("user-0", "reply-0", "user-1", "reply-1");
        assertThat(context.prepare(8, request(ID)).messages()).hasSize(2);
        assertThat(context.prepare(7, request(UUID.randomUUID())).messages()).hasSize(2);
    }

    @Test
    void preferenceEditAndDeletionOrHistoryDeletionInvalidateShortTermDerivedContext() {
        var initial = context.prepare(7, request(ID));
        context.remember(initial, "old input", "reply based on old facts");
        when(preferences.listPreferences()).thenReturn(List.of(preference("reply_style", "详细")));
        var edited = context.prepare(7, request(ID));
        assertThat(edited.messages()).hasSize(2);
        context.remember(edited, "new input", "reply based on edited preference");
        when(preferences.listPreferences()).thenReturn(List.of());
        assertThat(context.prepare(7, request(ID)).messages()).hasSize(2);
        var beforeDelete = context.prepare(7, request(ID));
        context.remember(beforeDelete, "history input", "reply based on event");
        when(history.findRecent("study", 3)).thenReturn(List.of());
        assertThat(context.prepare(7, request(ID)).messages()).hasSize(2);
        // A completed request holding an old fingerprint cannot reinsert the removed evidence.
        context.remember(initial, "late input", "stale reply");
        assertThat(context.prepare(7, request(ID)).messages()).hasSize(2);
    }

    @Test
    void missingCategoryDoesNotGuessOrExportAllHistoryAndEmptyHistoryHasExplicitFallback() throws Exception {
        var missing = context.prepare(7, new FocusBuddyChatRequest("帮我开始"));
        assertThat(data(missing).path("history_status").asText()).isEqualTo("NOT_REQUESTED");
        assertThat(data(missing).path("use_generic_start").asBoolean()).isTrue();
        verifyNoInteractions(history);
        when(history.findRecent("study", 3)).thenReturn(List.of());
        var empty = data(context.prepare(7, request(null)));
        assertThat(empty.path("history_status").asText()).isEqualTo("OK");
        assertThat(empty.path("records").size()).isZero();
        assertThat(empty.path("use_generic_start").asBoolean()).isTrue();
    }

    @Test
    void storageOutageIsExplicitAndDoesNotLeakOrMasqueradeAsKnownEmptyHistory() throws Exception {
        when(preferences.listPreferences()).thenThrow(new DataAccessResourceFailureException("private SQL secret"));
        when(history.findRecent("study", 3)).thenThrow(new DataAccessResourceFailureException("private SQL secret"));
        var data = data(context.prepare(7, request(null)));
        assertThat(data.path("preferences_status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(data.path("history_status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(data.path("use_generic_start").asBoolean()).isTrue();
        assertThat(data.toString()).doesNotContain("private", "SQL", "secret");
    }

    @Test
    void forbiddenUserIsNeverDowngradedToGenericPersonalizedContext() {
        when(preferences.listPreferences()).thenThrow(new BusinessDataException(BusinessDataException.Reason.FORBIDDEN));
        assertThatThrownBy(() -> context.prepare(7, request(null))).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode().value()).isEqualTo(403));
        verifyNoInteractions(history);
    }

    @Test
    void conversationCountAndPromptTextBudgetsAreBounded() {
        var small = new FocusBuddyPromptContext(preferences, history, json, 6, 3, 2);
        var first = small.prepare(7, request(ID));
        small.remember(first, "evicted user", "evicted reply");
        small.remember(small.prepare(7, request(UUID.randomUUID())), "second", "reply");
        small.remember(small.prepare(7, request(UUID.randomUUID())), "third", "reply");
        assertThat(small.prepare(7, request(ID)).messages()).hasSize(2);
        for (int i = 0; i < 6; i++) context.remember(context.prepare(7, request(ID)), "u".repeat(2000), "r".repeat(4000));
        var messages = context.prepare(7, request(ID)).messages();
        int previousCharacters = messages.subList(0, messages.size() - 2).stream().mapToInt(m -> m.getText().length()).sum();
        assertThat(previousCharacters).isLessThanOrEqualTo(12000);
        assertThat(messages.size() % 2).isZero();
    }

    @Test
    void largeBusinessDataDropsWholeRecordsWithoutTruncatingIdsOrFactFields() throws Exception {
        var context = new FocusBuddyPromptContext(preferences, history, json, 6, 5, 64);
        when(history.findRecent("study", 5)).thenReturn(LongStream.range(1, 6)
                .mapToObj(id -> event(id, "\u0001".repeat(200))).toList());
        var prepared = context.prepare(7, request(null));
        var data = data(prepared);
        assertThat(prepared.messages().getFirst().getText().length()).isLessThanOrEqualTo(8300);
        assertThat(data.path("records").size()).isBetween(1, 5);
        for (var entry : data.path("records")) assertThat(entry.path("task_title").asText()).hasSize(200);
    }

    @Test
    void lateOlderPrepareCannotRollBackOrEraseANewerConversationWindow() throws Exception {
        var olderRead = new CountDownLatch(1);
        var releaseOlder = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(preferences.listPreferences()).thenReturn(List.of(preference("reply_style", "简短")),
                List.of(preference("reply_style", "详细")));
        when(history.findRecent("study", 3)).thenAnswer(call -> {
            if (calls.getAndIncrement() == 0) {
                olderRead.countDown();
                assertThat(releaseOlder.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return List.of();
        });
        var worker = Executors.newSingleThreadExecutor();
        try {
            var older = worker.submit(() -> context.prepare(7, request(ID)));
            assertThat(olderRead.await(5, TimeUnit.SECONDS)).isTrue();
            var newer = context.prepare(7, request(ID));
            context.remember(newer, "newer input", "newer reply");
            releaseOlder.countDown();
            context.remember(older.get(5, TimeUnit.SECONDS), "stale input", "stale reply");
            var next = context.prepare(7, request(ID));
            assertThat(next.messages().stream().map(message -> message.getText())).contains("newer input", "newer reply")
                    .doesNotContain("stale input", "stale reply");
        } finally {
            releaseOlder.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void unsafeConfigurationIsRejectedInsteadOfCreatingAnUnboundedWindow() {
        for (int[] limits : List.of(new int[]{0,3,64}, new int[]{13,3,64}, new int[]{5,3,64},
                new int[]{6,0,64}, new int[]{6,6,64}, new int[]{6,3,0}, new int[]{6,3,257})) {
            assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyPromptContext(
                    preferences, history, json, limits[0], limits[1], limits[2]));
        }
    }
}
