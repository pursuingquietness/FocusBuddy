package com.sharkat.aiagent.focusbuddy.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class FocusBuddyAgentOutputTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void parsesBoundedClaimsWithoutLosingBigintPrecisionOrTurningStringsIntoBooleans() throws Exception {
        var output = FocusBuddyAgentOutput.from(json.readTree("""
                {"reply":" 先打开资料。 ","evidence_record_ids":["9007199254740993"],
                 "evidence_claims":[{"event_id":"9007199254740993","task_id":"41","reported_started":false}]}
                """));
        assertThat(output.reply()).isEqualTo("先打开资料。");
        assertThat(output.evidenceRecordIds()).containsExactly("9007199254740993");
        assertThat(output.evidenceClaims()).containsExactly(new FocusBuddyAgentOutput.Claim("9007199254740993", 41, false));
        assertThatThrownBy(() -> output.evidenceRecordIds().add("82")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void emptyEvidenceIsAValidGeneralSuggestion() throws Exception {
        var output = FocusBuddyAgentOutput.from(json.readTree("{\"reply\":\"先打开资料。\",\"evidence_record_ids\":[],\"evidence_claims\":[]}"));
        assertThat(output.evidenceRecordIds()).isEmpty();
        assertThat(output.evidenceClaims()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{}", "{\"reply\":\"text\"}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[],\"evidence_claims\":[],\"user_id\":7}",
            "{\"reply\":\"\",\"evidence_record_ids\":[],\"evidence_claims\":[]}",
            "{\"reply\":1,\"evidence_record_ids\":[],\"evidence_claims\":[]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":null,\"evidence_claims\":[]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[81],\"evidence_claims\":[]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":[]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":[{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":\"false\"}]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":[{\"event_id\":\"82\",\"task_id\":\"41\",\"reported_started\":false}]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":[{\"event_id\":\"81\",\"task_id\":41,\"reported_started\":false}]}",
            "{\"reply\":\"text\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":[{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":false,\"summary\":\"invented\"}]}"})
    void rejectsMalformedOrUnstructuredClaims(String input) throws Exception {
        var body = json.readTree(input);
        assertThatIllegalArgumentException().isThrownBy(() -> FocusBuddyAgentOutput.from(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", " 81", "81.0", "1e2", "9223372036854775808", "81' OR 1=1"})
    void rejectsNonCanonicalOrOutOfRangeIds(String id) {
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyAgentOutput(
                "advice", List.of(id), List.of(new FocusBuddyAgentOutput.Claim(id, 41, false))));
    }

    @Test
    void rejectsDuplicatesOverTenClaimsAndOverlongReply() {
        var claim = new FocusBuddyAgentOutput.Claim("81", 41, false);
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyAgentOutput("advice", List.of("81", "81"), List.of(claim, claim)));
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyAgentOutput("advice", java.util.Collections.nCopies(11, "81"),
                java.util.Collections.nCopies(11, claim)));
        assertThatIllegalArgumentException().isThrownBy(() -> new FocusBuddyAgentOutput("x".repeat(4001), List.of(), List.of()));
    }
}
