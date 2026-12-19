package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.identity.LocalIdentityConfiguration;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataConfiguration;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionModel;
import com.sharkat.aiagent.focusbuddy.service.TaskSuggestionService;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.UUID;
import java.time.Duration;
import java.time.OffsetDateTime;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaskApiPostgresTest {
    private final String schema = "focusbuddy_task_api_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper();
    private static final String INPUT = "{\"title\":\" Prepare meeting \",\"steps\":[\"Read notes\",\"Write slides\"]}";
    private static final String SUGGESTION = """
            {"title":"Prepare meeting","steps":["Read notes","Write slides"],"stepEstimatedMinutes":[2,3],
             "suggestedFirstStep":"Read notes","suggestedTimeboxSeconds":120,
             "reason":"Small action first","evidenceRecordIds":[]}
            """;
    private final ExecutorService suggestionWorkers = Executors.newFixedThreadPool(2);
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private long userA;
    private long userB;

    @BeforeAll
    void createOnlyTheRandomSchemaUsingRealV001() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"), System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        BusinessTestMigrations.apply(jdbc, schema);
    }

    @BeforeEach
    void createFreshIdentitiesWithDatabaseGeneratedIds() {
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('HTTP Test A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('HTTP Test B') RETURNING id", Long.class);
    }

    private WebApplicationContextRunner runner(long userId) {
        return runner(userId, description -> SUGGESTION);
    }

    private WebApplicationContextRunner runner(long userId, TaskSuggestionModel model) {
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(WebConfiguration.class, LocalIdentityConfiguration.class, BusinessDataConfiguration.class,
                        TaskController.class, TaskExceptionHandler.class, TaskSuggestionController.class, TaskSuggestionExceptionHandler.class)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(TaskSuggestionModel.class, () -> model)
                .withBean(ExecutorService.class, () -> suggestionWorkers, definition -> definition.setDestroyMethodName(""))
                .withBean(AppUserRepository.class, () -> new AppUserRepository(jdbc, schema))
                .withBean(TaskRepository.class, () -> new TaskRepository(jdbc, schema))
                .withBean(AgentTaskConfirmationRepository.class, () -> new AgentTaskConfirmationRepository(jdbc, schema))
                .withBean(FocusSessionRepository.class, () -> new FocusSessionRepository(jdbc, schema))
                .withBean(TaskEventRepository.class, () -> new TaskEventRepository(jdbc, schema, json))
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withPropertyValues("server.address=127.0.0.1", "server.forward-headers-strategy=none", "focusbuddy.dev.user-id=" + userId);
    }

    private MockMvc mvc(WebApplicationContext context) {
        assertThat(context).isNotNull();
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.contextPath("/api").with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private MockHttpServletRequestBuilder create(UUID key, String input) {
        return local(post("/api/focusbuddy/tasks")).header("Idempotency-Key", key.toString()).contentType(MediaType.APPLICATION_JSON).content(input);
    }

    private JsonNode body(MvcResult response) throws Exception {
        return json.readTree(response.getResponse().getContentAsByteArray());
    }

    private long count(String table, long userId) {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + "." + table + " WHERE user_id=?", Long.class, userId);
    }

    private MockHttpServletRequestBuilder feedback(String url, UUID key, boolean started) {
        var request = local(post(url)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reportedStarted\":" + started + "}");
        return key == null ? request : request.header("Idempotency-Key", key.toString());
    }

    @Test
    void feedbackKeysAreOwnerScopedAndReplayBeyondTheLatestPageAndTaskClosure() {
        UUID key = UUID.randomUUID();
        long[] task = new long[1];
        runner(userA).run(context -> {
            var client = mvc(context);
            task[0] = body(client.perform(create(UUID.randomUUID(), INPUT)).andReturn()).path("id").asLong();
            String base = "/api/focusbuddy/tasks/" + task[0];
            String url = base + "/feedback";
            String lookup = url + "/requests/" + key;
            client.perform(local(get(lookup))).andExpect(status().isNotFound());
            client.perform(feedback(url, null, false).header("Idempotency-Key", "bad")).andExpect(status().isBadRequest());
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<JsonNode> send = () -> {
                barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                return body(client.perform(feedback(url, key, false)).andExpect(status().isOk()).andReturn());
            };
            var first = suggestionWorkers.submit(send);
            var second = suggestionWorkers.submit(send);
            var original = first.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(second.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(original);
            client.perform(feedback(url, key, true)).andExpect(status().isConflict());
            client.perform(feedback(url, key, false).content("{\"reportedStarted\":false,\"sessionId\":12}"))
                    .andExpect(status().isConflict());
            var other = body(client.perform(create(UUID.randomUUID(), INPUT)).andReturn()).path("id").asLong();
            var otherUrl = "/api/focusbuddy/tasks/" + other + "/feedback";
            client.perform(feedback(otherUrl, key, false)).andExpect(status().isConflict());
            client.perform(local(get(otherUrl + "/requests/" + key))).andExpect(status().isNotFound());
            for (int i = 0; i < 20; i++) {
                client.perform(feedback(url, i < 2 ? null : UUID.randomUUID(), true)).andExpect(status().isOk());
            }
            var page = body(client.perform(local(get(url)).param("limit", "20"))
                    .andExpect(header().string("FocusBuddy-Feedback-Keys", "v1")).andReturn());
            assertThat(page.path("items").size()).isEqualTo(20);
            var now = OffsetDateTime.now().withNano(0);
            var counts = context.getBean(TaskEventRepository.class).countSelfReports(userA,
                    new StatisticsRange(now.minusDays(1), now.plusDays(1)));
            assertThat(counts.notStartedCount()).isOne();
            assertThat(counts.startedCount()).isEqualTo(20);
            client.perform(local(post(base + "/cancel"))).andExpect(status().isOk());
            assertThat(body(client.perform(local(get(lookup))).andExpect(status().isOk()).andReturn())).isEqualTo(original);
            assertThat(body(client.perform(feedback(url, key, false)).andExpect(status().isOk()).andReturn())).isEqualTo(original);
            client.perform(feedback(url, UUID.randomUUID(), false)).andExpect(status().isConflict());
        });
        runner(userB).run(context -> {
            var client = mvc(context);
            client.perform(local(get("/api/focusbuddy/tasks/" + task[0] + "/feedback/requests/" + key)))
                    .andExpect(status().isNotFound());
            long own = body(client.perform(create(UUID.randomUUID(), INPUT)).andReturn()).path("id").asLong();
            client.perform(feedback("/api/focusbuddy/tasks/" + own + "/feedback", key, true)).andExpect(status().isOk());
        });
    }

    @Test
    void httpConfirmationReadAndReplayUseTheSameCommittedTaskWithoutStartingATimer() {
        UUID key = UUID.randomUUID();
        runner(userA).run(context -> {
            var client = mvc(context);
            var saved = body(client.perform(create(key, INPUT)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn());
            long id = saved.path("id").asLong();
            assertThat(id).isPositive();
            assertThat(saved.path("title").asText()).isEqualTo("Prepare meeting");
            assertThat(saved.path("steps").size()).isEqualTo(2);
            assertThat(saved.has("userId")).isFalse();
            assertThat(saved.has("requestFingerprint")).isFalse();
            var read = body(client.perform(local(get("/api/focusbuddy/tasks/" + id))).andExpect(status().isOk()).andReturn());
            assertThat(read).isEqualTo(saved);
            assertThat(body(client.perform(create(key, INPUT)).andExpect(status().isOk()).andReturn())).isEqualTo(saved);
            assertThat(count("task", userA)).isEqualTo(1);
            assertThat(count("task_step", userA)).isEqualTo(2);
            assertThat(count("task_event", userA)).isEqualTo(1);
            assertThat(count("focus_session", userA)).isZero();
        });
    }

    @Test
    void differentContentsWithTheSameKeyReturn409WithoutChangingStoredData() {
        UUID key = UUID.randomUUID();
        runner(userA).run(context -> {
            var client = mvc(context);
            var first = body(client.perform(create(key, INPUT)).andExpect(status().isOk()).andReturn());
            client.perform(create(key, INPUT.replace("Prepare meeting", "Different task")))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
            assertThat(body(client.perform(local(get("/api/focusbuddy/tasks/" + first.path("id").asLong())))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(first);
            assertThat(count("task", userA)).isEqualTo(1);
            assertThat(count("task_event", userA)).isEqualTo(1);
        });
    }

    @Test
    void identitiesCannotReadEachOthersTasksOrChooseOwnersAndKeysAreUserScoped() {
        UUID key = UUID.randomUUID();
        long[] ownedId = new long[1];
        runner(userA).run(context -> ownedId[0] = body(mvc(context).perform(create(key, INPUT))
                .andExpect(status().isOk()).andReturn()).path("id").asLong());
        runner(userB).run(context -> {
            var client = mvc(context);
            var foreign = body(client.perform(local(get("/api/focusbuddy/tasks/" + ownedId[0]))).andExpect(status().isNotFound()).andReturn());
            var absent = body(client.perform(local(get("/api/focusbuddy/tasks/" + Long.MAX_VALUE))).andExpect(status().isNotFound()).andReturn());
            assertThat(foreign).isEqualTo(absent);
            var own = body(client.perform(create(key, INPUT).header("X-User-Id", Long.toString(userA)).param("user_id", Long.toString(userA)))
                    .andExpect(status().isOk()).andReturn());
            assertThat(own.path("id").asLong()).isNotEqualTo(ownedId[0]);
            assertThat(jdbc.queryForObject("SELECT user_id FROM " + schema + ".task WHERE id=?", Long.class, own.path("id").asLong())).isEqualTo(userB);
            client.perform(create(UUID.randomUUID(), INPUT.substring(0, INPUT.length() - 1) + ",\"user_id\":" + userA + "}"))
                    .andExpect(status().isBadRequest());
            assertThat(count("task", userB)).isEqualTo(1);
            assertThat(count("task_event", userB)).isEqualTo(1);
        });
    }

    @Test
    void disabledMissingAndNonLocalIdentitiesCannotConfirmTasks() {
        runner(userA).run(context -> {
            var client = mvc(context);
            client.perform(create(UUID.randomUUID(), INPUT).with(request -> { request.setRemoteAddr("192.0.2.10"); return request; }))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
            client.perform(create(UUID.randomUUID(), INPUT).header("X-Forwarded-For", "127.0.0.1"))
                    .andExpect(status().isForbidden());
            client.perform(create(UUID.randomUUID(), INPUT).header("Host", "attacker.invalid")
                            .with(request -> { request.setServerName("attacker.invalid"); return request; }))
                    .andExpect(status().isForbidden());
            jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
            client.perform(create(UUID.randomUUID(), INPUT)).andExpect(status().isForbidden());
            assertThat(count("task", userA)).isZero();
        });
        runner(Long.MAX_VALUE).run(context -> mvc(context).perform(create(UUID.randomUUID(), INPUT)).andExpect(status().isForbidden()));
    }

    @Test
    void realEventFailureReturnsSanitizedErrorRollsBackAndAllowsRetry() {
        UUID key = UUID.randomUUID();
        jdbc.execute("ALTER TABLE " + schema + ".task_event ADD CONSTRAINT reject_http_event CHECK(user_id <> " + userA + ")");
        runner(userA).run(context -> {
            var client = mvc(context);
            try {
                var error = body(client.perform(create(key, INPUT)).andExpect(status().isServiceUnavailable()).andReturn());
                assertThat(error.path("code").asText()).isEqualTo("STORAGE_UNAVAILABLE");
                assertThat(error.toString()).doesNotContain(schema, "reject_http_event", "INSERT", "SQLException");
                assertThat(count("task", userA)).isZero();
                assertThat(count("task_step", userA)).isZero();
                assertThat(count("task_event", userA)).isZero();
            } finally {
                jdbc.execute("ALTER TABLE " + schema + ".task_event DROP CONSTRAINT reject_http_event");
            }
            client.perform(create(key, INPUT)).andExpect(status().isOk());
            assertThat(count("task", userA)).isEqualTo(1);
            assertThat(count("task_event", userA)).isEqualTo(1);
        });
    }

    @Test
    void suggestionDoesNotWriteUntilEditedCandidateIsExplicitlyConfirmed() {
        var calls = new AtomicInteger();
        long[] savedId = new long[1];
        runner(userA, input -> {
            assertThat(input).isEqualTo("Prepare tomorrow's meeting");
            calls.incrementAndGet();
            return SUGGESTION;
        }).run(context -> {
            var client = mvc(context);
            var candidate = body(client.perform(local(post("/api/focusbuddy/task-suggestions"))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"description\":\"Prepare tomorrow's meeting\"}"))
                    .andExpect(status().isOk()).andReturn());
            for (String table : new String[]{"task", "task_step", "task_event", "focus_session"}) {
                assertThat(count(table, userA)).isZero();
            }
            assertThat(candidate.has("id")).isFalse();
            var edited = json.createObjectNode().put("title", "Edited meeting task");
            edited.set("steps", candidate.get("steps"));
            var key = UUID.randomUUID();
            var saved = body(client.perform(create(key, edited.toString())).andExpect(status().isOk()).andReturn());
            savedId[0] = saved.path("id").asLong();
            assertThat(body(client.perform(local(get("/api/focusbuddy/tasks/" + savedId[0])))
                    .andExpect(status().isOk()).andReturn())).isEqualTo(saved);
            assertThat(saved.path("title").asText()).isEqualTo("Edited meeting task");
            client.perform(create(key, edited.toString())).andExpect(status().isOk());
            assertThat(count("task", userA)).isEqualTo(1);
            assertThat(count("task_step", userA)).isEqualTo(2);
            assertThat(count("task_event", userA)).isEqualTo(1);
            assertThat(count("focus_session", userA)).isZero();
            assertThat(calls).hasValue(1);
        });
        runner(userB).run(context -> mvc(context).perform(local(get("/api/focusbuddy/tasks/" + savedId[0])))
                .andExpect(status().isNotFound()));
    }

    @Test
    void modelFailureLeavesNoWritesAndManualConfirmationStillWorks() {
        runner(userA, input -> { throw new IllegalStateException("private upstream detail"); }).run(context -> {
            var client = mvc(context);
            client.perform(local(post("/api/focusbuddy/task-suggestions")).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"description\":\"meeting\"}"))
                    .andExpect(status().isBadGateway()).andExpect(jsonPath("$.code").value("MODEL_UNAVAILABLE"));
            for (String table : new String[]{"task", "task_step", "task_event", "focus_session"}) {
                assertThat(count(table, userA)).isZero();
            }
            client.perform(create(UUID.randomUUID(), INPUT)).andExpect(status().isOk());
            assertThat(count("task", userA)).isEqualTo(1);
            assertThat(count("task_event", userA)).isEqualTo(1);
        });
    }

    @Test
    void realIdentityCheckRefusesDisabledRemoteAndForwardedSuggestionRequestsBeforeModel() {
        var calls = new AtomicInteger();
        TaskSuggestionModel model = input -> { calls.incrementAndGet(); return SUGGESTION; };
        runner(userA, model).run(context -> {
            var client = mvc(context);
            client.perform(local(post("/api/focusbuddy/task-suggestions")).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"description\":\"meeting\"}")
                    .with(request -> { request.setRemoteAddr("192.0.2.4"); return request; }))
                    .andExpect(status().isForbidden());
            client.perform(local(post("/api/focusbuddy/task-suggestions")).contentType(MediaType.APPLICATION_JSON)
                    .header("Forwarded", "for=127.0.0.1").content("{\"description\":\"meeting\"}"))
                    .andExpect(status().isForbidden());
        });
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        runner(userA, model).run(context -> mvc(context).perform(local(post("/api/focusbuddy/task-suggestions"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"description\":\"meeting\"}"))
                .andExpect(status().isForbidden()));
        assertThat(calls).hasValue(0);
        assertThat(count("task", userA)).isZero();
    }

    @Test
    void taskListAggregatesStepCountsPerPageAcrossModesAndIsolatesOwners() {
        runner(userA).run(context -> {
            var client = mvc(context);
            var created = body(client.perform(create(UUID.randomUUID(), INPUT)).andExpect(status().isOk()).andReturn());
            long taskId = created.path("id").asLong();
            long firstStepId = created.path("steps").get(0).path("id").asLong();
            client.perform(local(post("/api/focusbuddy/tasks/" + taskId + "/steps/" + firstStepId + "/complete")))
                    .andExpect(status().isOk());

            for (String url : new String[]{
                    "/api/focusbuddy/tasks",
                    "/api/focusbuddy/tasks?deadlineOrder=asc",
                    "/api/focusbuddy/tasks?sort=custom"}) {
                var list = body(client.perform(local(get(url))).andExpect(status().isOk()).andReturn());
                assertThat(list.path("items")).hasSize(1);
                assertThat(list.path("items").get(0).path("id").asLong()).isEqualTo(taskId);
                assertThat(list.path("items").get(0).path("completedStepCount").asInt()).isEqualTo(1);
                assertThat(list.path("items").get(0).path("totalStepCount").asInt()).isEqualTo(2);
            }
        });
        runner(userB).run(context -> {
            var list = body(mvc(context).perform(local(get("/api/focusbuddy/tasks"))).andExpect(status().isOk()).andReturn());
            assertThat(list.path("items")).isEmpty();
        });
    }

    @AfterAll
    void cleanOnlyThisTestsRandomSchema() {
        suggestionWorkers.shutdownNow();
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, schema)).isZero();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration {
        @Bean
        TaskSuggestionService suggestionService(CurrentUserProvider identity, TaskSuggestionModel model,
                ObjectMapper json, ExecutorService workers) {
            return new TaskSuggestionService(identity, model, json, workers, Duration.ofSeconds(1));
        }
    }
}
