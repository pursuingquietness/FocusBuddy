package com.sharkat.aiagent.focusbuddy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgent;
import com.sharkat.aiagent.focusbuddy.agent.FocusBuddyPromptContext;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.*;
import com.sharkat.aiagent.focusbuddy.tool.FocusBuddyToolConfiguration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real HTTP mappings and business storage, deterministic model only, no full application or remote API. */
@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Phase2MemoryAcceptancePostgresTest {
    private static final Path RECEIPT = Path.of("target/phase2-memory-acceptance/trace.json");
    private static final String API = "/api/focusbuddy";
    private final String schema = "focusbuddy_phase2_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    // Test-side authentication switch only: no request parameter/header can set this identity.
    private final ThreadLocal<Long> owner = new ThreadLocal<>();
    private final List<Map<String, Object>> trace = new ArrayList<>();
    private final Map<String, Object> receipt = new LinkedHashMap<>();
    private final ScriptedModel model = new ScriptedModel();
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private long userA;
    private long userB;

    @BeforeAll
    void createOnlyRandomSchemaAndSyntheticUsers() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"), System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        for (String name : List.of("V001__create_core_tables.sql", "V002__create_user_preference.sql", "V005__task_deadlines.sql")) {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                try {
                    statement.execute(Files.readString(Path.of("src/main/resources/db/focusbuddy", name)).replace("focusbuddy", schema));
                } catch (Exception failure) {
                    statement.execute("ROLLBACK");
                    throw failure;
                }
            }
        }
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Acceptance A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Acceptance B') RETURNING id", Long.class);
        receipt.put("schema", schema);
        receipt.put("user_A", Long.toString(userA));
        receipt.put("user_B", Long.toString(userB));
        receipt.put("model", "deterministic in-process ChatModel, no network");
        receipt.put("status", "INCOMPLETE");
        receipt.put("requests", trace);
    }

    private WebApplicationContextRunner runner() {
        var users = new AppUserRepository(jdbc, schema);
        return new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(WebConfiguration.class, UserPreferenceService.class, TaskHistoryService.class,
                        EvidenceValidationService.class, TaskEventService.class, StatisticsService.class, BusinessDataService.class,
                        FocusSessionService.class, FocusBuddyToolConfiguration.class, UserPreferenceController.class,
                        UserPreferenceExceptionHandler.class, FocusBuddyChatController.class, FocusBuddyChatExceptionHandler.class,
                        TaskController.class, TaskExceptionHandler.class, TaskEventController.class, TaskEventExceptionHandler.class,
                        StatisticsController.class, StatisticsExceptionHandler.class)
                .withBean(CurrentUserProvider.class, () -> () -> users.findById(owner.get()).orElse(null))
                .withBean(AppUserRepository.class, () -> users)
                .withBean(TaskRepository.class, () -> new TaskRepository(jdbc, schema))
                .withBean(FocusSessionRepository.class, () -> new FocusSessionRepository(jdbc, schema))
                .withBean(TaskEventRepository.class, () -> new TaskEventRepository(jdbc, schema, json))
                .withBean(UserPreferenceRepository.class, () -> new UserPreferenceRepository(jdbc, schema))
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withBean(Clock.class, Clock::systemUTC).withBean(ObjectMapper.class, () -> json)
                .withBean(ChatModel.class, () -> model);
    }

    @Test
    void savesReadsAcrossConversationsTracesHistoryAndStopsUsingDeletedPreferences() {
        owner.set(userA);
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            var tools = context.getBean("focusBuddyTools", ToolCallback[].class);
            assertThat(tools).extracting(tool -> tool.getToolDefinition().name())
                    .containsExactly("get_task_status", "create_micro_task", "get_user_preferences", "get_recent_task_records");
            var client = MockMvcBuilders.webAppContextSetup(context).build();
            var aWindow = UUID.randomUUID();
            var aHistoryWindow = UUID.randomUUID();
            var bWindow = UUID.randomUUID();
            receipt.put("A_plain_conversation", aWindow.toString());
            receipt.put("A_history_conversation", aHistoryWindow.toString());
            receipt.put("B_history_conversation", bWindow.toString());

            preference(client, "简短");
            long taskA = task(client, "Acceptance A task");
            long yesA = report(client, taskA, true);
            long noA = report(client, taskA, false);
            perform(client, post(API + "/tasks/" + taskA + "/complete"), 200, "A confirms task completion");
            receipt.put("task_A", Long.toString(taskA));
            receipt.put("A_started_event", Long.toString(yesA));
            receipt.put("A_not_started_event", Long.toString(noA));

            var first = chat(client, aWindow, null, "A_WINDOW_MARKER");
            assertThat(first.path("reply").textValue()).isEqualTo("简短测试建议");
            assertThat(model.facts.path("preferences").get(0).path("value").textValue()).isEqualTo("简短");
            assertThat(first.path("evidence_status").textValue()).isEqualTo("GENERAL_ADVICE");
            chat(client, aWindow, null, "continue A");
            assertThat(model.promptText).contains("A_WINDOW_MARKER");

            owner.set(userB);
            preference(client, "详细");
            long taskB = task(client, "Acceptance B task");
            long noB = report(client, taskB, false);
            receipt.put("task_B", Long.toString(taskB));
            receipt.put("B_not_started_event", Long.toString(noB));
            // Same UUID in the same shared memory instance still belongs to a different trusted user.
            var bSameId = chat(client, aWindow, null, "B_WINDOW_MARKER");
            assertThat(bSameId.path("reply").textValue()).isEqualTo("详细测试建议");
            assertThat(model.promptText).doesNotContain("A_WINDOW_MARKER", "简短测试建议");
            var bHistory = chat(client, bWindow, "study", "B history");
            assertEvidence(bHistory, noB, taskB, false);
            assertThat(model.facts.path("records")).hasSize(1);
            assertThat(model.facts.path("records").get(0).path("event_id").textValue()).isEqualTo(Long.toString(noB));

            owner.set(userA);
            var aHistory = chat(client, aHistoryWindow, "study", "A history");
            assertThat(model.promptText).doesNotContain("A_WINDOW_MARKER", "B_WINDOW_MARKER", "Acceptance B task");
            assertThat(model.facts.path("records")).hasSize(2);
            long cited = Long.parseLong(aHistory.path("evidence_record_ids").get(0).textValue());
            assertThat(cited).isIn(yesA, noA);
            assertEvidence(aHistory, cited, taskA, cited == yesA);
            var detail = perform(client, get(API + "/events/" + cited), 200, "A follows verified reference");
            assertThat(detail.path("event_id").textValue()).isEqualTo(Long.toString(cited));
            assertThat(detail.path("task_id").textValue()).isEqualTo(Long.toString(taskA));
            assertThat(detail.path("event_time").textValue()).isEqualTo(aHistory.path("evidence_records").get(0).path("event_time").textValue());
            assertThat(detail.path("payload").path("reported_started").booleanValue()).isEqualTo(cited == yesA);
            assertThat(detail.toString()).doesNotContain("user_id", "payload_json", "evidence_claims");
            receipt.put("A_verified_event", Long.toString(cited));
            receipt.put("A_verified_detail_path", API + "/events/" + cited);

            model.mode = Mode.TOOLS;
            var viaTools = chat(client, UUID.randomUUID(), null, "Use both read-only tools");
            assertThat(viaTools.path("toolResults")).hasSize(2);
            assertThat(viaTools.path("toolResults").get(0).path("toolName").textValue()).isEqualTo("get_user_preferences");
            assertThat(viaTools.path("toolResults").get(0).path("result").path("preferences").get(0).path("value").textValue()).isEqualTo("简短");
            assertThat(viaTools.path("toolResults").get(1).path("toolName").textValue()).isEqualTo("get_recent_task_records");
            assertThat(viaTools.path("evidence_status").textValue()).isEqualTo("VERIFIED_REFERENCES");
            model.mode = Mode.NORMAL;

            var missing = perform(client, get(API + "/events/" + Long.MAX_VALUE), 404, "missing event");
            assertThat(perform(client, get(API + "/events/" + noB), 404, "A cannot read B event")).isEqualTo(missing);
            model.mode = Mode.FOREIGN_REFERENCE;
            model.forcedEvent = noB;
            model.forcedTask = taskB;
            var rejected = perform(client, chatRequest(aHistoryWindow, "study", "Reject forged owner reference"), 502, "foreign model reference");
            assertThat(rejected.path("code").textValue()).isEqualTo("INVALID_EVIDENCE");
            assertThat(rejected.has("reply") || rejected.has("evidence_records")).isFalse();
            model.mode = Mode.NORMAL;

            preference(client, "详细");
            assertThat(chat(client, aWindow, null, "Changed preference").path("reply").textValue()).isEqualTo("详细测试建议");
            assertThat(model.promptText).doesNotContain("A_WINDOW_MARKER", "简短测试建议");
            perform(client, delete(API + "/preferences").param("key", "reply_style"), 204, "A deletes preference");
            assertThat(perform(client, get(API + "/preferences"), 200, "A preference read after deletion")).isEmpty();
            var afterDelete = chat(client, aWindow, null, "Preference deleted");
            assertThat(afterDelete.path("reply").textValue()).isEqualTo("通用测试建议");
            assertThat(model.facts.path("preferences")).isEmpty();
            assertThat(model.promptText).doesNotContain("详细测试建议", "简短测试建议", "A_WINDOW_MARKER");
            chat(client, UUID.randomUUID(), "study", "New conversation after deletion");
            assertThat(model.facts.path("preferences")).isEmpty();

            var rangeStart = OffsetDateTime.now().minusDays(1).withNano(0).toString();
            var rangeEnd = OffsetDateTime.now().plusDays(1).withNano(0).toString();
            var statsA = perform(client, get(API + "/stats/overview").param("from", rangeStart).param("to", rangeEnd), 200, "A independent statistics");
            assertThat(statsA.path("tasks").path("completed_count").longValue()).isEqualTo(1);
            assertThat(statsA.path("self_reports").path("started_count").longValue()).isEqualTo(1);
            assertThat(statsA.path("self_reports").path("not_started_count").longValue()).isEqualTo(1);
            assertThat(statsA.path("sessions").path("expired_count").longValue()).isZero();
            receipt.put("A_statistics", statsA);

            owner.set(userB);
            assertThat(perform(client, get(API + "/preferences"), 200, "B preference unaffected").get(0).path("value").textValue()).isEqualTo("详细");
            assertThat(perform(client, get(API + "/events/" + cited), 404, "B cannot read A event")).isEqualTo(missing);
            var statsB = perform(client, get(API + "/stats/overview").param("from", rangeStart).param("to", rangeEnd), 200, "B independent statistics");
            assertThat(statsB.path("tasks").path("completed_count").longValue()).isZero();
            assertThat(statsB.path("self_reports").path("started_count").longValue()).isZero();
            assertThat(statsB.path("self_reports").path("not_started_count").longValue()).isEqualTo(1);
            receipt.put("B_statistics", statsB);

            owner.set(userA);
            var emptyHistory = chat(client, UUID.randomUUID(), "empty-category", "No matching history");
            assertThat(model.facts.path("use_generic_start").booleanValue()).isTrue();
            assertThat(model.facts.path("records")).isEmpty();
            assertThat(emptyHistory.path("evidence_record_ids")).isEmpty();
            assertThat(emptyHistory.path("evidence_status").textValue()).isEqualTo("GENERAL_ADVICE");
            model.mode = Mode.DELETE_DURING_MODEL;
            rejected = perform(client, chatRequest(aHistoryWindow, "study", "Source deleted before final validation"), 502, "deleted model reference");
            assertThat(rejected.path("code").textValue()).isEqualTo("INVALID_EVIDENCE");
            perform(client, get(API + "/events/" + model.deletedEvent), 404, "deleted evidence detail");
            model.mode = Mode.NORMAL;
            receipt.put("deleted_during_validation_event", Long.toString(model.deletedEvent));
            receipt.put("model_calls", model.calls);
            receipt.put("status", "PASS");
        });
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.contextPath("/api").header("X-User-Id", owner.get() == userA ? userB : userA).with(servlet -> {
            servlet.setRemoteAddr("127.0.0.1");
            servlet.setLocalAddr("127.0.0.1");
            return servlet;
        });
    }

    private JsonNode perform(MockMvc client, MockHttpServletRequestBuilder request, int expected, String check) throws Exception {
        var result = client.perform(local(request)).andExpect(status().is(expected))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn();
        var response = result.getResponse();
        var bytes = response.getContentAsByteArray();
        JsonNode body = bytes.length == 0 ? json.nullNode() : json.readTree(bytes);
        var item = new LinkedHashMap<String, Object>();
        item.put("user", owner.get() == userA ? "A" : "B");
        item.put("check", check);
        item.put("method", result.getRequest().getMethod());
        item.put("path", result.getRequest().getRequestURI());
        item.put("status", response.getStatus());
        for (String field : List.of("event_id", "task_id", "event_type", "conversationId", "evidence_record_ids", "evidence_status", "code")) {
            if (body.has(field)) item.put(field, body.get(field));
        }
        if (result.getRequest().getRequestURI().endsWith("/feedback") && body.has("id")) item.put("event_id", body.path("id").asText());
        trace.add(item);
        return body;
    }

    private void preference(MockMvc client, String value) throws Exception {
        perform(client, put(API + "/preferences").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("key", "reply_style", "value", value, "source", "USER"))), 200, "save " + value);
    }

    private long task(MockMvc client, String title) throws Exception {
        return perform(client, post(API + "/tasks").header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(json.writeValueAsBytes(Map.of("title", title, "category", "study", "steps", List.of("Open notes", "Read a page")))),
                200, "create synthetic task").path("id").longValue();
    }

    private long report(MockMvc client, long task, boolean started) throws Exception {
        return perform(client, post(API + "/tasks/" + task + "/feedback").contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("reportedStarted", started))), 200, "explicit self report " + started).path("id").longValue();
    }

    private MockHttpServletRequestBuilder chatRequest(UUID conversation, String category, String message) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("message", message);
        body.put("conversationId", conversation.toString());
        if (category != null) body.put("category", category);
        return post(API + "/chat").contentType("application/json").content(json.writeValueAsBytes(body));
    }

    private JsonNode chat(MockMvc client, UUID conversation, String category, String message) throws Exception {
        var result = perform(client, chatRequest(conversation, category, message), 200, "chat " + message);
        assertThat(result.path("conversationId").textValue()).isEqualTo(conversation.toString());
        return result;
    }

    private void assertEvidence(JsonNode response, long event, long task, boolean started) {
        assertThat(response.path("evidence_status").textValue()).isEqualTo("VERIFIED_REFERENCES");
        assertThat(response.path("evidence_record_ids")).hasSize(1);
        assertThat(response.path("evidence_record_ids").get(0).textValue()).isEqualTo(Long.toString(event));
        assertThat(response.path("evidence_records").get(0).path("task_id").longValue()).isEqualTo(task);
        assertThat(response.path("evidence_records").get(0).path("reported_started").booleanValue()).isEqualTo(started);
    }

    private enum Mode { NORMAL, TOOLS, FOREIGN_REFERENCE, DELETE_DURING_MODEL }

    private final class ScriptedModel implements ChatModel {
        private volatile Mode mode = Mode.NORMAL;
        private volatile JsonNode facts;
        private volatile String promptText;
        private long forcedEvent;
        private long forcedTask;
        private long deletedEvent;
        private int calls;

        @Override
        public ChatResponse call(Prompt prompt) {
            try {
                calls++;
                promptText = prompt.getInstructions().stream().map(message -> message.getText() == null ? "" : message.getText()).reduce("", (left, right) -> left + "\n" + right);
                String data = prompt.getInstructions().stream().map(message -> message.getText() == null ? "" : message.getText())
                        .filter(text -> text.startsWith("FOCUSBUDDY_CONTEXT_DATA\n")).findFirst().orElseThrow();
                facts = json.readTree(data.substring("FOCUSBUDDY_CONTEXT_DATA\n".length()));
                JsonNode records = facts.path("records");
                JsonNode preferences = facts.path("preferences");
                if (mode == Mode.TOOLS) {
                    if (!(prompt.getInstructions().getLast() instanceof ToolResponseMessage tools)) {
                        var output = new AssistantMessage("", Map.of(), List.of(
                                new AssistantMessage.ToolCall("prefs", "function", "get_user_preferences", "{}"),
                                new AssistantMessage.ToolCall("history", "function", "get_recent_task_records", "{\"category\":\"study\",\"limit\":3}")));
                        return response(output, "tool_calls");
                    }
                    for (var tool : tools.getResponses()) {
                        var result = json.readTree(tool.responseData());
                        assertThat(result.path("code").textValue()).isEqualTo("OK");
                        if ("get_user_preferences".equals(tool.name())) preferences = result.path("preferences");
                        if ("get_recent_task_records".equals(tool.name())) records = result.path("records");
                    }
                }
                String style = preferences.isEmpty() ? "通用" : preferences.get(0).path("value").textValue();
                var ids = new ArrayList<String>();
                var claims = new ArrayList<Map<String, Object>>();
                if (!records.isEmpty()) {
                    var record = records.get(0);
                    String id = mode == Mode.FOREIGN_REFERENCE ? Long.toString(forcedEvent) : record.path("event_id").textValue();
                    String task = mode == Mode.FOREIGN_REFERENCE ? Long.toString(forcedTask) : record.path("task_id").asText();
                    ids.add(id);
                    claims.add(Map.of("event_id", id, "task_id", task, "reported_started", record.path("reported_started").booleanValue()));
                    if (mode == Mode.DELETE_DURING_MODEL) {
                        deletedEvent = Long.parseLong(id);
                        jdbc.update("DELETE FROM " + schema + ".task_event WHERE id=?", deletedEvent);
                    }
                }
                return response(new AssistantMessage(json.writeValueAsString(Map.of("reply", style + "测试建议",
                        "evidence_record_ids", ids, "evidence_claims", claims))), "stop");
            } catch (Exception failure) {
                throw new IllegalStateException("Offline model fixture failed", failure);
            }
        }
    }

    private static ChatResponse response(AssistantMessage output, String reason) {
        return new ChatResponse(List.of(new Generation(output, ChatGenerationMetadata.builder().finishReason(reason).build())));
    }

    @AfterAll
    void cleanOnlyThisSchemaAndRecordReceipt() throws Exception {
        owner.remove();
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, schema)).isZero();
            receipt.put("schema_removed", true);
        }
        receipt.put("http_requests", trace.size());
        Files.createDirectories(RECEIPT.getParent());
        Files.writeString(RECEIPT, json.writerWithDefaultPrettyPrinter().writeValueAsString(receipt));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfiguration {
        @Bean(destroyMethod = "shutdownNow")
        ExecutorService acceptanceWorkers() { return Executors.newSingleThreadExecutor(); }

        @Bean
        FocusBuddyPromptContext promptContext(UserPreferenceService preferences, TaskHistoryService history, ObjectMapper json) {
            return new FocusBuddyPromptContext(preferences, history, json, 6, 3, 64);
        }

        @Bean
        FocusBuddyAgent acceptanceAgent(ChatModel model, @Qualifier("focusBuddyTools") ToolCallback[] tools,
                CurrentUserProvider identity, ObjectMapper json, ExecutorService workers, FocusBuddyPromptContext context,
                EvidenceValidationService evidence) {
            return new FocusBuddyAgent(model, tools, identity, json, workers, Duration.ofSeconds(25), 3, 4, context, evidence);
        }
    }
}
