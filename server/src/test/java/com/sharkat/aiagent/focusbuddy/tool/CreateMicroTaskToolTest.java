package com.sharkat.aiagent.focusbuddy.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.dto.CreationEventPayload;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CreateMicroTaskToolTest {
    private static final String CONTEXT_KEY = "focusbuddy.confirmedTaskCreation";
    private static final UUID KEY = UUID.fromString("c9519c17-a128-4db2-9896-1b31c532eb5b");
    private static final String INPUT = "{\"title\":\" Prepare meeting \",\"steps\":[\" Read notes \",\"Write slides\"],\"stepEstimatedMinutes\":[2,5]}";
    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-11-01T03:00:00Z");
    private final ObjectMapper json = new ObjectMapper();
    private final CurrentUserProvider identity = mock(CurrentUserProvider.class);
    private final AppUserRepository users = mock(AppUserRepository.class);
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final FocusSessionRepository sessions = mock(FocusSessionRepository.class);
    private final TaskEventRepository events = mock(TaskEventRepository.class);
    private final AgentTaskConfirmationRepository confirmations = mock(AgentTaskConfirmationRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private ApplicationContextRunner enabled() {
        when(identity.currentUser()).thenReturn(new AppUser(7, "private user", UserStatus.ACTIVE));
        when(users.findActiveByIdForNoKeyUpdate(7)).thenReturn(Optional.of(new AppUser(7, "private user", UserStatus.ACTIVE)));
        when(confirmations.lockSource(eq(7L), any())).thenReturn(Optional.of(
                new AgentTaskConfirmationRepository.Slot(UUID.randomUUID(), 1, 1, true)));
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        return new ApplicationContextRunner()
                .withInitializer(ctx -> new ClassPathBeanDefinitionScanner((BeanDefinitionRegistry) ctx)
                        .scan("com.sharkat.aiagent.focusbuddy.tool"))
                .withPropertyValues("spring.profiles.active=focusbuddy-dev")
                .withBean(CurrentUserProvider.class, () -> identity)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(TaskHistoryService.class, () -> mock(TaskHistoryService.class))
                .withBean(UserPreferenceService.class, () -> mock(UserPreferenceService.class))
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(FocusSessionService.class, () -> mock(FocusSessionService.class))
                .withBean(BusinessDataService.class, () -> new BusinessDataService(identity, users, tasks,
                        sessions, events, transactions, confirmations));
    }

    private ToolCallback callback(org.springframework.context.ApplicationContext context) {
        assertThat(context).isNotNull();
        var callbacks = context.getBean("focusBuddyTools", ToolCallback[].class);
        assertThat(callbacks).extracting(tool -> tool.getToolDefinition().name())
                .containsExactlyInAnyOrder("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
        return Arrays.stream(callbacks).filter(tool -> tool.getToolDefinition().name().equals("create_micro_task"))
                .findFirst().orElseThrow();
    }

    private JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (Exception failure) {
            throw new AssertionError("A tool result must be a JSON object", failure);
        }
    }

    private CreateTaskCommand command() {
        return new CreateTaskCommand(KEY, "Prepare meeting", null, List.of("Read notes", "Write slides"),
                null, null, List.of(2, 5));
    }

    private TaskCreationConfirmation confirmed(CreateTaskCommand command) {
        return TaskCreationConfirmation.afterExplicitUserConfirmation(identity, command);
    }

    private ToolContext context(Object proof) {
        return new ToolContext(Map.of(CONTEXT_KEY, proof));
    }

    private ToolContext trustedContext(org.springframework.context.ApplicationContext context, CreateTaskCommand command) {
        return new ToolContext(Map.of(CONTEXT_KEY, confirmed(command),
                CreateMicroTaskTool.ConfirmedWriter.CONTEXT_KEY, (CreateMicroTaskTool.ConfirmedWriter) proof -> {
                    var outcome = context.getBean(BusinessDataService.class).confirmCandidate(proof.commandFor(7));
                    return json.convertValue(outcome.toolResult().path("result"), CreateMicroTaskTool.Result.class);
                }));
    }

    private Task original(CreateTaskCommand command) {
        return new Task(41, 7, command.requestId(), command.fingerprint(), command.title(), command.category(),
                TaskStatus.TODO, null, 0, TIME, TIME, null, command.estimatedMinutes());
    }

    private void successfulInsert() {
        when(tasks.insertIfAbsent(eq(7L), any(), anyString())).thenAnswer(call -> Optional.of(original(call.getArgument(1))));
        when(tasks.insertStep(eq(7L), eq(41L), anyInt(), anyString(), isNull(), any())).thenAnswer(call -> {
            int order = call.getArgument(2);
            return new TaskStep(10 + order, 41, 7, order, call.getArgument(3), StepStatus.TODO, null, TIME, TIME,
                    null, call.getArgument(5));
        });
    }

    @Test
    void schemaNeverExposesIdentityConfirmationOrIdempotencyAuthorityToTheModel() {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var schema = read(tool.getToolDefinition().inputSchema());
            assertThat(schema.path("properties").properties()).extracting(Map.Entry::getKey)
                    .containsExactlyInAnyOrder("title", "category", "steps", "stepEstimatedMinutes", "paths");
            assertThat(schema.path("required")).containsExactlyInAnyOrder(json.getNodeFactory().textNode("title"),
                    json.getNodeFactory().textNode("steps"), json.getNodeFactory().textNode("stepEstimatedMinutes"));
            assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
            var pathSchema = schema.path("properties").path("paths").path("items");
            assertThat(pathSchema.path("properties").properties()).extracting(Map.Entry::getKey)
                    .containsExactlyInAnyOrder("label", "approach", "title", "category", "steps", "stepEstimatedMinutes");
            assertThat(pathSchema.path("required")).containsExactlyInAnyOrder(json.getNodeFactory().textNode("label"),
                    json.getNodeFactory().textNode("approach"), json.getNodeFactory().textNode("steps"),
                    json.getNodeFactory().textNode("stepEstimatedMinutes"));
            assertThat(pathSchema.path("additionalProperties").asBoolean(true)).isFalse();
            assertThat(tool.getToolMetadata().returnDirect()).isFalse();
        });
    }

    @Test
    void absentConfirmationReturnsANormalizedPendingActionWithoutCallingTheWriteService() {
        enabled().run(ctx -> {
            var result = read(callback(ctx).call(INPUT));
            assertThat(result.path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(result.path("task").isNull()).isTrue();
            var action = result.path("pendingAction");
            assertThat(action.path("type").asText()).isEqualTo("CREATE_MICRO_TASK");
            assertThat(UUID.fromString(action.path("requestId").asText())).isNotNull();
            assertThat(action.path("candidate").path("title").asText()).isEqualTo("Prepare meeting");
            assertThat(action.path("candidate").path("category").asText()).isEqualTo("general");
            assertThat(action.path("candidate").path("steps").get(0).asText()).isEqualTo("Read notes");
            assertThat(action.has("paths")).isFalse();
            assertThat(result.toString()).doesNotContain("private user", "userId", "fingerprint");
        });
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @Test
    void returnsNormalizedPathOptionsAlongsideTheExplicitDefaultCandidate() {
        enabled().run(ctx -> {
            var result = read(callback(ctx).call("""
                    {"title":" Prepare meeting ","category":" work ","steps":["List topics","Draft an agenda"],"stepEstimatedMinutes":[2,5],"paths":[
                      {"label":" Agenda first ","approach":" Outline the discussion. ","steps":[" List topics ","Draft an agenda"],"stepEstimatedMinutes":[2,5]},
                      {"label":"Slide rehearsal","approach":"Rehearse with a short deck.","title":" Rehearse meeting ",
                       "category":" presentation ","steps":["Build slides","Practice aloud"],"stepEstimatedMinutes":[10,15]},
                      {"label":"Ask participants","approach":"Collect attendee priorities.","title":null,"category":null,
                       "steps":["Send a question","Summarize replies"],"stepEstimatedMinutes":[3,5]}
                    ]}
                    """));
            assertThat(result.path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            var action = result.path("pendingAction");
            assertThat(action.path("paths")).isEqualTo(read("""
                    [
                      {"label":"Agenda first","approach":"Outline the discussion.","title":"Prepare meeting",
                       "category":"work","steps":["List topics","Draft an agenda"],"stepEstimatedMinutes":[2,5]},
                      {"label":"Slide rehearsal","approach":"Rehearse with a short deck.","title":"Rehearse meeting",
                       "category":"presentation","steps":["Build slides","Practice aloud"],"stepEstimatedMinutes":[10,15]},
                      {"label":"Ask participants","approach":"Collect attendee priorities.","title":"Prepare meeting",
                       "category":"work","steps":["Send a question","Summarize replies"],"stepEstimatedMinutes":[3,5]}
                    ]
                    """));
            assertThat(action.path("candidate").path("title").asText()).isEqualTo("Prepare meeting");
            assertThat(action.path("candidate").path("category").asText()).isEqualTo("work");
            assertThat(action.path("candidate").path("steps")).isEqualTo(read("[\"List topics\",\"Draft an agenda\"]"));
            assertThat(action.path("candidate").path("stepEstimatedMinutes")).isEqualTo(read("[2,5]"));
        });
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"steps\":null"})
    void defaultsMissingOrNullRootStepsToTheFirstPath(String rootSteps) {
        enabled().run(ctx -> {
            var result = read(callback(ctx).call("""
                    {"title":" Prepare meeting "%s,"paths":[
                      {"label":"Slides","approach":"Present a draft.","title":"Prepare slides",
                       "category":" work ","steps":[" Read notes ","Write slides"],"stepEstimatedMinutes":[2,5]}
                    ]}
                    """.formatted(rootSteps)));
            assertThat(result.path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            var action = result.path("pendingAction");
            var candidate = action.path("candidate");
            assertThat(candidate.path("title").asText()).isEqualTo("Prepare meeting");
            assertThat(candidate.path("category").asText()).isEqualTo("work");
            assertThat(candidate.path("steps")).isEqualTo(read("[\"Read notes\",\"Write slides\"]"))
                    .isEqualTo(action.path("paths").get(0).path("steps"));
            assertThat(candidate.path("stepEstimatedMinutes")).isEqualTo(read("[2,5]"));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]", "[{},{},{},{}]", "{}", "[null]",
            """
            [{"label":"Slides","approach":"Prepare a deck.","steps":["Open","Draft"]},
             {"label":" slides ","approach":"Make notes.","steps":["Read","Summarize"]}]
            """,
            "[{\"label\":\"Slides\",\"approach\":\"  \",\"steps\":[\"Open\",\"Draft\"]}]",
            "[{\"label\":\"Slides\",\"approach\":\"Make slides.\",\"steps\":[\"Open\"]}]",
            "[{\"label\":\"Slides\",\"approach\":\"Make slides.\",\"steps\":[\"Open\",2]}]",
            "[{\"label\":\"Slides\",\"approach\":\"Make slides.\",\"steps\":[\"Open\",\"  \"]}]",
            "[{\"label\":\"Slides\",\"approach\":\"Make slides.\",\"steps\":[\"Open\",\"Draft\"],\"confirmed\":true}]"
    })
    void rejectsInvalidPathOptions(String paths) {
        enabled().run(ctx -> assertThat(read(callback(ctx).call("""
                {"title":"Prepare meeting","steps":["Read notes","Write slides"],"paths":%s}
                """.formatted(paths))).path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[\"Read notes\",false]", "[\"Read notes\",\" \"]"})
    void rejectsInvalidExplicitRootStepsEvenWithAValidPath(String steps) {
        enabled().run(ctx -> assertThat(read(callback(ctx).call("""
                {"title":"Prepare meeting","steps":%s,"paths":[
                  {"label":"Slides","approach":"Prepare a deck.","steps":["Read notes","Write slides"]}
                ]}
                """.formatted(steps))).path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "forged-token", "map"})
    void untrustedConfirmationShapesCannotAuthorizeWrites(String forged) {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            Object value = forged.equals("map") ? Map.of("userId", 7, "confirmed", true) : forged;
            var result = read(tool.call(INPUT, context(value)));
            assertThat(result.path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
        });
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"title\":\"Task\",\"steps\":[\"One\"]}",
            "{\"title\":\"Task\",\"steps\":[\"1\",\"2\",\"3\",\"4\",\"5\",\"6\"]}",
            "{\"title\":\" \",\"steps\":[\"One\",\"Two\"]}",
            "{\"title\":123,\"steps\":[\"One\",\"Two\"]}",
            "{\"title\":\"Task\",\"steps\":[123,\"Two\"]}",
            "{\"title\":\"Task\",\"steps\":[\"One\",null]}",
            "{\"title\":\"Task\",\"steps\":[\"One\",\"Two\"],\"confirmed\":true}",
            "{\"title\":\"Task\",\"steps\":[\"One\",\"Two\"],\"user_id\":7}",
            "{\"title\":\"Task\",\"steps\":[\"One\",\"Two\"],\"confirmationToken\":\"fake\"}",
            "{\"title\":\"Task\",\"steps\":[\"One\",\"Two\"],\"deadlineAt\":null}",
            "{\"title\":\"Task\",\"steps\":[\"One\",\"Two\"],\"stepDeadlines\":[null,null]}",
            "{\"title\":\"Task\",\"title\":\"Other\",\"steps\":[\"One\",\"Two\"]}",
            "{\"title\":\"Task\",\"steps\":[\"One\",\"Two\"]} {}", "null", "not-json"})
    void invalidOrForgedArgumentsAreRejectedBeforeAnyStorageAccess(String input) {
        enabled().run(ctx -> assertThat(read(callback(ctx).call(input)).path("code").asText()).isEqualTo("INVALID_ARGUMENT"));
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @Test
    void fiveStepsAreAllowedAndAiQualityChecksDoNotBlockManualConfirmedEdits() {
        successfulInsert();
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var five = json.writeValueAsString(Map.of("title", "整理书桌并清理杂物",
                    "steps", List.of("扔掉桌面垃圾", "清洗水杯餐具", "书本叠放整齐", "文具放进笔筒", "擦拭桌面灰尘"),
                    "stepEstimatedMinutes", List.of(2, 3, 5, 2, 3)));
            assertThat(read(tool.call(five)).path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            for (var invalid : List.of(
                    Map.of("title", "超".repeat(25), "steps", List.of("打开文档", "写第一句"), "stepEstimatedMinutes", List.of(2, 3)),
                    Map.of("title", "任务标题", "steps", List.of("步".repeat(27), "写第二句"), "stepEstimatedMinutes", List.of(2, 3)),
                    Map.of("title", "任务标题", "steps", List.of("用 2 分钟打开文档", "写第二句"), "stepEstimatedMinutes", List.of(2, 3)),
                    Map.of("title", "任务标题", "steps", List.of("打开文档", "打开文档"), "stepEstimatedMinutes", List.of(2, 3)),
                    Map.of("title", "任务标题", "steps", List.of("打开文档", "写第二句")),
                    Map.of("title", "任务标题", "steps", List.of("打开文档", "写第二句"), "stepEstimatedMinutes", List.of(0, 3)),
                    Map.of("title", "Task", "category", "x".repeat(65), "steps", List.of("One", "Two"), "stepEstimatedMinutes", List.of(2, 3)))) {
                assertThat(read(tool.call(json.writeValueAsString(invalid))).path("code").asText()).isEqualTo("INVALID_ARGUMENT");
            }

            // Confirmed manual edits (up to 200/500 chars) are not blocked by AI brevity rules
            var manualEdited = new CreateTaskCommand(KEY, "手".repeat(200), null,
                    List.of("步".repeat(500), "Two"), null, null, List.of(2, 5));
            var manualJson = json.writeValueAsString(Map.of("title", manualEdited.title(),
                    "steps", manualEdited.steps(), "stepEstimatedMinutes", manualEdited.stepEstimatedMinutes()));
            var saved = read(tool.call(manualJson, trustedContext(ctx, manualEdited)));
            assertThat(saved.path("code").asText()).isEqualTo("SAVED");
        });
    }

    @Test
    void matchingBackendConfirmationUsesTheOriginalCommandAndCreationService() {
        successfulInsert();
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var result = read(tool.call(INPUT, trustedContext(ctx, command())));
            assertThat(result.path("code").asText()).isEqualTo("SAVED");
            assertThat(result.path("pendingAction").isNull()).isTrue();
            assertThat(result.path("task").path("id").asLong()).isEqualTo(41);
            assertThat(result.path("task").path("status").asText()).isEqualTo("TODO");
            assertThat(result.path("task").path("stepCount").asInt()).isEqualTo(2);
            assertThat(result.toString()).doesNotContain(KEY.toString(), "userId", "fingerprint", "Prepare meeting");
        });
        verify(tasks).insertIfAbsent(7, command(), command().fingerprint());
        verify(events).insertTaskCreated(eq(7L), eq(new CreationEventPayload.TaskCreated(1, "TODO", "USER_CONFIRMATION", 41, List.of(11L, 12L))));
        verifyNoInteractions(sessions);
    }

    @Test
    void onlyTheDefaultCandidateCanMatchBackendConfirmationWithPathsPresent() {
        var alternative = new CreateTaskCommand(KEY, "Prepare meeting", null, List.of("List topics", "Draft an agenda"),
                null, null, List.of(2, 5));
        successfulInsert();
        enabled().run(ctx -> {
            var tool = callback(ctx);
            String input = """
                    {"title":"Prepare meeting","steps":["Read notes","Write slides"],"stepEstimatedMinutes":[2,5],"paths":[
                      {"label":"Agenda","approach":"Outline the discussion.","steps":["List topics","Draft an agenda"],"stepEstimatedMinutes":[2,5]},
                      {"label":"Slides","approach":"Present a draft.","steps":["Read notes","Write slides"],"stepEstimatedMinutes":[2,5]}
                    ]}
                    """;
            var pending = read(tool.call(input, trustedContext(ctx, alternative)));
            assertThat(pending.path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(pending.path("pendingAction").path("paths")).hasSize(2);
            verifyNoInteractions(users, tasks, sessions, events, transactions);

            var saved = read(tool.call(input, trustedContext(ctx, command())));
            assertThat(saved.path("code").asText()).isEqualTo("SAVED");
            assertThat(saved.path("pendingAction").isNull()).isTrue();
        });
        verify(tasks).insertIfAbsent(7, command(), command().fingerprint());
        verify(tasks, never()).insertIfAbsent(7, alternative, alternative.fingerprint());
    }

    @Test
    void proofWithoutTheExecutionWriterCannotSave() {
        enabled().run(ctx -> assertThat(read(callback(ctx).call(INPUT, context(confirmed(command())))).path("code").asText())
                .isEqualTo("FORBIDDEN"));
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"title\":\"Other\",\"steps\":[\"Read notes\",\"Write slides\"]}",
            "{\"title\":\"Prepare meeting\",\"category\":\"Other\",\"steps\":[\"Read notes\",\"Write slides\"]}",
            "{\"title\":\"Prepare meeting\",\"steps\":[\"Write slides\",\"Read notes\"]}"})
    void editedCandidateNeedsANewConfirmationAndNewRequestKey(String input) {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var result = read(tool.call(input, context(confirmed(command()))));
            assertThat(result.path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(result.path("pendingAction").path("requestId").asText()).isNotEqualTo(KEY.toString());
        });
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @Test
    void backendConfirmationCannotBeTransferredToAnotherUser() {
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var proof = confirmed(command());
            when(identity.currentUser()).thenReturn(new AppUser(8, "other user", UserStatus.ACTIVE));
            assertThat(read(tool.call(INPUT, context(proof))).path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
        });
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @Test
    void retryReusesTheConfirmedKeyAndDoesNotCreateAnotherEvent() {
        successfulInsert();
        var ledger = new java.util.concurrent.atomic.AtomicReference<AgentTaskConfirmationRepository.Committed>();
        when(confirmations.find(7, KEY)).thenAnswer(call -> Optional.ofNullable(ledger.get()));
        doAnswer(call -> {
            ledger.set(new AgentTaskConfirmationRepository.Committed(KEY, call.getArgument(3), call.getArgument(4),
                    41, 41L, call.getArgument(6)));
            return null;
        }).when(confirmations).insert(eq(7L), eq(KEY), any(), anyString(), anyString(), eq(41L), anyString());
        when(tasks.findByIdForShare(7, 41)).thenReturn(Optional.of(original(command())));
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var proof = trustedContext(ctx, command());
            var first = read(tool.call(INPUT, proof));
            assertThat(first.path("code").asText()).isEqualTo("SAVED");
            assertThat(read(tool.call(INPUT, proof))).isEqualTo(first);
        });
        verify(tasks).insertIfAbsent(7, command(), command().fingerprint());
        verify(events, times(1)).insertTaskCreated(eq(7L), any());
        verify(tasks, times(2)).insertStep(eq(7L), eq(41L), anyInt(), anyString(), isNull(), any());
        verifyNoInteractions(sessions);
    }

    @Test
    void sameKeyWithDifferentConfirmedContentStillUsesTheServiceConflictRule() {
        var changed = new CreateTaskCommand(KEY, "Other", null, command().steps(), null, null, List.of(2, 5));
        when(confirmations.find(7, KEY)).thenReturn(Optional.of(
                new AgentTaskConfirmationRepository.Committed(KEY, command().fingerprint(), "original", 41, null, null)));
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var result = read(tool.call("{\"title\":\"Other\",\"steps\":[\"Read notes\",\"Write slides\"],\"stepEstimatedMinutes\":[2,5]}",
                    trustedContext(ctx, changed)));
            assertThat(result.path("code").asText()).isEqualTo("CONFLICT");
            assertThat(result.path("task").isNull()).isTrue();
        });
        verifyNoInteractions(events, sessions);
    }

    @Test
    void disablingTheStoredUserAfterConfirmationStillPreventsCreation() {
        var runner = enabled();
        when(users.findActiveByIdForNoKeyUpdate(7)).thenReturn(Optional.empty());
        runner.run(ctx -> {
            var tool = callback(ctx);
            var result = read(tool.call(INPUT, trustedContext(ctx, command())));
            assertThat(result.path("code").asText()).isEqualTo("FORBIDDEN");
        });
        verifyNoInteractions(tasks, events, sessions);
    }

    @Test
    void noIdentityCannotEvenObtainAPendingAction() {
        var runner = enabled();
        when(identity.currentUser()).thenReturn(null);
        runner.run(ctx -> assertThat(read(callback(ctx).call(INPUT)).path("code").asText()).isEqualTo("FORBIDDEN"));
        verifyNoInteractions(users, tasks, sessions, events, transactions);
    }

    @Test
    void failedWriteIsNotReportedAsSavedAndDoesNotExposeSqlDetails() {
        when(tasks.insertIfAbsent(eq(7L), any(), anyString())).thenThrow(new DataAccessResourceFailureException("private SQL password=secret"));
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var output = tool.call(INPUT, trustedContext(ctx, command()));
            var result = read(output);
            assertThat(result.path("code").asText()).isEqualTo("UNAVAILABLE");
            assertThat(result.path("task").isNull()).isTrue();
            assertThat(result.path("pendingAction").isNull()).isTrue();
            assertThat(output).doesNotContain("private", "SQL", "password", "secret", KEY.toString());
        });
        verify(transactions).rollback(any());
        verifyNoInteractions(events, sessions);
    }

    @Test
    void springAiReceivesPendingActionWithoutConfirmationAndSavedResultWithBackendContext() {
        successfulInsert();
        enabled().run(ctx -> {
            var tool = callback(ctx);
            var manager = ToolCallingManager.builder().build();
            var request = new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of(), List.of(
                    new AssistantMessage.ToolCall("create-call", "function", "create_micro_task", INPUT))))));
            var options = ToolCallingChatOptions.builder().toolCallbacks(tool).build();
            var pending = manager.executeToolCalls(new Prompt("Propose a task", options), request);
            var pendingData = ((ToolResponseMessage) pending.conversationHistory().getLast()).getResponses().getFirst().responseData();
            assertThat(read(pendingData).path("code").asText()).isEqualTo("PENDING_CONFIRMATION");
            verifyNoInteractions(users, tasks, sessions, events, transactions);
            options.setToolContext(trustedContext(ctx, command()).getContext());
            var saved = manager.executeToolCalls(new Prompt("Save the confirmed task", options), request);
            assertThat(saved.returnDirect()).isFalse();
            var savedData = ((ToolResponseMessage) saved.conversationHistory().getLast()).getResponses().getFirst().responseData();
            assertThat(read(savedData).path("code").asText()).isEqualTo("SAVED");
            assertThat(read(savedData).path("task").path("id").asLong()).isEqualTo(41);
        });
    }
}
