package com.sharkat.aiagent.focusbuddy.agent;

import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeChatProperties;
import com.alibaba.cloud.ai.autoconfigure.dashscope.DashScopeConnectionProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.CheckResult;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.Disposition;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.OutputGuardPolicy;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.Violation;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutput;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.TaskHistoryEntry;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.redis.GlobalModelRateLimiter;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.EvidenceValidationService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool.Evidence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.OutputGuardPolicy.EVAL_CLEAN_FENCE_PROP;
import static com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.OutputGuardPolicy.EVAL_MAX_REPAIRS_PROP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(SYSTEM_PROPERTIES)
class AgentOutputGuardTest {
    private static final String PLAIN_JSON = """
            {"reply":"Open your notes.","evidence_record_ids":[],"evidence_claims":[]}\
            """;
    private static final String EVIDENCE_JSON = """
            {"reply":"Open your notes.","evidence_record_ids":["81"],"evidence_claims":[
              {"event_id":"81","task_id":"41","reported_started":false}
            ]}\
            """;
    private static final FocusBuddyAgentOutput PLAIN_OUTPUT =
            new FocusBuddyAgentOutput("Open your notes.", List.of(), List.of());
    private static final FocusBuddyAgentOutput CLAIMED_OUTPUT = new FocusBuddyAgentOutput("Open your notes.",
            List.of("81"), List.of(new FocusBuddyAgentOutput.Claim("81", 41, false)));
    private static final AppUser ACTIVE_USER = new AppUser(7, "fixture", UserStatus.ACTIVE);
    private static final TaskHistoryEntry STORED_EVIDENCE = new TaskHistoryEntry(81,
            OffsetDateTime.parse("2026-11-01T03:00:00Z"), "USER_REPORTED_NOT_STARTED", 41, "study", "Read notes",
            TaskStatus.COMPLETED, false, null, null);

    private final ObjectMapper json = new ObjectMapper();
    private final EvidenceValidationService evidenceValidator = mock(EvidenceValidationService.class);
    private final AgentOutputGuard enabledGuard = new AgentOutputGuard(json, new OutputGuardPolicy(true, 1));

    @Test
    void defaultPolicyPassesPlainJsonAndRejectsFences() {
        var defaults = new OutputGuardPolicy(false, 0);
        withEvaluationProperties(null, null, () ->
                assertThat(OutputGuardPolicy.fromSystemPropertiesOrDisabled()).isEqualTo(defaults));
        var guard = new AgentOutputGuard(AgentOutputGuard.strictReader(json), OutputGuardPolicy.disabled());
        assertThat(guard.policy()).isEqualTo(defaults);
        when(evidenceValidator.validate(PLAIN_OUTPUT, List.of())).thenReturn(List.of());

        var rejected = guard.check(fenced(PLAIN_JSON), List.of(), evidenceValidator);
        assertRejected(rejected, Violation.INVALID_JSON, false, true, "JSON_PARSE");
        verifyNoInteractions(evidenceValidator);

        var passed = guard.check(PLAIN_JSON, null, evidenceValidator);
        assertPassed(passed, Disposition.PASSED, false, PLAIN_OUTPUT);
        assertThat(passed.verifiedEvidence()).isEmpty();
        verify(evidenceValidator).validate(PLAIN_OUTPUT, List.of());
    }

    @Test
    void plainJsonPassesWithCleaningEnabled() {
        var result = enabledGuard.check(PLAIN_JSON, List.of(), evidenceValidator);

        assertPassed(result, Disposition.PASSED, false, PLAIN_OUTPUT);
        assertThat(result.verifiedEvidence()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"```json\n%s\n```", "```JSON\n%s\n```", "```\n%s\n```",
            " \t\r\n``` \tjSoN \t\r\n  %s\r\n \t``` \t\r\n "})
    void cleansOneOuterFence(String wrapper) {
        var result = enabledGuard.check(wrapper.formatted(PLAIN_JSON), List.of(), evidenceValidator);

        assertPassed(result, Disposition.CLEANED_PASSED, true, PLAIN_OUTPUT);
        assertThat(result.verifiedEvidence()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"reply\":\"Open notes.\",\"evidence_record_ids\":[]}",
            "{\"reply\":\"Open notes.\",\"evidence_record_ids\":[],\"evidence_claims\":[],\"extra\":true}", "null"})
    void cleanedJsonStillHasToPassDtoValidation(String body) {
        var result = enabledGuard.check(fenced(body), List.of(), evidenceValidator);

        assertRejected(result, Violation.INVALID_SCHEMA, true, true, "DTO_VALIDATION");
        assertThat(result.exceptionType()).isEqualTo("IllegalArgumentException");
        assertThat(result.cause()).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(evidenceValidator);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Intro\n```json\n%1$s\n```", "```json\n%1$s\n```\nMore",
            "```json\n%1$s\n``` More", "```json\n%1$s```", "```json %1$s ```", "```text\n%1$s\n```",
            "```markdown\n%1$s\n```", "````json\n%1$s\n```", "```json\n%1$s\n````",
            "```json\n%1$s\n```\n```json\n%1$s\n```", "```json\n```json\n%1$s\n```\n```",
            "```json\n```", "```json\n \t\n```", "```json\n{\"reply\":\"```\"}\n```"})
    void leavesMalformedOrMultipleFencesForStrictJsonRejection(String wrapper) {
        var result = enabledGuard.check(wrapper.formatted(PLAIN_JSON), List.of(), evidenceValidator);

        assertRejected(result, Violation.INVALID_JSON, false, true, "JSON_PARSE");
        verifyNoInteractions(evidenceValidator);
    }

    @ParameterizedTest
    @ValueSource(strings = {"%s {}", "{\"reply\":\"first\",\"reply\":\"second\",\"evidence_record_ids\":[],\"evidence_claims\":[]}"})
    void strictJsonRulesApplyBeforeAndAfterCleaning(String body) {
        String invalidJson = body.formatted(PLAIN_JSON);
        var plain = enabledGuard.check(invalidJson, List.of(), evidenceValidator);
        var fenced = enabledGuard.check(fenced(invalidJson), List.of(), evidenceValidator);

        assertRejected(plain, Violation.INVALID_JSON, false, true, "JSON_PARSE");
        assertRejected(fenced, Violation.INVALID_JSON, true, true, "JSON_PARSE");
        assertThat(fenced.cause()).isInstanceOf(IOException.class);
        assertThat(fenced.exceptionType()).isEqualTo(fenced.cause().getClass().getSimpleName());
        verifyNoInteractions(evidenceValidator);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\r\n "})
    void rejectsMissingOrBlankTextWithoutParsing(String rawText) {
        var reader = mock(ObjectReader.class);
        var guard = new AgentOutputGuard(reader, enabledGuard.policy());

        var result = guard.check(rawText, List.of(), evidenceValidator);

        assertRejected(result, Violation.INVALID_JSON, false, true, "JSON_PARSE");
        assertThat(result.exceptionType()).isEqualTo("IllegalArgumentException");
        assertThat(result.cause()).isNull();
        verifyNoInteractions(reader, evidenceValidator);
    }

    @Test
    void rejectsNullOrMissingJsonTree() throws IOException {
        var reader = mock(ObjectReader.class);
        var guard = new AgentOutputGuard(reader, enabledGuard.policy());
        when(reader.readTree(PLAIN_JSON)).thenReturn((JsonNode) null, MissingNode.getInstance());

        for (int i = 0; i < 2; i++) {
            var result = guard.check(PLAIN_JSON, List.of(), evidenceValidator);

            assertRejected(result, Violation.INVALID_JSON, false, true, "JSON_PARSE");
            assertThat(result.exceptionType()).isEqualTo("IllegalArgumentException");
            assertThat(result.cause()).isNull();
        }
        verifyNoInteractions(evidenceValidator);
    }

    @Test
    void reportsAnUnnamedReaderExceptionWithTheFallbackType() throws IOException {
        var reader = mock(ObjectReader.class);
        var guard = new AgentOutputGuard(reader, enabledGuard.policy());
        var failure = new IllegalArgumentException() { };
        when(reader.readTree(PLAIN_JSON)).thenThrow(failure);

        var result = guard.check(PLAIN_JSON, List.of(), evidenceValidator);

        assertRejected(result, Violation.INVALID_JSON, false, true, "JSON_PARSE");
        assertThat(result.exceptionType()).isEqualTo("IllegalArgumentException");
        assertThat(result.cause()).isSameAs(failure);
        verifyNoInteractions(evidenceValidator);
    }

    @Test
    void rejectsUnsuppliedEvidenceWithoutRepair() {
        var events = mock(TaskEventRepository.class);
        var validator = storedEvidenceValidator(events, UserStatus.ACTIVE);
        var result = enabledGuard.check(fenced(EVIDENCE_JSON), null, validator);

        assertRejected(result, Violation.INVALID_EVIDENCE, true, false, "EVIDENCE_VALIDATION");
        assertBusinessReason(result, BusinessDataException.Reason.NOT_FOUND);
        verifyNoInteractions(events);
    }

    @Test
    void rejectsForbiddenEvidenceWithoutRepair() {
        var events = mock(TaskEventRepository.class);
        var validator = storedEvidenceValidator(events, UserStatus.DISABLED);
        var result = enabledGuard.check(fenced(EVIDENCE_JSON), List.of(Evidence.from(STORED_EVIDENCE)), validator);

        assertRejected(result, Violation.FORBIDDEN, true, false, "EVIDENCE_VALIDATION");
        assertBusinessReason(result, BusinessDataException.Reason.FORBIDDEN);
        verifyNoInteractions(events);
    }

    @Test
    void rejectsOtherBusinessEvidenceFailuresWithoutRepair() {
        var supplied = List.of(Evidence.from(STORED_EVIDENCE));
        var failure = new BusinessDataException(BusinessDataException.Reason.CONFLICT);
        when(evidenceValidator.validate(CLAIMED_OUTPUT, supplied)).thenThrow(failure);

        var result = enabledGuard.check(fenced(EVIDENCE_JSON), supplied, evidenceValidator);

        assertRejected(result, Violation.INVALID_EVIDENCE, true, false, "EVIDENCE_VALIDATION");
        assertBusinessReason(result, BusinessDataException.Reason.CONFLICT);
        assertThat(result.cause()).isSameAs(failure);
    }

    @Test
    void rejectsUnavailableEvidenceWithoutRepair() {
        var events = mock(TaskEventRepository.class);
        var validator = storedEvidenceValidator(events, UserStatus.ACTIVE);
        var failure = new DataAccessResourceFailureException("storage unavailable");
        when(events.findFeedbackEvidence(7, 81)).thenThrow(failure);

        var result = enabledGuard.check(fenced(EVIDENCE_JSON), List.of(Evidence.from(STORED_EVIDENCE)), validator);

        assertRejected(result, Violation.EVIDENCE_UNAVAILABLE, true, false, "EVIDENCE_VALIDATION");
        assertThat(result.exceptionType()).isEqualTo("DataAccessResourceFailureException");
        assertThat(result.cause()).isSameAs(failure);
    }

    @Test
    void returnsTheVerifiedEvidenceForASingleCleanedFence() {
        var events = mock(TaskEventRepository.class);
        var validator = storedEvidenceValidator(events, UserStatus.ACTIVE);
        when(events.findFeedbackEvidence(7, 81)).thenReturn(Optional.of(STORED_EVIDENCE));
        var supplied = Evidence.from(STORED_EVIDENCE);

        var result = enabledGuard.check(fenced(EVIDENCE_JSON), List.of(supplied), validator);

        assertPassed(result, Disposition.CLEANED_PASSED, true, CLAIMED_OUTPUT);
        assertThat(result.verifiedEvidence()).containsExactly(supplied);
        verify(events).findFeedbackEvidence(7, 81);
    }

    @Test
    void snapshotsTheEvidenceListReturnedByTheValidator() {
        var evidence = Evidence.from(STORED_EVIDENCE);
        var supplied = List.of(Evidence.from(STORED_EVIDENCE));
        var verified = new ArrayList<>(List.of(evidence));
        when(evidenceValidator.validate(CLAIMED_OUTPUT, supplied)).thenReturn(verified);

        var result = enabledGuard.check(EVIDENCE_JSON, supplied, evidenceValidator);
        verified.clear();

        assertThat(result.verifiedEvidence()).containsExactly(evidence);
        assertThat(result.verifiedEvidence().getFirst()).isSameAs(evidence);
        assertThatThrownBy(() -> result.verifiedEvidence().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @CsvSource({"true,,true,0", ",1,false,1", "true,1,true,1", "' true ',' 1 ',true,1",
            "yes,2,false,0", "TRUE,-1,false,0", "false,abc,false,0", "false,0,false,0"})
    void resolvesSystemProperties(String clean, String repairs, boolean expectedClean, int expectedRepairs) {
        withEvaluationProperties(clean, repairs, () -> {
            assertThat(OutputGuardPolicy.fromSystemPropertiesOrDisabled())
                    .isEqualTo(new OutputGuardPolicy(expectedClean, expectedRepairs));
            assertThat(OutputGuardPolicy.disabled()).isEqualTo(new OutputGuardPolicy(false, 0));
        });
    }

    @Test
    void blankOverridesPreserveConfiguredValuesAndInvalidNonBlankOverridesCloseThem() {
        withEvaluationProperties(" \t", " \r\n", () ->
                assertThat(OutputGuardPolicy.resolve(true, 1)).isEqualTo(new OutputGuardPolicy(true, 1)));
        withEvaluationProperties("yes", "abc", () ->
                assertThat(OutputGuardPolicy.resolve(true, 1)).isEqualTo(OutputGuardPolicy.disabled()));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 2})
    void invalidConfiguredRepairsFailEvenWithAValidOverride(int configuredMaxRepairs) {
        assertThatIllegalArgumentException().isThrownBy(() -> new OutputGuardPolicy(false, configuredMaxRepairs))
                .withMessage("maxRepairs must be 0 or 1");
        withEvaluationProperties(null, "1", () ->
                assertThatIllegalArgumentException()
                        .isThrownBy(() -> OutputGuardPolicy.resolve(false, configuredMaxRepairs))
                        .withMessage("maxRepairs must be 0 or 1"));
    }

    @Test
    void springPolicyDefaultsOffAndBindsConfiguredProperties() {
        withEvaluationProperties(null, null, () -> {
            var context = policyContext();
            assertBeanPolicy(context, false, 0);
            assertBeanPolicy(context.withPropertyValues("focusbuddy.agent.output-guard.clean-markdown-fence=true"),
                    true, 0);
            assertBeanPolicy(context.withPropertyValues("focusbuddy.agent.output-guard.max-repairs=1"), false, 1);
        });
    }

    @Test
    void springPolicyReadsJvmOverridesWithoutChangingThem() {
        withEvaluationProperties("false", "1", () -> {
            assertBeanPolicy(policyContext().withPropertyValues(
                    "focusbuddy.agent.output-guard.clean-markdown-fence=true",
                    "focusbuddy.agent.output-guard.max-repairs=0"), false, 1);
            assertThat(System.getProperty(EVAL_CLEAN_FENCE_PROP)).isEqualTo("false");
            assertThat(System.getProperty(EVAL_MAX_REPAIRS_PROP)).isEqualTo("1");
        });
    }

    private static String fenced(String body) {
        return "```json\n" + body + "\n```";
    }

    private static EvidenceValidationService storedEvidenceValidator(TaskEventRepository events, UserStatus status) {
        var users = mock(AppUserRepository.class);
        when(users.findById(7)).thenReturn(Optional.of(new AppUser(7, "fixture", status)));
        return new EvidenceValidationService(() -> ACTIVE_USER, users, events);
    }

    private static void assertPassed(CheckResult result, Disposition disposition, boolean cleaned,
                                     FocusBuddyAgentOutput output) {
        assertThat(result.passed()).isTrue();
        assertThat(result.disposition()).isEqualTo(disposition);
        assertThat(result.violation()).isEqualTo(Violation.NONE);
        assertThat(result.formatCleaned()).isEqualTo(cleaned);
        assertThat(result.repairable()).isFalse();
        assertThat(result.output()).isEqualTo(output);
        assertThat(result.failurePhase()).isNull();
        assertThat(result.exceptionType()).isNull();
        assertThat(result.cause()).isNull();
    }

    private static void assertRejected(CheckResult result, Violation violation, boolean cleaned, boolean repairable,
                                       String phase) {
        assertThat(result.passed()).isFalse();
        assertThat(result.disposition()).isEqualTo(Disposition.REJECTED);
        assertThat(result.violation()).isEqualTo(violation);
        assertThat(result.formatCleaned()).isEqualTo(cleaned);
        assertThat(result.repairable()).isEqualTo(repairable);
        assertThat(result.output()).isNull();
        assertThat(result.verifiedEvidence()).isEmpty();
        assertThat(result.failurePhase()).isEqualTo(phase);
    }

    private static void assertBusinessReason(CheckResult result, BusinessDataException.Reason reason) {
        assertThat(result.exceptionType()).isEqualTo("BusinessDataException");
        assertThat(result.cause()).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

    private ApplicationContextRunner policyContext() {
        return new ApplicationContextRunner().withUserConfiguration(FocusBuddyAgentConfiguration.class)
                .withPropertyValues("spring.profiles.active=focusbuddy-dev")
                .withBean(ObjectMapper.class, () -> json)
                .withBean(GlobalModelRateLimiter.class, () -> mock(GlobalModelRateLimiter.class))
                .withBean(CurrentUserProvider.class, () -> () -> ACTIVE_USER)
                .withBean(EvidenceValidationService.class, () -> evidenceValidator)
                .withBean(UserPreferenceService.class, () -> mock(UserPreferenceService.class))
                .withBean(TaskHistoryService.class, () -> mock(TaskHistoryService.class))
                .withBean(DashScopeChatProperties.class, DashScopeChatProperties::new)
                .withBean(DashScopeConnectionProperties.class, () -> {
                    var connection = new DashScopeConnectionProperties();
                    connection.setApiKey("fixture");
                    return connection;
                })
                .withBean("focusBuddyTools", ToolCallback[].class, () -> List.of("get_task_status", "create_micro_task",
                        "get_user_preferences", "get_recent_task_records").stream().map(name -> {
                            var tool = mock(ToolCallback.class);
                            when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                                    .description("fixture").inputSchema("{}").build());
                            return tool;
                        }).toArray(ToolCallback[]::new));
    }

    private static void assertBeanPolicy(ApplicationContextRunner context, boolean clean, int repairs) {
        context.run(ctx -> {
            assertThat(ctx).hasNotFailed().hasSingleBean(OutputGuardPolicy.class);
            assertThat(ctx.getBean("focusBuddyOutputGuardPolicy", OutputGuardPolicy.class))
                    .isEqualTo(new OutputGuardPolicy(clean, repairs));
        });
    }

    private static void withEvaluationProperties(String clean, String repairs, Runnable assertions) {
        String originalClean = System.getProperty(EVAL_CLEAN_FENCE_PROP);
        String originalRepairs = System.getProperty(EVAL_MAX_REPAIRS_PROP);
        try {
            setOrClear(EVAL_CLEAN_FENCE_PROP, clean);
            setOrClear(EVAL_MAX_REPAIRS_PROP, repairs);
            assertions.run();
        } finally {
            setOrClear(EVAL_CLEAN_FENCE_PROP, originalClean);
            setOrClear(EVAL_MAX_REPAIRS_PROP, originalRepairs);
        }
    }

    private static void setOrClear(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
