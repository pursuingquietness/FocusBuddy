package com.sharkat.aiagent.focusbuddy.controller;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuard.OutputGuardPolicy;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.StageEvent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.StreamEvents;
import com.sharkat.aiagent.focusbuddy.agent.AgentContextFixtures;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse.Availability;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatJobResponse.Delivery;
import com.sharkat.aiagent.focusbuddy.dto.TaskDetails;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import com.sharkat.aiagent.focusbuddy.service.FocusSessionService;
import com.sharkat.aiagent.focusbuddy.service.FocusBuddyChatJobService;
import com.sharkat.aiagent.focusbuddy.service.FocusBuddyChatJobService.RequestKeyConflict;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskTool;
import com.sharkat.aiagent.focusbuddy.tool.TaskStatusTool;
import com.sharkat.aiagent.focusbuddy.tool.UserPreferenceTool;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import reactor.core.publisher.Flux;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent.AgentStage.THINKING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FocusBuddyChatControllerTest {
    private static final String PRIVATE_USER = "synthetic-private-user-2a1";
    private static final String PRIVATE_ARGUMENT = "synthetic-private-arg-2a1";
    private static final String PRIVATE_REPLY = "synthetic-private-reply-2a1";
    private static final Set<String> STAGE_CODES = Set.of("CLEANED_FENCE", "REPAIR_INVALID_JSON",
            "REPAIR_INVALID_SCHEMA", "EVIDENCE_VERIFIED", "PARTIAL_RESULT");
    private static final UUID REQUEST_ID = UUID.fromString("c745655d-d4bc-4ac4-8b84-02e38d652dbf");
    private static final UUID JOB_ID = UUID.fromString("4cb6cc99-a66b-452f-a9d3-6f8a8d4628ba");
    private static final UUID CONVERSATION_ID = UUID.fromString("878df759-dc05-4133-8af0-4821517ea4c5");

    private final ObjectMapper json = new ObjectMapper();
    private final ChatModel model = mock(ChatModel.class);
    private final FocusBuddyChatJobService jobs = mock(FocusBuddyChatJobService.class);
    private final BusinessDataService tasks = mock(BusinessDataService.class);
    private final FocusSessionService sessions = mock(FocusSessionService.class);
    private final AtomicReference<AppUser> user = new AtomicReference<>(new AppUser(7, "private user", UserStatus.ACTIVE));
    private final CurrentUserProvider identity = () -> {
        assertThat(RequestContextHolder.getRequestAttributes()).as("identity stays on the servlet thread").isNotNull();
        return user.get();
    };
    private final ExecutorService workers = Executors.newFixedThreadPool(2);

    @AfterEach
    void stopOwnedWorkers() { workers.shutdownNow(); }

    private ToolCallback[] tools() {
        return new ToolCallback[]{new TaskStatusTool(tasks, sessions, Clock.systemUTC(), json),
                new CreateMicroTaskTool(identity, json),
                new UserPreferenceTool(mock(UserPreferenceService.class), json),
                new RecentTaskRecordsTool(mock(TaskHistoryService.class), json)};
    }

    private WebApplicationContextRunner runner(boolean enabled) {
        return runner(enabled, OutputGuardPolicy.disabled());
    }

    private WebApplicationContextRunner runner(boolean enabled, OutputGuardPolicy policy) {
        when(model.getDefaultOptions()).thenReturn(DashScopeChatOptions.builder().withModel("configured-model")
                .withInternalToolExecutionEnabled(false).build());
        return new WebApplicationContextRunner().withUserConfiguration(WebConfiguration.class,
                        FocusBuddyChatController.class, FocusBuddyChatExceptionHandler.class)
                .withInitializer(ctx -> ctx.getEnvironment().setActiveProfiles(enabled ? "focusbuddy-dev" : "test"))
                .withBean(FocusBuddyAgent.class, () -> new FocusBuddyAgent(model, tools(), identity, json, workers,
                        Duration.ofSeconds(2), 3, 4, AgentContextFixtures.empty(json), AgentContextFixtures.validator(),
                        policy)).withBean(ObjectMapper.class, () -> json);
    }

    private MockHttpServletRequestBuilder request(String input) {
        return post("/api/focusbuddy/chat").contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(input);
    }

    private static MockHttpServletRequestBuilder streamRequest(String message) {
        return post("/api/focusbuddy/chat/stream").contextPath("/api")
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                .content("{\"message\":\"" + message + "\"}");
    }

    private static MockHttpServletRequestBuilder jobStreamRequest() {
        return streamRequest("start").header("Idempotency-Key", REQUEST_ID);
    }

    private WebApplicationContextRunner jobRunner() {
        return runner(true).withBean(FocusBuddyChatJobService.class, () -> jobs);
    }

    private List<JsonNode> eventData(String body, String event) throws Exception {
        var data = new ArrayList<JsonNode>();
        String header = "event: " + event;
        for (String frame : body.split("\n\n")) {
            if (!frame.startsWith(header + "\n")) continue;
            String[] lines = frame.split("\n", -1);
            assertThat(lines).hasSize(2);
            assertThat(lines[1]).startsWith("data: ");
            String payload = lines[1].substring("data: ".length());
            var parsed = json.readTree(payload);
            assertThat(payload).isEqualTo(json.writer().without(SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(parsed));
            data.add(parsed);
        }
        return data;
    }

    private void assertStages(String body, org.assertj.core.groups.Tuple... expected) throws Exception {
        var stages = eventData(body, "stage");
        for (var stage : stages) {
            assertThat(stage.isObject()).isTrue();
            assertThat(stage.size()).isEqualTo(4);
            assertThat(stage.path("stage").isTextual()).isTrue();
            assertThat(stage.path("round").isIntegralNumber()).isTrue();
            assertThat(stage.path("elapsedMs").isIntegralNumber()).isTrue();
            assertThat(stage.path("elapsedMs").longValue()).isNotNegative();
            var code = stage.get("code");
            assertThat(code).isNotNull();
            if (!code.isNull()) {
                assertThat(code.isTextual()).isTrue();
                assertThat(code.textValue()).isIn(STAGE_CODES);
            }
            assertThat(stage.toString()).doesNotContain(PRIVATE_USER, PRIVATE_ARGUMENT, PRIVATE_REPLY);
        }
        assertThat(stages).extracting(stage -> stage.path("stage").textValue(), stage -> stage.path("round").intValue(),
                stage -> stage.get("code").textValue()).containsExactly(expected);
    }

    @Test
    void streamWritesCompactReasoningBeforeDone() {
        json.enable(SerializationFeature.INDENT_OUTPUT);
        var thinking = new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of("reasoningContent", "思考中"), List.of()),
                ChatGenerationMetadata.builder().finishReason("").build())));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(thinking, text("ready", "stop")));
        runner(true).run(context -> {
            var response = MockMvcBuilders.webAppContextSetup(context).build().perform(streamRequest("start"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(response).containsSubsequence("event: reasoning\ndata: {\"text\":\"思考中\",\"round\":1}\n\n", "event: done");
            assertThat(eventData(response, "reasoning")).hasSize(1);
        });
    }

    @Test
    void streamPublishesDecodedReplyPiecesAndReturnsTheValidatedResult() {
        json.enable(SerializationFeature.INDENT_OUTPUT);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(
                chunk("{ \"reply\" : \"先打开", ""), chunk("资料\\u3002", ""),
                chunk("\",\"evidence_record_ids\":[],\"evidence_claims\":[]}", "stop")));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var response = mvc.perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"suggest\"}"))
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse();
            String body = response.getContentAsString();
            assertStages(body, tuple("THINKING", 1, null), tuple("OUTPUT_VALIDATING", 1, null),
                    tuple("FINALIZING", 1, null));
            assertThat(body).containsSubsequence("\"stage\":\"THINKING\"", "event: delta", "先打开", "event: delta", "资料。",
                    "\"stage\":\"OUTPUT_VALIDATING\"", "\"stage\":\"FINALIZING\"", "event: done", "先打开资料。")
                    .doesNotContain("evidence_claims", "event: app_error");
            verify(model, never()).call(any(Prompt.class));
        });
    }

    @Test
    void streamUsesTheSameToolConfirmationBoundaryAndKeepsArgumentsOutOfEvents() {
        String explanation = "可以先从最短的路径开始，在下方勾选后到右侧确认保存。";
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(tool("create_micro_task",
                "{\"title\":\"写提纲\",\"steps\":[\"打开资料\",\"" + PRIVATE_ARGUMENT + "\"],\"stepEstimatedMinutes\":[2,3]}")),
                Flux.just(chunk("{\"reply\":\"" + explanation, ""),
                        chunk("\",\"evidence_record_ids\":[],\"evidence_claims\":[]}", "stop")));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String body = mvc.perform(streamRequest(PRIVATE_USER))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertStages(body, tuple("THINKING", 1, null), tuple("TOOL_CALLING", 1, null), tuple("THINKING", 2, null),
                    tuple("OUTPUT_VALIDATING", 2, null), tuple("FINALIZING", 2, null));
            assertThat(body).containsSubsequence("\"stage\":\"TOOL_CALLING\"", "event: tool", "\"phase\":\"running\"",
                    "event: tool", "\"phase\":\"finished\"", "\"stage\":\"THINKING\"", "event: delta", explanation,
                    "\"stage\":\"OUTPUT_VALIDATING\"", "\"stage\":\"FINALIZING\"", "event: done", "PENDING_CONFIRMATION", PRIVATE_ARGUMENT);
            assertThat(eventData(body, "done").getFirst().path("reply").asText()).isEqualTo(explanation);
            assertThat(body.substring(0, body.indexOf("event: done")))
                    .doesNotContain("写提纲", PRIVATE_ARGUMENT, "arguments", "call-1");
            verifyNoInteractions(tasks, sessions);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void streamReportsFenceCleanupOrRepairWithOnlyControlledStageData(boolean repair) {
        if (repair) {
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("{", "stop")),
                    Flux.just(chunk("{\"reply\":\"" + PRIVATE_REPLY
                            + "\",\"evidence_record_ids\":[],\"evidence_claims\":[]}", "stop")));
        } else {
            String fenced = "```json\n" + AgentContextFixtures.output(PRIVATE_REPLY) + "\n```";
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(chunk(fenced, "stop")));
        }
        runner(true, new OutputGuardPolicy(!repair, repair ? 1 : 0)).run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build().perform(streamRequest(PRIVATE_USER))
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse().getContentAsString();
            var thinking = tuple("THINKING", 1, null);
            var validating = tuple("OUTPUT_VALIDATING", 1, null);
            if (repair) {
                assertStages(body, thinking, validating, tuple("OUTPUT_REPAIRING", 2, "REPAIR_INVALID_JSON"),
                        tuple("OUTPUT_VALIDATING", 2, null), tuple("FINALIZING", 2, null));
                assertThat(body).doesNotContain("event: delta");
            } else {
                assertStages(body, thinking, validating, tuple("OUTPUT_VALIDATING", 1, "CLEANED_FENCE"),
                        tuple("FINALIZING", 1, null));
            }
            assertThat(body).containsSubsequence("\"stage\":\"FINALIZING\"", "event: done", PRIVATE_REPLY)
                    .doesNotContain("event: app_error");
        });
    }

    private static FocusBuddyChatJobResponse job(Status status, Availability availability, ErrorCode error) {
        return new FocusBuddyChatJobResponse(REQUEST_ID, JOB_ID, CONVERSATION_ID, status, availability, null, error, null);
    }

    private static FocusBuddyChatJobResponse deliveredJob(Status status) {
        var summary = status == Status.PARTIALLY_SUCCEEDED
                ? new FocusBuddyChatJobResponse.SummaryFailure(ErrorCode.INVALID_MODEL_OUTPUT) : null;
        var reply = new FocusBuddyAgent.Reply("stored reply", List.of(), CONVERSATION_ID, List.of(),
                FocusBuddyAgent.EvidenceStatus.GENERAL_ADVICE, List.of());
        return new FocusBuddyChatJobResponse(REQUEST_ID, JOB_ID, CONVERSATION_ID, status, Availability.AVAILABLE,
                new Delivery(REQUEST_ID, JOB_ID, status, summary, reply), null, summary);
    }

    @Test
    void deliverySerializesOneControlledTraceAndJobKeepsItInsideResult() throws Exception {
        json.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        var trace = new FocusBuddyAgent.TraceSummary(19, null, 2, 1, 0, false, "PASSED", 4L, 6L, 10L);
        var reply = new FocusBuddyAgent.Reply(PRIVATE_REPLY,
                List.of(new FocusBuddyAgent.ToolResult("get_task_status",
                        json.createObjectNode().put("fixture", PRIVATE_ARGUMENT))),
                CONVERSATION_ID, List.of(), FocusBuddyAgent.EvidenceStatus.GENERAL_ADVICE, List.of(), trace);
        var delivery = new Delivery(REQUEST_ID, JOB_ID, Status.SUCCEEDED, null, reply);
        var job = new FocusBuddyChatJobResponse(REQUEST_ID, JOB_ID, CONVERSATION_ID, Status.SUCCEEDED,
                Availability.AVAILABLE, delivery, null, null);
        var body = json.readTree(json.writeValueAsBytes(delivery));
        var envelope = json.readTree(json.writeValueAsBytes(job));
        var expected = json.readTree("""
                {"totalMs":19,"firstRoundModelTtftMs":null,"modelRounds":2,"toolCalls":1,
                 "repairAttempts":0,"formatCleaned":false,"disposition":"PASSED",
                 "promptTokens":4,"completionTokens":6,"totalTokens":10}
                """);
        assertThat(body.path("reply").asText()).isEqualTo(PRIVATE_REPLY);
        assertThat(body.path("trace")).isEqualTo(expected);
        assertThat(body.path("trace").toString()).doesNotContain(PRIVATE_USER, PRIVATE_ARGUMENT, PRIVATE_REPLY);
        assertThat(envelope.has("trace")).isFalse();
        assertThat(envelope.path("result")).isEqualTo(body);
    }

    @Test
    void deliveryAndJobOmitTraceForLegacyReply() throws Exception {
        json.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        var job = deliveredJob(Status.SUCCEEDED);
        var body = json.readTree(json.writeValueAsBytes(job.result()));
        var envelope = json.readTree(json.writeValueAsBytes(job));

        assertThat(body.path("reply").asText()).isEqualTo("stored reply");
        assertThat(body.has("trace")).isFalse();
        assertThat(envelope.has("trace")).isFalse();
        assertThat(envelope.path("result")).isEqualTo(body);
    }

    private void assertUnopenedJobError(int httpStatus, String code) {
        jobRunner().run(context -> MockMvcBuilders.webAppContextSetup(context).build().perform(jobStreamRequest())
                .andExpect(status().is(httpStatus)).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(code)).andExpect(content().string(not(containsString("event:")))));
    }

    @Test
    void conflictingJobKeyReturnsJsonBeforeAnySseFrame() {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class))).thenThrow(new RequestKeyConflict());

        assertUnopenedJobError(409, "IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void jobAdmissionRateLimitReturnsJsonBeforeAnySseFrame() {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class)))
                .thenReturn(job(Status.FAILED, Availability.NONE, ErrorCode.USER_RATE_LIMITED));

        assertUnopenedJobError(429, "USER_RATE_LIMITED");
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"PENDING", "RUNNING"})
    void unopenedPendingJobReturnsAcceptedJsonAndLocation(Status jobStatus) {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class)))
                .thenReturn(job(jobStatus, Availability.NONE, null));

        jobRunner().run(context -> MockMvcBuilders.webAppContextSetup(context).build().perform(jobStreamRequest())
                .andExpect(status().isAccepted()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Location", "/api/focusbuddy/chat/jobs/" + REQUEST_ID))
                .andExpect(jsonPath("$.status").value(jobStatus.name())).andExpect(content().string(not(containsString("event:")))));
    }

    @ParameterizedTest
    @CsvSource({"EXPIRED,CHAT_RESULT_EXPIRED", "INVALIDATED,CHAT_RESULT_UNAVAILABLE"})
    void unavailableStoredJobReturnsGoneJsonBeforeAnySseFrame(Availability availability, String code) {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class)))
                .thenReturn(job(Status.SUCCEEDED, availability, null));

        assertUnopenedJobError(410, code);
    }

    @Test
    void commitFailureAfterOpeningSseProducesStorageErrorWithoutDone() {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class))).thenAnswer(call -> {
            StreamEvents wire = call.getArgument(2);
            wire.heartbeat();
            wire.stage(new StageEvent(THINKING, 1, null, 0));
            throw new DataAccessResourceFailureException("synthetic private storage detail");
        });

        assertOpenedJobError("STORAGE_UNAVAILABLE", true);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"FAILED", "RUNNING"})
    void openedJobWithoutDeliverableResultProducesAppErrorWithoutDone(Status jobStatus) {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class))).thenAnswer(call -> {
            StreamEvents wire = call.getArgument(2);
            wire.stage(new StageEvent(THINKING, 1, null, 0));
            return job(jobStatus, Availability.NONE, jobStatus == Status.FAILED ? ErrorCode.INVALID_MODEL_OUTPUT : null);
        });

        assertOpenedJobError(jobStatus == Status.FAILED ? "INVALID_MODEL_OUTPUT" : "STORAGE_UNAVAILABLE", false);
    }

    private void assertOpenedJobError(String code, boolean heartbeat) {
        jobRunner().run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build().perform(jobStreamRequest())
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse().getContentAsString();
            if (heartbeat) assertThat(body).startsWith(": keep-alive\n\n");
            assertStages(body, tuple("THINKING", 1, null));
            assertThat(body).containsSubsequence("event: stage", "event: app_error")
                    .doesNotContain("event: done", "synthetic private storage detail");
            assertThat(eventData(body, "app_error")).singleElement()
                    .satisfies(error -> assertThat(error.path("code").asText()).isEqualTo(code));
        });
    }

    @Test
    void committedLiveJobDeliversDoneAfterItsStageAndDelta() {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class))).thenAnswer(call -> {
            StreamEvents wire = call.getArgument(2);
            wire.heartbeat();
            wire.stage(new StageEvent(THINKING, 1, null, 0));
            wire.delta("preview");
            return deliveredJob(Status.SUCCEEDED);
        });

        jobRunner().run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build().perform(jobStreamRequest())
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse().getContentAsString();
            assertStages(body, tuple("THINKING", 1, null));
            assertThat(body).containsSubsequence(": keep-alive", "event: stage", "event: delta", "preview", "event: done")
                    .doesNotContain("event: app_error");
            assertDone(body, Status.SUCCEEDED);
        });
    }

    @Test
    void committedLivePartialJobFinalizesTheLastRoundBeforeDone() {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class))).thenAnswer(call -> {
            StreamEvents wire = call.getArgument(2);
            wire.stage(new StageEvent(THINKING, 1, null, 0));
            wire.stage(new StageEvent(THINKING, 2, null, 0));
            return deliveredJob(Status.PARTIALLY_SUCCEEDED);
        });

        jobRunner().run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build().perform(jobStreamRequest())
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse().getContentAsString();
            assertStages(body, tuple("THINKING", 1, null), tuple("THINKING", 2, null),
                    tuple("FINALIZING", 2, "PARTIAL_RESULT"));
            assertThat(body).containsSubsequence("\"code\":\"PARTIAL_RESULT\"", "event: done")
                    .doesNotContain("event: app_error");
            assertDone(body, Status.PARTIALLY_SUCCEEDED);
        });
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"SUCCEEDED", "PARTIALLY_SUCCEEDED"})
    void coldReplayOfStoredJobSendsOnlyDone(Status jobStatus) {
        when(jobs.submit(eq(REQUEST_ID), any(), any(StreamEvents.class))).thenReturn(deliveredJob(jobStatus));

        jobRunner().run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build().perform(jobStreamRequest())
                    .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).startsWith("event: done\n").doesNotContain("event: stage", "event: app_error", "event: delta");
            assertDone(body, jobStatus);
        });
    }

    private void assertDone(String body, Status status) throws Exception {
        assertThat(eventData(body, "done")).singleElement().satisfies(done -> {
            assertThat(done.path("status").asText()).isEqualTo(status.name());
            assertThat(done.path("reply").asText()).isEqualTo("stored reply");
        });
    }

    @Test
    void invalidStreamHasNoDoneAndDoesNotExposeProviderErrors() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(chunk("{\"reply\":\"临时片段", "")),
                Flux.error(new IllegalStateException("private provider message"))));
        runner(true).run(context -> {
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String body = mvc.perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"suggest\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(body).containsSubsequence("event: delta", "临时片段", "event: app_error", "MODEL_UNAVAILABLE");
            assertThat(body).doesNotContain("event: done", "private provider message");
        });
    }

    @Test
    void streamRejectsInvalidEvidenceAfterShowingPreview() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("{\"reply\":\"临时建议", ""),
                chunk("\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":["
                        + "{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":true}]}", "stop")));
        runner(true).run(context -> {
            String body = MockMvcBuilders.webAppContextSetup(context).build()
                    .perform(post("/api/focusbuddy/chat/stream").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
                            .content("{\"message\":\"请给出有依据的建议\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(body).containsSubsequence("event: delta", "临时建议", "event: app_error", "INVALID_EVIDENCE")
                    .doesNotContain("event: done", "evidence_records");
        });
    }

    private static ChatResponse chunk(String part, String reason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(part),
                ChatGenerationMetadata.builder().finishReason(reason).build())));
    }

    private static ChatResponse text(String text, String reason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(AgentContextFixtures.output(text)),
                ChatGenerationMetadata.builder().finishReason(reason).build())));
    }

    private static ChatResponse tool(String name, String arguments) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("", Map.of(), List.of(
                new AssistantMessage.ToolCall("call-1", "function", name, arguments))),
                ChatGenerationMetadata.builder().finishReason("tool_calls").build())));
    }

    @Test
    void independentJsonRouteReturnsAReplyWithoutLegacyContextOrIdentityData() {
        when(model.call(any(Prompt.class))).thenReturn(text("先打开组会资料。", "stop"));
        runner(true).run(ctx -> {
            var result = MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"准备组会 {userId:99}\"}"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.reply").value("先打开组会资料。"))
                    .andExpect(jsonPath("$.trace.disposition").value("PASSED"))
                    .andExpect(jsonPath("$.trace.modelRounds").value(1))
                    .andExpect(jsonPath("$.trace.toolCalls").value(0))
                    .andExpect(jsonPath("$.trace.firstRoundModelTtftMs").value(nullValue()))
                    .andExpect(jsonPath("$.toolResults").isEmpty()).andReturn().getResponse();
            assertThat(json.readTree(result.getContentAsByteArray()).size()).isEqualTo(7);
            assertThat(result.getContentAsString()).doesNotContain("private user", "systemPrompt");
        });
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompts.capture());
        assertThat(prompts.getValue().getInstructions().getLast().getText()).isEqualTo("准备组会 {userId:99}");
        var options = (ToolCallingChatOptions) prompts.getValue().getOptions();
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
        assertThat(options.getToolCallbacks()).extracting(callback -> callback.getToolDefinition().name())
                .containsExactlyInAnyOrder("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
        assertThat(prompts.getValue().getSystemMessage().getText()).contains("FocusBuddy").doesNotContain("恋爱", "all-capable");
    }

    @Test
    void nativeToolCallingReadsStatusOnTheRequestThreadAndReturnsStructuredEvidence() {
        var now = OffsetDateTime.parse("2026-11-01T03:00:00Z");
        when(tasks.getTask(41)).thenAnswer(call -> {
            assertThat(RequestContextHolder.getRequestAttributes()).isNotNull();
            return Optional.of(new TaskDetails(new Task(41, 7, UUID.randomUUID(), "private fingerprint", "private title",
                    "general", TaskStatus.TODO, null, 0, now, now), List.of()));
        });
        when(model.call(any(Prompt.class))).thenAnswer(new org.mockito.stubbing.Answer<ChatResponse>() {
            int calls;
            public ChatResponse answer(org.mockito.invocation.InvocationOnMock call) {
                assertThat(RequestContextHolder.getRequestAttributes()).as("no servlet context is copied to model workers").isNull();
                return ++calls == 1 ? tool("get_task_status", "{\"taskId\":41}") : text("任务尚未完成。", "stop");
            }
        });
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"查看任务 41\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.toolResults[0].toolName").value("get_task_status"))
                .andExpect(jsonPath("$.toolResults[0].result.task.id").value(41))
                .andExpect(jsonPath("$.toolResults[0].result.task.status").value("TODO")));
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertThat(prompts.getAllValues().getLast().getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)).isTrue();
        verify(tasks).getTask(41);
    }

    @Test
    void creationReturnsTheActualPendingActionAndNeverTreatsChatConfirmationAsWriteAuthority() {
        String explanation = "先从会议笔记开始，在下方勾选方案后到右侧确认保存。";
        when(model.call(any(Prompt.class))).thenReturn(tool("create_micro_task",
                "{\"title\":\" Meeting \",\"steps\":[\"Open notes\",\"Write an outline\"],\"stepEstimatedMinutes\":[2,5]}"), text(explanation, "stop"));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build()
                .perform(request("{\"message\":\"确认创建会议任务\"}"))
                .andExpect(jsonPath("$.reply").value(explanation))
                .andExpect(status().isOk()).andExpect(jsonPath("$.toolResults[0].result.code").value("PENDING_CONFIRMATION"))
                .andExpect(jsonPath("$.toolResults[0].result.pendingAction.candidate.title").value("Meeting"))
                .andExpect(jsonPath("$.toolResults[0].result.task").doesNotExist()));
        verify(model, times(2)).call(any(Prompt.class));
        verifyNoInteractions(tasks, sessions);
    }

    @Test
    void optionalConversationAndCategoryReachTheAgentWhileLegacyRequestsGetAFreshId() {
        when(model.call(any(Prompt.class))).thenReturn(text("先打开资料。", "stop"));
        String id = "d1c641ae-0ed8-4d05-8f7c-97b6f3bdd465";
        runner(true).run(ctx -> {
            var client = MockMvcBuilders.webAppContextSetup(ctx).build();
            client.perform(request("{\"message\":\"task\",\"category\":\" study \",\"conversationId\":\"" + id + "\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.conversationId").value(id))
                    .andExpect(header().string("Cache-Control", "no-store"));
            var fresh = client.perform(request("{\"message\":\"new dialogue\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.conversationId").isString())
                    .andReturn().getResponse();
            assertThat(json.readTree(fresh.getContentAsByteArray()).path("conversationId").asText()).isNotEqualTo(id);
        });
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(prompts.capture());
        assertThat(prompts.getAllValues().getFirst().getInstructions().get(1).getText()).contains("study", "history_status");
        assertThat(prompts.getAllValues().getLast().getInstructions().get(1).getText()).contains("NOT_REQUESTED", "use_generic_start");
    }

    @Test
    void invalidHistoryReferencesDoNotExposeTheAnswerOrAnyVerifiedEvidence() {
        var output = "{\"reply\":\"private fabricated history\",\"evidence_record_ids\":[\"81\"],\"evidence_claims\":["
                + "{\"event_id\":\"81\",\"task_id\":\"41\",\"reported_started\":true}]}";
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(output),
                ChatGenerationMetadata.builder().finishReason("stop").build()))));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"给建议\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("INVALID_EVIDENCE"))
                .andExpect(jsonPath("$.reply").doesNotExist()).andExpect(jsonPath("$.evidence_records").doesNotExist())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
    }

    @Test
    void malformedOrAuthorityBearingBodiesCannotReachTheModel() {
        runner(true).run(ctx -> {
            var client = MockMvcBuilders.webAppContextSetup(ctx).build();
            for (String bad : List.of("", "null", "[]", "{}", "{", "{\"message\":42}", "{\"message\":\" \"}",
                    "{\"message\":\"a\",\"user_id\":7}", "{\"message\":\"a\",\"confirmed\":true}",
                    "{\"message\":\"a\",\"toolContext\":{}}", "{\"message\":\"a\",\"history\":[]}",
                    "{\"message\":\"a\",\"message\":\"b\"}", "{\"message\":\"a\"}{}",
                    "{\"message\":\"" + "x".repeat(2001) + "\"}", " ".repeat(16385))) {
                client.perform(request(bad)).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                        .andExpect(header().string("Cache-Control", "no-store"));
            }
        });
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void foreignHostAndOriginAreRejectedBeforeModelUse() {
        runner(true).run(ctx -> {
            var client = MockMvcBuilders.webAppContextSetup(ctx).build();
            client.perform(request("{\"message\":\"task\"}").with(servlet -> {
                servlet.setServerName("foreign.invalid"); return servlet;
            })).andExpect(status().isForbidden());
            client.perform(request("{\"message\":\"task\"}").header("Origin", "https://foreign.invalid"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        });
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void disabledIdentityCannotSpendModelQuota() {
        user.set(new AppUser(7, "private user", UserStatus.DISABLED));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN")));
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void modelFailureAndTransportTimeoutHaveSanitizedHttpErrors() {
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("private-provider-key"));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("MODEL_UNAVAILABLE"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
        doThrow(new ResourceAccessException("private-provider-key", new java.net.http.HttpTimeoutException("private detail")))
                .when(model).call(any(Prompt.class));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("MODEL_TIMEOUT")));
    }

    @Test
    void emptyAndTruncatedResponsesCannotMasqueradeAsSuccess() {
        for (var response : List.of(new ChatResponse(List.of()), text(" ", "stop"),
                text("private partial answer", "length"), text("answer", "unknown"))) {
            when(model.call(any(Prompt.class))).thenReturn(response);
            runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                    .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("INVALID_MODEL_OUTPUT"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private")))));
        }
    }

    @Test
    void unknownToolIsRejectedWithoutResolvingLegacyTools() {
        when(model.call(any(Prompt.class))).thenReturn(tool("terminal_operation", "{}"));
        runner(true).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"run a command\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("TOOL_NOT_ALLOWED")));
        verifyNoInteractions(tasks, sessions);
    }

    @Test
    void ordinaryProfilesDoNotExposeTheChatRoute() {
        runner(false).run(ctx -> MockMvcBuilders.webAppContextSetup(ctx).build().perform(request("{\"message\":\"task\"}"))
                .andExpect(status().isNotFound()));
        verify(model, never()).call(any(Prompt.class));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
