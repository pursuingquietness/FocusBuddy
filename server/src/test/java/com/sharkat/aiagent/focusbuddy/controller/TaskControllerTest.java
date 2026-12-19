package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.dto.FeedbackRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskDetails;
import com.sharkat.aiagent.focusbuddy.dto.TaskPage;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.dto.StepProgress;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskControllerTest {
    private final BusinessDataService service = mock(BusinessDataService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final UUID key = UUID.randomUUID();
    private static final String INPUT = "{\"title\":\" Prepare meeting \",\"steps\":[\"Read notes\",\"Write slides\"]}";
    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-10-30T12:00:00Z");

    private WebApplicationContextRunner runner(boolean development) {
        return runner(development, service);
    }

    private WebApplicationContextRunner runner(boolean development, BusinessDataService business) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(development ? "focusbuddy-dev" : "test"))
                .withUserConfiguration(WebConfiguration.class, TaskController.class, TaskExceptionHandler.class)
                .withBean(BusinessDataService.class, () -> business).withBean(ObjectMapper.class, () -> json);
    }

    private MockMvc mvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private MockHttpServletRequestBuilder create(String body) {
        return post("/api/focusbuddy/tasks").contextPath("/api")
                .header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private TaskDetails task() {
        var task = new Task(70, 420, key, "c".repeat(64), "Prepare meeting", "general", TaskStatus.TODO, null, 0, TIME, TIME);
        return new TaskDetails(task, List.of(
                new TaskStep(71, 70, 420, 1, "Read notes", StepStatus.TODO, null, TIME, TIME),
                new TaskStep(72, 70, 420, 2, "Write slides", StepStatus.TODO, null, TIME, TIME)));
    }

    @Test
    void postUsesHeaderKeyAndPublicDtoWithoutOwnerOrFingerprintFields() {
        when(service.createTask(any())).thenReturn(task());
        runner(true).run(context -> {
            String body = mvc(context).perform(create(INPUT).header("X-User-Id", "999").param("user_id", "999"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(70))
                    .andExpect(jsonPath("$.steps[0].id").value(71)).andExpect(jsonPath("$.steps[1].stepOrder").value(2))
                    .andReturn().getResponse().getContentAsString();
            var response = json.readTree(body);
            var fields = new java.util.HashSet<String>();
            response.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).isEqualTo(Set.of("id", "title", "category", "status", "version", "createdAt", "updatedAt", "completedAt", "deadlineAt", "estimatedMinutes", "steps"));
            assertThat(OffsetDateTime.parse(response.path("createdAt").asText())).isEqualTo(TIME);
            assertThat(response.path("steps").get(0).has("userId")).isFalse();
            assertThat(response.path("steps").get(0).has("taskId")).isFalse();
            verify(service).createTask(new CreateTaskCommand(key, "Prepare meeting", null, List.of("Read notes", "Write slides")));
        });
    }

    @Test
    void postAndGetExposeStepAndTaskEstimatedMinutesAndRejectOutOfRangeEstimates() {
        var estimatedTask = new Task(70, 420, key, "c".repeat(64), "Prepare meeting", "general",
                TaskStatus.TODO, null, 0, TIME, TIME, null, 7);
        var details = new TaskDetails(estimatedTask, List.of(
                new TaskStep(71, 70, 420, 1, "Read notes", StepStatus.TODO, null, TIME, TIME, null, 2),
                new TaskStep(72, 70, 420, 2, "Write slides", StepStatus.TODO, null, TIME, TIME, null, 5)));
        when(service.createTask(any())).thenReturn(details);
        when(service.getTask(70)).thenReturn(Optional.of(details));
        String bodyWithEstimates = """
                {"title":"Prepare meeting","steps":["Read notes","Write slides"],"stepEstimatedMinutes":[2,5]}
                """;
        runner(true).run(context -> {
            var mvc = mvc(context);
            mvc.perform(create(bodyWithEstimates))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.estimatedMinutes").value(7))
                    .andExpect(jsonPath("$.steps[0].estimatedMinutes").value(2))
                    .andExpect(jsonPath("$.steps[1].estimatedMinutes").value(5));
            mvc.perform(get("/api/focusbuddy/tasks/70").contextPath("/api"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.estimatedMinutes").value(7))
                    .andExpect(jsonPath("$.steps[0].estimatedMinutes").value(2));
            for (String bad : List.of(
                    "{\"title\":\"T\",\"steps\":[\"A\",\"B\"],\"stepEstimatedMinutes\":[0,5]}",
                    "{\"title\":\"T\",\"steps\":[\"A\",\"B\"],\"stepEstimatedMinutes\":[2,721]}",
                    "{\"title\":\"T\",\"steps\":[\"A\",\"B\"],\"stepEstimatedMinutes\":[2]}",
                    "{\"title\":\"T\",\"steps\":[\"A\",\"B\"],\"stepEstimatedMinutes\":[2.5,3]}",
                    "{\"title\":\"T\",\"steps\":[\"A\",\"B\"],\"stepEstimatedMinutes\":[\"2\",3]}")) {
                mvc.perform(create(bad)).andExpect(status().isBadRequest());
            }
        });
    }

    @Test
    void listReturnsOnlyPublicSummaryFieldsAndTheNextCursor() {
        var newest = new Task(72, 420, key, "c".repeat(64), "Second task", "general", TaskStatus.TODO, null, 0, TIME, TIME);
        var older = new Task(70, 420, key, "c".repeat(64), "First task", "general", TaskStatus.TODO, null, 0, TIME, TIME);
        when(service.listTasks(20, null)).thenReturn(new TaskPage(List.of(newest, older), 70L, null, null,
                Map.of(72L, new StepProgress(1, 4))));
        runner(true).run(context -> {
            String body = mvc(context).perform(get("/api/focusbuddy/tasks").contextPath("/api"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].id").value(72))
                    .andExpect(jsonPath("$.items[0].title").value("Second task"))
                    .andExpect(jsonPath("$.items[0].completedStepCount").value(1))
                    .andExpect(jsonPath("$.items[0].totalStepCount").value(4))
                    .andExpect(jsonPath("$.items[1].id").value(70))
                    .andExpect(jsonPath("$.items[1].completedStepCount").value(0))
                    .andExpect(jsonPath("$.items[1].totalStepCount").value(0))
                    .andExpect(jsonPath("$.nextBeforeId").value(70))
                    .andExpect(jsonPath("$.items[0].userId").doesNotExist())
                    .andExpect(jsonPath("$.items[0].clientRequestId").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
            var item = json.readTree(body).path("items").get(0);
            var fields = new java.util.HashSet<String>();
            item.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).isEqualTo(Set.of("id", "title", "category", "status", "version", "createdAt", "updatedAt",
                    "completedAt", "deadlineAt", "completedStepCount", "totalStepCount"));
            verify(service).listTasks(20, null);
        });
    }

    @Test
    void listPagingBoundsAreValidatedBeforeCallingTheService() {
        runner(true).run(context -> {
            var client = mvc(context);
            for (String[] paging : new String[][]{{"0", null}, {"-1", null}, {"51", null}, {null, "0"}, {null, "-3"},
                    {"abc", null}, {null, "abc"}}) {
                var request = get("/api/focusbuddy/tasks").contextPath("/api");
                if (paging[0] != null) request.param("limit", paging[0]);
                if (paging[1] != null) request.param("beforeId", paging[1]);
                client.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void listForwardsBoundedSizeAndCursorAndEndsWithoutACursor() {
        when(service.listTasks(3, 70L)).thenReturn(new TaskPage(List.of(), null));
        runner(true).run(context -> {
            mvc(context).perform(get("/api/focusbuddy/tasks").contextPath("/api").param("limit", "3").param("beforeId", "70"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items").isEmpty())
                    .andExpect(jsonPath("$.nextBeforeId").value(org.hamcrest.Matchers.nullValue()));
            verify(service).listTasks(3, 70L);
        });
    }

    @Test
    void getReturnsPublicTaskDetailsAndMissingTaskReturnsStable404() {
        when(service.getTask(70)).thenReturn(Optional.of(task()));
        when(service.getTask(99)).thenReturn(Optional.empty());
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.steps[0].description").value("Read notes"))
                    .andExpect(jsonPath("$.requestFingerprint").doesNotExist()).andExpect(jsonPath("$.userId").doesNotExist());
            client.perform(get("/api/focusbuddy/tasks/99").contextPath("/api"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        });
    }

    @Test
    void uuidHeaderMustBePresentAndCanonicalIncludingRejectingDuplicateValues() {
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(post("/api/focusbuddy/tasks").contextPath("/api").contentType(MediaType.APPLICATION_JSON).content(INPUT))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            for (String invalid : new String[]{"", "bad", "1-1-1-1-1", " " + key, key + "," + key}) {
                client.perform(post("/api/focusbuddy/tasks").contextPath("/api").contentType(MediaType.APPLICATION_JSON)
                                .header("Idempotency-Key", invalid).content(INPUT))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            client.perform(post("/api/focusbuddy/tasks").contextPath("/api").contentType(MediaType.APPLICATION_JSON)
                            .header("Idempotency-Key", key.toString(), key.toString()).content(INPUT))
                    .andExpect(status().isBadRequest());
            verifyNoInteractions(service);
        });
    }

    @Test
    void malformedJsonWrongTypesAndClientOwnedAuditFieldsAreRejected() {
        runner(true).run(context -> {
            var client = mvc(context);
            for (String body : List.of("", "{", "null", "[]", INPUT + "[]", INPUT.replace("Prepare meeting", "x\",\"title\":\"y"),
                    "{\"title\":42,\"steps\":[\"a\",\"b\"]}", "{\"title\":\"Task\",\"steps\":[1,2]}",
                    "{\"title\":\"Task\",\"category\":[],\"steps\":[\"a\",\"b\"]}")) {
                client.perform(create(body)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            for (String field : List.of("user_id", "userId", "status", "version", "requestFingerprint", "event")) {
                client.perform(create(INPUT.substring(0, INPUT.length() - 1) + ",\"" + field + "\":1}"))
                        .andExpect(status().isBadRequest());
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void stepCountsWhitespaceAndLengthsAreValidatedBeforeServiceCall() {
        runner(true).run(context -> {
            var client = mvc(context);
            for (int count : new int[]{1, 6}) {
                client.perform(create(json.writeValueAsString(java.util.Map.of("title", "Task", "steps", java.util.Collections.nCopies(count, "Step")))))
                        .andExpect(status().isBadRequest());
            }
            for (String body : List.of(INPUT.replace("Prepare meeting", " "), INPUT.replace("Read notes", " "),
                    INPUT.replace("Prepare meeting", "x".repeat(201)), INPUT.replace("Read notes", "x".repeat(501)),
                    " ".repeat(16_384) + INPUT)) {
                client.perform(create(body)).andExpect(status().isBadRequest());
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void fiveStepsAndUppercaseUuidAreAccepted() {
        when(service.createTask(any())).thenReturn(task());
        runner(true).run(context -> mvc(context).perform(post("/api/focusbuddy/tasks").contextPath("/api")
                        .header("Idempotency-Key", key.toString().toUpperCase(java.util.Locale.ROOT)).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Task\",\"steps\":[\"a\",\"b\",\"c\",\"d\",\"e\"]}"))
                .andExpect(status().isOk()));
    }

    @Test
    void invalidPathIdsReturnBadRequestInsteadOfServerErrors() {
        runner(true).run(context -> {
            for (String id : List.of("abc", "0", "-1", "9223372036854775808")) {
                mvc(context).perform(get("/api/focusbuddy/tasks/" + id).contextPath("/api"))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    private TaskDetails completedTask() {
        var open = task();
        var completed = new Task(70, 420, key, "c".repeat(64), "Prepare meeting", "general", TaskStatus.COMPLETED,
                TIME, 1, TIME, TIME);
        return new TaskDetails(completed, open.steps());
    }

    @Test
    void completeTaskReturnsTheCompletedStateWithoutPrivateFields() {
        when(service.completeTask(70)).thenReturn(completedTask());
        runner(true).run(context -> {
            String body = mvc(context).perform(post("/api/focusbuddy/tasks/70/complete").contextPath("/api")
                            .header("X-User-Id", "999"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(70))
                    .andExpect(jsonPath("$.status").value("COMPLETED"))
                    .andExpect(jsonPath("$.version").value(1))
                    .andExpect(jsonPath("$.steps[0].status").value("TODO"))
                    .andReturn().getResponse().getContentAsString();
            var response = json.readTree(body);
            assertThat(OffsetDateTime.parse(response.path("completedAt").asText())).isEqualTo(TIME);
            assertThat(response.has("userId")).isFalse();
            verify(service).completeTask(70);
        });
    }

    @Test
    void completeTaskValidatesThePathIdBeforeCallingTheService() {
        runner(true).run(context -> {
            for (String id : List.of("abc", "0", "-1")) {
                mvc(context).perform(post("/api/focusbuddy/tasks/" + id + "/complete").contextPath("/api"))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void completeTaskKeepsStableDomainErrorCodes() {
        when(service.completeTask(70)).thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
        when(service.completeTask(71)).thenThrow(new BusinessDataException(BusinessDataException.Reason.NOT_FOUND));
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(post("/api/focusbuddy/tasks/70/complete").contextPath("/api"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
            client.perform(post("/api/focusbuddy/tasks/71/complete").contextPath("/api"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        });
    }

    private TaskDetails cancelledTask() {
        var open = task();
        var cancelled = new Task(70, 420, key, "c".repeat(64), "Prepare meeting", "general", TaskStatus.CANCELLED,
                null, 1, TIME, TIME);
        return new TaskDetails(cancelled, open.steps());
    }

    @Test
    void cancelTaskReturnsTheCancelledStateWithoutPrivateFields() {
        when(service.cancelTask(70)).thenReturn(cancelledTask());
        runner(true).run(context -> {
            String body = mvc(context).perform(post("/api/focusbuddy/tasks/70/cancel").contextPath("/api")
                            .header("X-User-Id", "999"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(70))
                    .andExpect(jsonPath("$.status").value("CANCELLED"))
                    .andExpect(jsonPath("$.version").value(1))
                    .andExpect(jsonPath("$.steps[0].status").value("TODO"))
                    .andReturn().getResponse().getContentAsString();
            assertThat(json.readTree(body).has("userId")).isFalse();
            verify(service).cancelTask(70);
        });
    }

    @Test
    void cancelTaskValidatesThePathIdBeforeCallingTheService() {
        runner(true).run(context -> {
            for (String id : List.of("abc", "0", "-1")) {
                mvc(context).perform(post("/api/focusbuddy/tasks/" + id + "/cancel").contextPath("/api"))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void cancelTaskKeepsStableDomainErrorCodes() {
        when(service.cancelTask(70)).thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
        when(service.cancelTask(71)).thenThrow(new BusinessDataException(BusinessDataException.Reason.NOT_FOUND));
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(post("/api/focusbuddy/tasks/70/cancel").contextPath("/api"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
            client.perform(post("/api/focusbuddy/tasks/71/cancel").contextPath("/api"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        });
    }

    private TaskEvent feedbackEvent(long id, Long sessionId, boolean started) {
        String type = started ? "USER_REPORTED_STARTED" : "USER_REPORTED_NOT_STARTED";
        return new TaskEvent(id, 70, 420, sessionId, type, "USER",
                json.createObjectNode().put("reported_started", started), TIME);
    }

    @Test
    void reportFeedbackRecordsTheUserStatementWithoutInternalFields() throws Exception {
        long sessionId = 88;
        when(service.reportFeedback(70, new FeedbackRequest(sessionId, false)))
                .thenReturn(feedbackEvent(1, sessionId, false));
        runner(true).run(context -> {
            String body = mvc(context).perform(post("/api/focusbuddy/tasks/70/feedback").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sessionId\":88,\"reportedStarted\":false}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(1))
                    .andExpect(jsonPath("$.taskId").value(70)).andExpect(jsonPath("$.sessionId").value(88))
                    .andExpect(jsonPath("$.reportedStarted").value(false))
                    .andReturn().getResponse().getContentAsString();
            var fields = new java.util.HashSet<String>();
            json.readTree(body).fieldNames().forEachRemaining(fields::add);
            assertThat(fields).isEqualTo(Set.of("id", "taskId", "sessionId", "reportedStarted", "createdAt"));
            verify(service).reportFeedback(70, new FeedbackRequest(sessionId, false));
        });
    }

    @Test
    void reportFeedbackRejectsMalformedBodiesBeforeCallingTheService() {
        runner(true).run(context -> {
            for (String body : List.of("{}", "{\"reportedStarted\":\"yes\"}", "{\"reportedStarted\":true,\"extra\":1}",
                    "{\"sessionId\":0,\"reportedStarted\":true}", "{\"reportedStarted\":true}{}")) {
                mvc(context).perform(post("/api/focusbuddy/tasks/70/feedback").contextPath("/api")
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void reportFeedbackKeepsStableDomainErrorCodes() {
        when(service.reportFeedback(eq(70L), any())).thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
        when(service.reportFeedback(eq(71L), any())).thenThrow(new BusinessDataException(BusinessDataException.Reason.NOT_FOUND));
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(post("/api/focusbuddy/tasks/70/feedback").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reportedStarted\":true}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
            client.perform(post("/api/focusbuddy/tasks/71/feedback").contextPath("/api")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reportedStarted\":true}"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        });
    }

    @Test
    void listFeedbackReturnsOnlyPublicItems() {
        when(service.listFeedback(70, 10)).thenReturn(List.of(
                feedbackEvent(2, null, false), feedbackEvent(1, null, true)));
        runner(true).run(context -> {
            String body = mvc(context).perform(get("/api/focusbuddy/tasks/70/feedback").contextPath("/api"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].reportedStarted").value(false))
                    .andExpect(jsonPath("$.items[1].reportedStarted").value(true))
                    .andReturn().getResponse().getContentAsString();
            var item = json.readTree(body).path("items").get(0);
            var fields = new java.util.HashSet<String>();
            item.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).isEqualTo(Set.of("id", "taskId", "sessionId", "reportedStarted", "createdAt"));
            verify(service).listFeedback(70, 10);
        });
    }

    @Test
    void listFeedbackValidatesItsReadBound() {
        runner(true).run(context -> {
            for (String limit : List.of("0", "21", "-1")) {
                mvc(context).perform(get("/api/focusbuddy/tasks/70/feedback").contextPath("/api").param("limit", limit))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void completeStepReturnsTheUpdatedStepWithoutPrivateFields() {
        var open = task();
        var completed = new TaskDetails(open.task(), List.of(
                new TaskStep(71, 70, 420, 1, "Read notes", StepStatus.COMPLETED, TIME, TIME, TIME),
                open.steps().get(1)));
        when(service.completeStep(70, 71)).thenReturn(completed);
        runner(true).run(context -> {
            String body = mvc(context).perform(post("/api/focusbuddy/tasks/70/steps/71/complete").contextPath("/api")
                            .header("X-User-Id", "999"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(70))
                    .andExpect(jsonPath("$.status").value("TODO"))
                    .andExpect(jsonPath("$.steps[0].id").value(71))
                    .andExpect(jsonPath("$.steps[0].status").value("COMPLETED"))
                    .andExpect(jsonPath("$.steps[1].status").value("TODO"))
                    .andReturn().getResponse().getContentAsString();
            var step = json.readTree(body).path("steps").get(0);
            assertThat(OffsetDateTime.parse(step.path("completedAt").asText())).isEqualTo(TIME);
            assertThat(step.has("userId")).isFalse();
            assertThat(step.has("taskId")).isFalse();
            verify(service).completeStep(70, 71);
        });
    }

    @Test
    void completeStepValidatesBothPathIdsBeforeCallingTheService() {
        runner(true).run(context -> {
            var client = mvc(context);
            for (String taskId : List.of("abc", "0", "-1")) {
                client.perform(post("/api/focusbuddy/tasks/" + taskId + "/steps/71/complete").contextPath("/api"))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            for (String stepId : List.of("abc", "0", "-1")) {
                client.perform(post("/api/focusbuddy/tasks/70/steps/" + stepId + "/complete").contextPath("/api"))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void completeStepKeepsStableDomainErrorCodes() {
        when(service.completeStep(70, 71)).thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
        when(service.completeStep(70, 72)).thenThrow(new BusinessDataException(BusinessDataException.Reason.NOT_FOUND));
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(post("/api/focusbuddy/tasks/70/steps/71/complete").contextPath("/api"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
            client.perform(post("/api/focusbuddy/tasks/70/steps/72/complete").contextPath("/api"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        });
    }

    @Test
    void domainConflictHasStable409WithoutPrivateDetails() {
        when(service.createTask(any())).thenThrow(new BusinessDataException(BusinessDataException.Reason.CONFLICT));
        runner(true).run(context -> mvc(context).perform(create(INPUT))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT")));
    }

    @Test
    void foreignBrowserOriginsCannotUseTheLocalDevelopmentIdentity() {
        runner(true).run(context -> {
            var client = mvc(context);
            for (String origin : List.of("https://attacker.invalid", "null", "http://127.0.0.1.attacker.invalid", "invalid origin")) {
                client.perform(create(INPUT).header("Origin", origin))
                        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
                client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api").header("Origin", origin))
                        .andExpect(status().isForbidden());
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void localFrontendBrowserOriginCanConfirmTasks() {
        when(service.createTask(any())).thenReturn(task());
        runner(true).run(context -> mvc(context).perform(create(INPUT).header("Origin", "http://127.0.0.1:3000"))
                .andExpect(status().isOk()));
    }

    @Test
    void foreignHostWithoutOriginCannotBorrowTheLoopbackIdentity() {
        when(service.getTask(70)).thenReturn(Optional.of(task()));
        when(service.createTask(any())).thenReturn(task());
        runner(true).run(context -> {
            var client = mvc(context);
            for (String host : List.of("attacker.invalid", "127.0.0.1.attacker.invalid")) {
                client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api").header("Host", host)
                                .with(request -> { request.setServerName(host); return request; }))
                        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
                client.perform(create(INPUT).header("Host", host).with(request -> { request.setServerName(host); return request; }))
                        .andExpect(status().isForbidden());
            }
            verifyNoInteractions(service);
        });
    }

    @Test
    void transactionConnectionFailureReturns503ThroughTheRealTransactionManager() {
        var source = new org.springframework.jdbc.datasource.AbstractDataSource() {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                throw new java.sql.SQLException("private connection detail", "08001");
            }

            @Override
            public java.sql.Connection getConnection(String username, String password) throws java.sql.SQLException {
                return getConnection();
            }
        };
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
        var offline = new BusinessDataService(() -> new AppUser(42, "Offline", UserStatus.ACTIVE),
                new com.sharkat.aiagent.focusbuddy.repository.AppUserRepository(jdbc, "focusbuddy"),
                new com.sharkat.aiagent.focusbuddy.repository.TaskRepository(jdbc, "focusbuddy"),
                new com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository(jdbc, "focusbuddy"),
                new com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository(jdbc, "focusbuddy", json),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(source),
                new com.sharkat.aiagent.focusbuddy.repository.AgentTaskConfirmationRepository(jdbc, "focusbuddy"));
        runner(true, offline).run(context -> {
            var client = mvc(context);
            client.perform(create(INPUT)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private"))));
            client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api"))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"));
        });
    }

    @Test
    void identityDenialAndDomainDenialBothReturnStable403() {
        when(service.getTask(70)).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "private-identity-detail"));
        when(service.createTask(any())).thenThrow(new BusinessDataException(BusinessDataException.Reason.FORBIDDEN));
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-identity-detail"))));
            client.perform(create(INPUT)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        });
    }

    @Test
    void databaseFailureReturnsSanitized503AndUnexpectedFailureReturnsSanitized500() {
        when(service.getTask(70)).thenThrow(new DataAccessResourceFailureException("private SQL password=secret"));
        when(service.createTask(any())).thenThrow(new IllegalStateException("private-internal-detail"));
        runner(true).run(context -> {
            var client = mvc(context);
            client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api"))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private"))));
            client.perform(create(INPUT)).andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private"))));
        });
    }

    @Test
    void normalProfileDoesNotExposeAnyTaskEndpoint() {
        runner(false).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(TaskController.class);
            var client = mvc(context);
            client.perform(create(INPUT)).andExpect(status().isNotFound());
            client.perform(get("/api/focusbuddy/tasks").contextPath("/api")).andExpect(status().isNotFound());
            client.perform(get("/api/focusbuddy/tasks/70").contextPath("/api")).andExpect(status().isNotFound());
            client.perform(post("/api/focusbuddy/tasks/70/steps/71/complete").contextPath("/api")).andExpect(status().isNotFound());
            client.perform(post("/api/focusbuddy/tasks/70/complete").contextPath("/api")).andExpect(status().isNotFound());
            client.perform(post("/api/focusbuddy/tasks/70/cancel").contextPath("/api")).andExpect(status().isNotFound());
            client.perform(post("/api/focusbuddy/tasks/70/feedback").contextPath("/api")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"reportedStarted\":true}")).andExpect(status().isNotFound());
            client.perform(get("/api/focusbuddy/tasks/70/feedback").contextPath("/api")).andExpect(status().isNotFound());
        });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration { }
}
