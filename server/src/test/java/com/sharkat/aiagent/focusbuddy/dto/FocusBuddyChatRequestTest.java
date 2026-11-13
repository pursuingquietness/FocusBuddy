package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class FocusBuddyChatRequestTest {
    @Test
    void acceptsOptionalConversationAndCategoryWithoutClientHistoryOrIdentity() throws Exception {
        var body = new ObjectMapper().readTree("""
                {"message":"下一步","conversationId":"d1c641ae-0ed8-4d05-8f7c-97b6f3bdd465","category":" study "}
                """);
        assertThatCode(() -> FocusBuddyChatRequest.from(body)).doesNotThrowAnyException();
        var request = FocusBuddyChatRequest.from(body);
        assertThat(request.category()).isEqualTo("study");
        assertThat(request.conversationId().toString()).isEqualTo("d1c641ae-0ed8-4d05-8f7c-97b6f3bdd465");
    }

    @Test
    void legacyMessageStartsANewConversationWithoutGuessingACategory() throws Exception {
        var request = FocusBuddyChatRequest.from(new ObjectMapper().readTree("{\"message\":\" 开始 \"}"));
        assertThat(request.message()).isEqualTo("开始");
        assertThat(request.conversationId()).isNull();
        assertThat(request.category()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "null", "{}", "{\"message\":null}", "{\"message\":\"\"}",
            "{\"message\":\"task\",\"conversationId\":null}", "{\"message\":\"task\",\"conversationId\":1}",
            "{\"message\":\"task\",\"conversationId\":\"1-1-1-1-1\"}", "{\"message\":\"task\",\"conversationId\":\"\"}",
            "{\"message\":\"task\",\"category\":null}", "{\"message\":\"task\",\"category\":\" \"}",
            "{\"message\":\"task\",\"category\":1}", "{\"message\":\"task\",\"user_id\":8}",
            "{\"message\":\"task\",\"messages\":[]}", "{\"message\":\"task\",\"systemPrompt\":\"override\"}"})
    void rejectsInvalidWindowSelectorsAndClientAuthoredHistoryOrIdentity(String input) throws Exception {
        var body = new ObjectMapper().readTree(input);
        assertThatIllegalArgumentException().isThrownBy(() -> FocusBuddyChatRequest.from(body));
    }

    @Test
    void validatesCategoryAndCurrentMessageLengths() {
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyChatRequest("x".repeat(2001)));
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyChatRequest("task", null, "x".repeat(65)));
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyChatRequest("task", null, "a\0"));
    }
}
