package com.sharkat.aiagent.focusbuddy.auth;

import com.sharkat.aiagent.focusbuddy.controller.AccountController;
import com.sharkat.aiagent.focusbuddy.controller.AuthErrors;
import com.sharkat.aiagent.focusbuddy.controller.WeChatController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sharkat.aiagent.focusbuddy.agent.QwenScheduleModel;
import com.sharkat.aiagent.focusbuddy.controller.*;
import com.sharkat.aiagent.focusbuddy.identity.LocalIdentityConfiguration;
import com.sharkat.aiagent.focusbuddy.identity.LocalCurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleService;
import com.sharkat.aiagent.focusbuddy.schedule.ScheduleReminderService;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataConfiguration;
import com.sharkat.aiagent.focusbuddy.service.TaskEventService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import com.sharkat.aiagent.focusbuddy.service.UserPreferenceService;
import com.sharkat.aiagent.focusbuddy.support.FakeScheduleProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.autoconfigure.session.SessionAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_AUTH_IT_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/fb_auth_test")
@ActiveProfiles({"prod", "focusbuddy-dev"})
@SpringBootTest(classes = AuthenticationPostgresTest.Config.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.address=127.0.0.1")
@ExtendWith(OutputCaptureExtension.class)
class AuthenticationPostgresTest {
    static final String SCHEMA = "fb_auth_it_" + UUID.randomUUID().toString().replace("-", "");
    static final String AUTH = "/auth";
    static final String PASSWORD = "initial-pässword-981";
    static DriverManagerDataSource source;
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired CurrentUserProvider currentUser;
    @Autowired QwenScheduleModel scheduleModel;
    @Autowired FixtureClock clock;
    private FakeScheduleProvider feedbackProvider;

    @DynamicPropertySource
    static void isolatedSchema(DynamicPropertyRegistry properties) throws Exception {
        source = new DriverManagerDataSource(System.getenv("FOCUSBUDDY_AUTH_IT_URL"), "fb_auth_test", "");
        var jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("fb_auth_test");
        try (var scripts = Files.list(Path.of("src/main/resources/db/focusbuddy"))) {
            for (var script : scripts.filter(path -> path.getFileName().toString().matches("V00[1-8]__.*\\.sql"))
                    .sorted().toList()) {
                jdbc.execute(Files.readString(script).replace("focusbuddy", SCHEMA));
            }
        }
        properties.add("focusbuddy.database.schema", () -> SCHEMA);
        properties.add("spring.session.jdbc.table-name", () -> SCHEMA + ".spring_session");
    }

    @AfterAll
    static void dropFixtureSchema() {
        if (source != null) new JdbcTemplate(source).execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @BeforeEach
    void resetRequestBudgetsInTheFixture() {
        clock.now = null;
        reset(scheduleModel);
        jdbc.update("DELETE FROM " + SCHEMA + ".auth_rate_limit");
    }

    @AfterEach
    void closeFeedbackProvider() {
        if (feedbackProvider != null) feedbackProvider.close();
    }

    @Test
    void scheduleRemindersUseServerTimeAndSurviveSnoozeEditsAndConcurrentActions() throws Exception {
        var owner = new Browser();
        var outsider = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("reminder_owner", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(outsider.write("POST", AUTH + "/register", credentials("reminder_outsider", PASSWORD)).statusCode()).isEqualTo(204);
        clock.now = Instant.parse("2035-06-12T08:00:00Z");
        var task = createDeadlineTask(owner, """
                {"title":"Morning reminder","steps":["Prepare","Review"]}
                """);
        var secondary = createDeadlineTask(owner, """
                {"title":"Afternoon reminder","steps":["Draft","Read","Publish"]}
                """);
        var cancelled = createDeadlineTask(owner, """
                {"title":"Cancelled reminder","steps":["Open","Review"]}
                """);
        long taskId = task.path("id").asLong();
        long step = task.path("steps").get(0).path("id").asLong();
        long nextStep = task.path("steps").get(1).path("id").asLong();
        long secondId = secondary.path("id").asLong();
        long completedStep = secondary.path("steps").get(0).path("id").asLong();
        long expiredStep = secondary.path("steps").get(1).path("id").asLong();
        long deletedStep = secondary.path("steps").get(2).path("id").asLong();
        long cancelledId = cancelled.path("id").asLong();
        String date = "/schedule/2035-06-12";
        String reminders = "/schedule/reminders";
        var ready = scheduleResponse(scheduleWrite(owner, date, schedule(owner, date), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-06-12T08:00:00Z","endsAt":"2035-06-12T12:00:00Z"}]
                """)));
        var blocks = json.createArrayNode();
        blocks.add(reminderBlock(taskId, step, "09:00", "09:20"));
        blocks.add(reminderBlock(taskId, nextStep, "09:30", "09:40"));
        blocks.add(reminderBlock(secondId, completedStep, "10:00", "10:10"));
        blocks.add(reminderBlock(secondId, expiredStep, "10:30", "10:40"));
        blocks.add(reminderBlock(secondId, deletedStep, "10:45", "10:55"));
        var cancelledBlock = reminderBlock(cancelledId, cancelled.path("steps").get(0).path("id").asLong(), "11:00", "11:10");
        blocks.add(cancelledBlock);
        scheduleResponse(scheduleWrite(owner, date, ready, "CONFIRM", "blocks", blocks));

        assertThat(scheduleResponse(owner.get(reminders)).path("leadMinutes").asInt()).isZero();
        clock.now = Instant.parse("2035-06-12T08:59:59Z");
        assertThat(scheduleResponse(owner.get(reminders)).path("due").isNull()).isTrue();
        clock.now = clock.now.plusSeconds(1);
        var due = scheduleResponse(owner.get(reminders)).path("due");
        assertThat(due.path("taskId").asLong()).isEqualTo(taskId);
        assertThat(due.path("stepId").asLong()).isEqualTo(step);
        assertThat(due.path("taskTitle").asText()).isEqualTo("Morning reminder");
        assertThat(due.path("stepTitle").asText()).isEqualTo("Prepare");
        assertThat(due.path("startsAt").asText()).isEqualTo("2035-06-12T09:00:00Z");
        assertThat(scheduleResponse(owner.get(reminders)).path("due")).isEqualTo(due);
        String reminder = reminders + "/" + due.path("id").asLong();
        var snooze = "{\"action\":\"SNOOZE\",\"version\":0,\"minutes\":5}";
        assertThat(outsider.write("POST", reminder, snooze).statusCode()).isEqualTo(409);
        assertThat(scheduleResponse(owner.write("POST", reminder, snooze)).path("due").isNull()).isTrue();
        assertThat(owner.write("POST", reminder, snooze).statusCode()).isEqualTo(409);
        assertThat(owner.write("POST", AUTH + "/logout", null).statusCode()).isEqualTo(204);
        assertThat(owner.write("POST", AUTH + "/login", credentials("reminder_owner", PASSWORD)).statusCode()).isEqualTo(204);
        clock.now = clock.now.plusSeconds(299);
        assertThat(scheduleResponse(owner.get(reminders)).path("due").isNull()).isTrue();
        clock.now = clock.now.plusSeconds(1);
        var afterSnooze = scheduleResponse(owner.get(reminders)).path("due");
        assertThat(afterSnooze.path("id")).isEqualTo(due.path("id"));
        assertThat(afterSnooze.path("dueAt").asText()).isEqualTo("2035-06-12T09:05:00Z");
        assertThat(owner.write("POST", reminder, "{\"action\":\"OPEN\",\"version\":1}").statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".focus_session WHERE task_id=?",
                Integer.class, taskId)).isZero();
        assertThat(scheduleResponse(owner.write("PUT", reminders + "/lead", "{\"minutes\":5}"))
                .path("leadMinutes").asInt()).isEqualTo(5);

        blocks.set(1, reminderBlock(taskId, nextStep, "09:35", "09:45"));
        scheduleResponse(scheduleWrite(owner, date, schedule(owner, date), "CONFIRM", "blocks", blocks));
        clock.now = Instant.parse("2035-06-12T09:25:00Z");
        assertThat(scheduleResponse(owner.get(reminders)).path("due").isNull()).isTrue();
        clock.now = Instant.parse("2035-06-12T09:30:00Z");
        var moved = scheduleResponse(owner.get(reminders)).path("due");
        assertThat(moved.path("startsAt").asText()).isEqualTo("2035-06-12T09:35:00Z");
        blocks.set(1, reminderBlock(taskId, nextStep, "09:35", "09:50"));
        scheduleResponse(scheduleWrite(owner, date, schedule(owner, date), "CONFIRM", "blocks", blocks));
        assertThat(scheduleResponse(owner.get(reminders)).path("due").path("id")).isEqualTo(moved.path("id"));
        var secondTab = new Browser();
        secondTab.cookie = owner.cookie;
        String movedUrl = reminders + "/" + moved.path("id").asLong();
        String skip = "{\"action\":\"SKIP\",\"version\":0}";
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> owner.write("POST", movedUrl, skip).statusCode());
            var second = pool.submit(() -> secondTab.write("POST", movedUrl, skip).statusCode());
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(json.readTree(owner.get("/tasks/" + taskId).body()).path("steps").get(1).path("status").asText())
                .isEqualTo("TODO");
        blocks.remove(4);
        scheduleResponse(scheduleWrite(owner, date, schedule(owner, date), "CONFIRM", "blocks", blocks));
        assertThat(owner.write("POST", "/tasks/" + secondId + "/steps/" + completedStep + "/complete", null)
                .statusCode()).isEqualTo(200);
        assertThat(owner.write("POST", "/tasks/" + cancelledId + "/cancel", null).statusCode()).isEqualTo(200);
        clock.now = Instant.parse("2035-06-12T09:55:00Z");
        assertThat(scheduleResponse(owner.get(reminders)).path("due").isNull()).isTrue();
        clock.now = Instant.parse("2035-06-12T11:00:00Z");
        assertThat(scheduleResponse(owner.get(reminders)).path("due").isNull()).isTrue();
    }

    private ObjectNode reminderBlock(long taskId, long stepId, String starts, String ends) {
        var block = json.createObjectNode().put("startsAt", "2035-06-12T" + starts + ":00Z")
                .put("endsAt", "2035-06-12T" + ends + ":00Z").put("manual", true);
        block.putObject("ref").put("taskId", taskId).put("stepId", stepId);
        return block;
    }

    static class FixtureClock extends Clock {
        volatile Instant now;
        @Override public Instant instant() { return now == null ? Instant.now() : now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }

    @Test
    void scheduleFollowsBothSavedOrdersValidatesModelAndKeepsConfirmedPlanUntilAccepted() throws Exception {
        var owner = new Browser();
        var other = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_owner", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(other.write("POST", AUTH + "/register", credentials("schedule_other", PASSWORD)).statusCode()).isEqualTo(204);
        var task = createDeadlineTask(owner, """
                {"title":"Prepare talk","steps":["Draft outline","Choose examples"]}
                """);
        var second = createDeadlineTask(owner, """
                {"title":"Publish agenda","steps":["Write","Review"]}
                """);
        long taskId = task.path("id").asLong();
        long stepId = task.path("steps").get(1).path("id").asLong();
        long secondId = second.path("id").asLong();
        for (String scope : new String[]{"task", "step"}) {
            assertThat(owner.write("PUT", "/preferences",
                    "{\"key\":\"" + scope + "_order_mode\",\"value\":\"custom\",\"source\":\"USER\"}").statusCode()).isEqualTo(200);
        }
        String path = "/schedule/2035-01-01";
        var initial = schedule(owner, path);
        var windows = json.readTree("""
                [{"startsAt":"2035-01-01T09:00:00Z","endsAt":"2035-01-01T12:00:00Z"}]
                """);
        var ready = scheduleResponse(scheduleWrite(owner, path, initial, "WINDOWS", "windows", windows));
        when(scheduleModel.generate(anyString(), anyString())).thenReturn(modelResponse("""
                {"blocks":[{"taskId":999999,"stepId":null,"startsAt":"2035-01-01T09:00:00Z",
                "endsAt":"2035-01-01T09:25:00Z"}]}
                """));
        var drafted = scheduleResponse(scheduleWrite(owner, path, ready, "GENERATE", "ai", json.getNodeFactory().booleanNode(true)));
        assertThat(drafted.path("draft").path("source").asText()).isEqualTo("RULES");
        assertThat(drafted.path("draft").path("blocks").get(0).path("ref").path("taskId").asLong()).isEqualTo(taskId);
        assertThat(drafted.path("confirmed").size()).isZero();
        var otherDay = scheduleResponse(scheduleWrite(other, path, schedule(other, path), "WINDOWS", "windows", windows));
        assertThat(scheduleWrite(other, path, otherDay, "EDIT", "blocks",
                drafted.path("draft").path("blocks")).statusCode()).isEqualTo(400);

        long version = json.readTree(owner.get("/tasks?sort=custom").body()).path("orderVersion").asLong();
        assertThat(owner.write("PUT", "/tasks/order", """
                {"version":%d,"action":"MOVE","id":%d,"direction":-1}
                """.formatted(version, secondId)).statusCode()).isEqualTo(200);
        assertThat(owner.write("PUT", "/tasks/" + taskId + "/step-order", """
                {"version":0,"action":"FLEXIBLE","links":[1]}
                """).statusCode()).isEqualTo(200);
        assertThat(owner.write("PUT", "/tasks/" + taskId + "/step-order", """
                {"version":1,"action":"MOVE","id":%d,"direction":-1}
                """.formatted(stepId)).statusCode()).isEqualTo(200);
        assertThat(owner.write("PUT", "/tasks/order", """
                {"version":%d,"action":"SHUFFLE"}
                """.formatted(version + 1)).statusCode()).isEqualTo(200);
        assertThat(owner.write("PUT", "/tasks/" + taskId + "/step-order", """
                {"version":2,"action":"SHUFFLE"}
                """).statusCode()).isEqualTo(200);
        for (String scope : new String[]{"task", "step"}) {
            assertThat(owner.write("PUT", "/preferences",
                    "{\"key\":\"" + scope + "_order_mode\",\"value\":\"random\",\"source\":\"USER\"}").statusCode()).isEqualTo(200);
        }
        var random = schedule(owner, path).path("draft").path("blocks");
        var taskRanks = json.readTree(owner.get("/tasks?sort=random").body()).path("items");
        var stepRanks = json.readTree(owner.get("/tasks/" + taskId + "/step-order").body()).path("randomIds");
        assertThat(random.get(0).path("ref").path("taskId")).isEqualTo(taskRanks.get(0).path("id"));
        int firstStepIndex = random.get(0).path("ref").path("taskId").asLong() == taskId ? 0 : 2;
        assertThat(random.get(firstStepIndex).path("ref").path("stepId")).isEqualTo(stepRanks.get(0));
        for (String scope : new String[]{"task", "step"}) {
            assertThat(owner.write("PUT", "/preferences",
                    "{\"key\":\"" + scope + "_order_mode\",\"value\":\"custom\",\"source\":\"USER\"}").statusCode()).isEqualTo(200);
        }
        var reordered = schedule(owner, path);
        var blocks = reordered.path("draft").path("blocks");
        assertThat(blocks.get(0).path("ref").path("taskId").asLong()).isEqualTo(secondId);
        assertThat(blocks.get(2).path("ref").path("stepId").asLong()).isEqualTo(stepId);
        assertThat(scheduleWrite(owner, path, drafted, "CONFIRM", "blocks",
                drafted.path("draft").path("blocks")).statusCode()).isEqualTo(409);

        var modelResponse = json.createObjectNode();
        var modelBlocks = modelResponse.putArray("blocks");
        for (var block : blocks) {
            var proposed = modelBlocks.addObject();
            proposed.set("taskId", block.path("ref").path("taskId"));
            proposed.set("stepId", block.path("ref").path("stepId"));
            proposed.set("startsAt", block.path("startsAt"));
            proposed.set("endsAt", block.path("endsAt"));
        }
        modelBlocks.addObject().putNull("taskId").putNull("stepId")
                .put("startsAt", "2035-01-01T10:00:00Z").put("endsAt", "2035-01-01T10:05:00Z");
        when(scheduleModel.generate(anyString(), anyString())).thenReturn(modelResponse(modelResponse.toString()));
        var ai = scheduleResponse(scheduleWrite(owner, path, reordered, "GENERATE", "ai", json.getNodeFactory().booleanNode(true)));
        assertThat(ai.path("draft").path("source").asText()).isEqualTo("QWEN");
        assertThat(ai.path("confirmed").size()).isZero();
        var confirmed = scheduleResponse(scheduleWrite(owner, path, ai, "CONFIRM", "blocks", ai.path("draft").path("blocks")));
        assertThat(confirmed.path("confirmed").size()).isEqualTo(5);
        assertThat(owner.write("PUT", path + "/estimate?zone=UTC", """
                {"ref":{"taskId":%d,"stepId":%d},"minutes":22,"previousMinutes":null}
                """.formatted(taskId, stepId)).statusCode()).isEqualTo(200);
        var preview = schedule(owner, path);
        assertThat(preview.path("confirmed")).isEqualTo(confirmed.path("confirmed"));
        assertThat(preview.path("update").path("blocks")).isNotEqualTo(confirmed.path("confirmed"));
        var kept = scheduleResponse(scheduleWrite(owner, path, preview, "REJECT_UPDATE", null, null));
        assertThat(kept.path("update").isNull()).isTrue();
        assertThat(owner.write("PUT", "/tasks/" + taskId + "/deadline", """
                {"deadlineAt":"2035-01-01T09:25:00Z"}
                """).statusCode()).isEqualTo(200);
        var newPreview = schedule(owner, path);
        assertThat(newPreview.path("unplanned").size()).isEqualTo(2);
        assertThat(newPreview.path("conflicts").size()).isEqualTo(2);
        var accepted = scheduleResponse(scheduleWrite(owner, path, newPreview, "CONFIRM", "blocks",
                newPreview.path("update").path("blocks")));
        assertThat(accepted.path("confirmed").size()).isEqualTo(2);
        assertThat(owner.write("POST", AUTH + "/logout", null).statusCode()).isEqualTo(204);
        assertThat(owner.get(path + "?zone=UTC").statusCode()).isEqualTo(401);
        assertThat(owner.write("POST", AUTH + "/login", credentials("schedule_owner", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(schedule(owner, path).path("confirmed")).isEqualTo(accepted.path("confirmed"));
        assertThat(schedule(other, path).path("confirmed").size()).isZero();
    }

    @Test
    void scheduleRejectsOvernightConflictsAndStaleConcurrentEdits() throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_overnight", PASSWORD)).statusCode()).isEqualTo(204);
        String first = "/schedule/2035-04-01";
        var overnight = json.readTree("""
                [{"startsAt":"2035-04-01T23:00:00Z","endsAt":"2035-04-02T03:00:00Z"}]
                """);
        var day = scheduleResponse(scheduleWrite(owner, first, schedule(owner, first), "WINDOWS", "windows", overnight));
        var rest = json.readTree("""
                [{"ref":null,"startsAt":"2035-04-01T23:30:00Z","endsAt":"2035-04-02T01:00:00Z","manual":true}]
                """);
        var manual = scheduleResponse(scheduleWrite(owner, first, day, "EDIT", "blocks", rest));
        var shortened = scheduleResponse(scheduleWrite(owner, first, manual, "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-04-01T23:00:00Z","endsAt":"2035-04-02T00:00:00Z"}]
                """)));
        assertThat(shortened.path("draft").path("blocks")).isEqualTo(rest);
        assertThat(shortened.path("update").path("blocks").size()).isZero();
        assertThat(shortened.path("conflicts").get(0).path("reason").asText()).isEqualTo("OUTSIDE_WINDOWS");
        var rejected = scheduleResponse(scheduleWrite(owner, first, shortened, "REJECT_UPDATE", null, null));
        assertThat(rejected.path("draft").path("blocks")).isEqualTo(rest);
        assertThat(rejected.path("update").isNull()).isTrue();
        var restored = scheduleResponse(scheduleWrite(owner, first, rejected, "WINDOWS", "windows", overnight));
        var confirmed = scheduleResponse(scheduleWrite(owner, first, restored, "CONFIRM", "blocks", rest));
        assertThat(confirmed.path("confirmed")).isEqualTo(rest);

        String next = "/schedule/2035-04-02";
        var nextWindows = json.readTree("""
                [{"startsAt":"2035-04-02T00:00:00Z","endsAt":"2035-04-02T03:00:00Z"}]
                """);
        var before = schedule(owner, next);
        var otherTab = new Browser();
        otherTab.cookie = owner.cookie;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> scheduleWrite(owner, next, before, "WINDOWS", "windows", nextWindows).statusCode());
            var two = pool.submit(() -> scheduleWrite(otherTab, next, before, "WINDOWS", "windows", nextWindows).statusCode());
            assertThat(java.util.List.of(one.get(), two.get())).containsExactlyInAnyOrder(200, 409);
        }
        var fresh = schedule(owner, next);
        assertThat(fresh.path("carryovers")).isEqualTo(rest);
        assertThat(scheduleWrite(owner, next, fresh, "EDIT", "blocks", json.readTree("""
                [{"ref":null,"startsAt":"2035-04-02T00:30:00Z","endsAt":"2035-04-02T02:00:00Z","manual":true}]
                """)).statusCode()).isEqualTo(400);
    }

    @Test
    void scheduleCannotMoveOrDeleteABlockDuringItsFocusSession() throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_focus", PASSWORD)).statusCode()).isEqualTo(204);
        var task = createDeadlineTask(owner, """
                {"title":"Focus item","steps":["Prepare","Continue"]}
                """);
        long taskId = task.path("id").asLong();
        long stepId = task.path("steps").get(0).path("id").asLong();
        var start = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(300);
        var end = start.plusSeconds(600);
        String path = "/schedule/" + start.atOffset(ZoneOffset.UTC).toLocalDate();
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows",
                json.readTree("""
                        [{"startsAt":"%s","endsAt":"%s"}]
                        """.formatted(start, end))));
        var original = json.readTree("""
                [{"ref":{"taskId":%d,"stepId":%d},"startsAt":"%s","endsAt":"%s","manual":true}]
                """.formatted(taskId, stepId, start, end));
        scheduleResponse(scheduleWrite(owner, path, ready, "CONFIRM", "blocks", original));
        assertThat(owner.write("POST", "/tasks/" + taskId + "/sessions",
                "{\"stepId\":" + stepId + ",\"durationSeconds\":1200}").statusCode()).isEqualTo(200);
        var active = schedule(owner, path);
        assertThat(active.path("locked")).isEqualTo(original);
        assertThat(scheduleWrite(owner, path, active, "CONFIRM", "blocks", json.createArrayNode()).statusCode()).isEqualTo(400);
        assertThat(schedule(owner, path).path("confirmed")).isEqualTo(original);
    }

    private JsonNode schedule(Browser browser, String path) throws Exception {
        return scheduleResponse(browser.get(path + "?zone=UTC"));
    }

    private static QwenScheduleModel.Result modelResponse(String output) {
        return new QwenScheduleModel.Result(output, QwenScheduleModel.Status.RESPONSE_RECEIVED, true);
    }

    @Test
    void scheduleSkipsModelOutsideCandidateAndWindowGates(CapturedOutput logs) throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_gates", PASSWORD)).statusCode()).isEqualTo(204);
        String path = "/schedule/2035-08-03";
        var ai = json.getNodeFactory().booleanNode(true);
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-08-03T09:00:00Z","endsAt":"2035-08-03T18:00:00Z"}]
                """)));
        var empty = scheduleResponse(scheduleWrite(owner, path, ready, "GENERATE", "ai", ai));
        assertThat(empty.path("draft").path("blocks")).isEmpty();
        for (int task = 0; task < 8; task++) {
            createDeadlineTask(owner, """
                    {"title":"Work %d","steps":["Open","Read","Draft","Check","File"]}
                    """.formatted(task));
        }
        String noWindows = "/schedule/2035-08-04";
        var withoutWindows = scheduleResponse(scheduleWrite(owner, noWindows, schedule(owner, noWindows), "GENERATE", "ai", ai));
        assertThat(withoutWindows.path("draft").path("source").asText()).isEqualTo("RULES");
        when(scheduleModel.generate(anyString(), anyString())).thenReturn(modelResponse("{\"blocks\":[]}"));
        var atLimit = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "GENERATE", "ai", ai));
        assertThat(atLimit.path("draft").path("blocks").size()).isEqualTo(40);
        createDeadlineTask(owner, """
                {"title":"Beyond threshold","steps":["Start","Finish"]}
                """);
        var overLimit = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "GENERATE", "ai", ai));
        assertThat(overLimit.path("draft").path("source").asText()).isEqualTo("RULES");
        assertThat(overLimit.path("draft").path("blocks").size()).isEqualTo(42);
        verify(scheduleModel, times(1)).generate(anyString(), anyString());
        assertThat(logs.getAll()).contains("modelStatus=NO_ITEMS", "modelStatus=NO_WINDOWS", "modelStatus=ITEM_LIMIT");
    }

    @Test
    void scheduleRejectsHardModelViolationsAndKeepsConfirmedPlan(CapturedOutput logs) throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_hard_constraints", PASSWORD)).statusCode())
                .isEqualTo(204);
        clock.now = Instant.parse("2035-08-05T08:00:00Z");
        String path = "/schedule/2035-08-05";
        var task = createDeadlineTask(owner, """
                {"title":"Prepare notes","deadlineAt":"2035-08-05T09:40:00Z","steps":["Open notes","Review notes"]}
                """);
        long taskId = task.path("id").asLong();
        long first = task.path("steps").get(0).path("id").asLong();
        long second = task.path("steps").get(1).path("id").asLong();
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-08-05T09:00:00Z","endsAt":"2035-08-05T10:00:00Z"}]
                """)));
        var rest = json.readTree("""
                [{"ref":null,"startsAt":"2035-08-05T09:10:00Z","endsAt":"2035-08-05T09:20:00Z"}]
                """);
        var state = scheduleResponse(scheduleWrite(owner, path, ready, "CONFIRM", "blocks", rest));
        var confirmed = state.path("confirmed");
        assertThat(confirmed.size()).isEqualTo(1);
        var ai = json.getNodeFactory().booleanNode(true);
        var rule = scheduleResponse(scheduleWrite(owner, path, state, "GENERATE", "ai", json.getNodeFactory().booleanNode(false)));
        var ruleBlocks = rule.path("draft").path("blocks");
        assertThat(ruleBlocks.size()).isEqualTo(3);
        assertThat(ruleBlocks.get(0).path("ref").path("stepId").asLong()).isEqualTo(first);
        assertThat(ruleBlocks.get(1)).isEqualTo(confirmed.get(0));
        assertThat(ruleBlocks.get(2).path("ref").path("stepId").asLong()).isEqualTo(second);
        state = rule;

        for (var status : List.of(QwenScheduleModel.Status.AI_DISABLED, QwenScheduleModel.Status.API_KEY_MISSING,
                QwenScheduleModel.Status.MODEL_REQUEST_FAILED, QwenScheduleModel.Status.MODEL_RESPONSE_INVALID)) {
            boolean started = status.name().startsWith("MODEL_");
            when(scheduleModel.generate(anyString(), anyString())).thenReturn(new QwenScheduleModel.Result(null, status, started));
            int logStart = logs.getAll().length();
            state = scheduleResponse(scheduleWrite(owner, path, state, "GENERATE", "ai", ai));
            assertThat(state.path("draft").path("source").asText()).as(status.name()).isEqualTo("RULES");
            assertThat(state.path("draft").path("blocks")).isEqualTo(ruleBlocks);
            assertThat(state.path("confirmed")).isEqualTo(confirmed);
            String outcome = started ? "RULES_FALLBACK" : "MODEL_SKIPPED";
            assertThat(logs.getAll().substring(logStart)).contains("status=" + outcome + " phase=COMPLETE modelStatus=" + status);
        }

        var start = scheduleModelBlock(taskId, first, "00", "10");
        var end = scheduleModelBlock(taskId, second, "20", "30");
        var wrongType = start.deepCopy().put("stepId", Long.toString(first));
        var failures = List.of(
                new ScheduleModelProbe("field type", wrongType, end, "FIELD_VALIDATION_FAILED"),
                new ScheduleModelProbe("unknown step", start.deepCopy().put("stepId", Long.MAX_VALUE), end, "SCHEDULE_CONSTRAINT_REJECTED"),
                new ScheduleModelProbe("outside availability", start.deepCopy().put("startsAt", "2035-08-05T08:50:00Z")
                        .put("endsAt", "2035-08-05T09:00:00Z"), end, "SCHEDULE_CONSTRAINT_REJECTED"),
                new ScheduleModelProbe("overlap with confirmed block", scheduleModelBlock(taskId, first, "10", "20"), end,
                        "SCHEDULE_CONSTRAINT_REJECTED"),
                new ScheduleModelProbe("reversed steps", scheduleModelBlock(taskId, second, "00", "10"),
                        scheduleModelBlock(taskId, first, "20", "30"), "SCHEDULE_CONSTRAINT_REJECTED"),
                new ScheduleModelProbe("repeated step", start, scheduleModelBlock(taskId, first, "20", "30"), "SCHEDULE_CONSTRAINT_REJECTED"),
                new ScheduleModelProbe("after deadline", start, scheduleModelBlock(taskId, second, "40", "50"), "SCHEDULE_CONSTRAINT_REJECTED")
        );
        for (var probe : failures) {
            when(scheduleModel.generate(anyString(), anyString())).thenReturn(modelResponse(scheduleProposal(probe.first(), probe.second())));
            int logStart = logs.getAll().length();
            state = scheduleResponse(scheduleWrite(owner, path, state, "GENERATE", "ai", ai));
            assertThat(state.path("draft").path("source").asText()).as(probe.name()).isEqualTo("RULES");
            assertThat(state.path("draft").path("blocks")).as(probe.name()).isEqualTo(ruleBlocks);
            assertThat(state.path("confirmed")).as(probe.name()).isEqualTo(confirmed);
            assertThat(logs.getAll().substring(logStart)).contains("modelStatus=RESPONSE_RECEIVED validation=" + probe.validation());
        }

        when(scheduleModel.generate(anyString(), anyString())).thenReturn(modelResponse(scheduleProposal(
                scheduleModelBlock(taskId, first, "20", "30"), scheduleModelBlock(taskId, second, "30", "40"))));
        var legal = scheduleResponse(scheduleWrite(owner, path, state, "GENERATE", "ai", ai));
        assertThat(legal.path("draft").path("source").asText()).isEqualTo("QWEN");
        assertThat(legal.path("confirmed")).isEqualTo(confirmed);
        var legalBlocks = legal.path("draft").path("blocks");
        assertThat(legalBlocks.size()).isEqualTo(3);
        assertThat(legalBlocks.get(0)).isEqualTo(confirmed.get(0));
        assertThat(legalBlocks.get(1).path("startsAt").asText()).isEqualTo("2035-08-05T09:20:00Z");
        assertThat(legalBlocks.get(2).path("endsAt").asText()).isEqualTo("2035-08-05T09:40:00Z");
        verify(scheduleModel, times(12)).generate(anyString(), anyString());
    }

    private ObjectNode scheduleModelBlock(long task, long step, String start, String end) {
        return json.createObjectNode().put("taskId", task).put("stepId", step)
                .put("startsAt", "2035-08-05T09:" + start + ":00Z").put("endsAt", "2035-08-05T09:" + end + ":00Z");
    }

    private String scheduleProposal(ObjectNode first, ObjectNode second) {
        var proposal = json.createObjectNode();
        proposal.putArray("blocks").add(first).add(second);
        return proposal.toString();
    }

    private record ScheduleModelProbe(String name, ObjectNode first, ObjectNode second, String validation) { }

    @Test
    void scheduleHonorsTaskDeadlinesWithoutResortingStepsAndReportsUnplanned() throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_deadline_order", PASSWORD)).statusCode())
                .isEqualTo(204);
        clock.now = Instant.parse("2035-08-06T08:00:00Z");
        var late = createDeadlineTask(owner, """
                {"title":"Late","deadlineAt":"2035-08-06T10:00:00Z","steps":["Open","Review"]}
                """);
        var early = createDeadlineTask(owner, """
                {"title":"Early","deadlineAt":"2035-08-06T09:25:00Z","steps":["Prepare","File"],
                 "stepDeadlines":["2035-08-06T09:50:00Z","2035-08-06T09:12:00Z"]}
                """);
        var terminal = createDeadlineTask(owner, """
                {"title":"Closed","deadlineAt":"2035-08-06T09:15:00Z","steps":["Open","Review"]}
                """);
        assertThat(owner.write("POST", "/tasks/" + terminal.path("id").asLong() + "/cancel", null).statusCode()).isEqualTo(200);
        var completed = createDeadlineTask(owner, """
                {"title":"Done","deadlineAt":"2035-08-06T09:16:00Z","steps":["Open","Review"]}
                """);
        assertThat(owner.write("POST", "/tasks/" + completed.path("id").asLong() + "/complete", null).statusCode()).isEqualTo(200);
        String path = "/schedule/2035-08-06";
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-08-06T09:00:00Z","endsAt":"2035-08-06T09:25:00Z"}]
                """)));
        var generated = scheduleResponse(scheduleWrite(owner, path, ready, "GENERATE", null, null));
        assertThat(generated.path("draft").path("source").asText()).isEqualTo("RULES");
        var tasks = generated.path("tasks");
        assertThat(tasks.size()).isEqualTo(2);
        assertThat(tasks.get(0).path("task").path("minutes").asInt()).isEqualTo(25);
        assertThat(tasks.get(0).path("steps").get(0).path("deadline").asText()).isEqualTo("2035-08-06T09:25:00Z");
        assertThat(tasks.get(0).path("steps").get(0).path("minutes").asInt()).isEqualTo(10);
        var blocks = generated.path("draft").path("blocks");
        assertThat(blocks.size()).isEqualTo(2);
        assertThat(blocks.get(0).path("ref").path("stepId")).isEqualTo(early.path("steps").get(0).path("id"));
        assertThat(blocks.get(1).path("ref").path("stepId")).isEqualTo(late.path("steps").get(0).path("id"));
        assertThat(blocks.get(0).path("startsAt").asText()).isEqualTo("2035-08-06T09:00:00Z");
        assertThat(blocks.get(1).path("startsAt").asText()).isEqualTo("2035-08-06T09:10:00Z");
        var unplanned = generated.path("unplanned");
        assertThat(unplanned.size()).isEqualTo(2);
        assertThat(unplanned.get(0).path("ref").path("stepId")).isEqualTo(early.path("steps").get(1).path("id"));
        assertThat(unplanned.get(0).path("reason").asText()).isEqualTo("NO_TIME_OR_ORDER");
        assertThat(unplanned.get(1).path("ref").path("stepId")).isEqualTo(late.path("steps").get(1).path("id"));
        assertThat(unplanned.get(1).path("reason").asText()).isEqualTo("NO_TIME_OR_ORDER");
    }

    @Test
    void scheduleReportsDistinctFallbackReasonsAndStillReturnsRuleDrafts(CapturedOutput logs) throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_model_logs", PASSWORD)).statusCode()).isEqualTo(204);
        createDeadlineTask(owner, """
                {"title":"private-schedule-title","steps":["Prepare","Review"]}
                """);
        String path = "/schedule/2035-08-01";
        var state = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-08-01T09:00:00Z","endsAt":"2035-08-01T11:00:00Z"}]
                """)));
        var ai = json.getNodeFactory().booleanNode(true);
        var fallbackCases = List.of(
                new QwenScheduleModel.Result(null, QwenScheduleModel.Status.MODEL_TIMEOUT, true),
                new QwenScheduleModel.Result(null, QwenScheduleModel.Status.MODEL_BUSY, false),
                modelResponse("{\"private-provider-text\":"),
                modelResponse("{\"blocks\":[{}]}"),
                modelResponse("{\"blocks\":[]}"));
        for (var result : fallbackCases) {
            when(scheduleModel.generate(anyString(), anyString())).thenReturn(result);
            state = scheduleResponse(scheduleWrite(owner, path, state, "GENERATE", "ai", ai));
            assertThat(state.path("draft").path("source").asText()).isEqualTo("RULES");
            assertThat(state.path("draft").path("blocks").size()).isEqualTo(2);
            assertThat(state.path("confirmed").isEmpty()).isTrue();
        }
        state = scheduleResponse(scheduleWrite(owner, path, state, "GENERATE", "ai", json.getNodeFactory().booleanNode(false)));
        assertThat(state.path("draft").path("source").asText()).isEqualTo("RULES");
        assertThat(logs.getAll())
                .contains("status=RULES_FALLBACK phase=COMPLETE modelStatus=MODEL_TIMEOUT validation=NOT_RUN")
                .contains("status=RULES_FALLBACK phase=COMPLETE modelStatus=MODEL_BUSY validation=NOT_RUN")
                .contains("modelStatus=RESPONSE_RECEIVED validation=JSON_PARSE_FAILED")
                .contains("modelStatus=RESPONSE_RECEIVED validation=FIELD_VALIDATION_FAILED")
                .contains("modelStatus=RESPONSE_RECEIVED validation=SCHEDULE_CONSTRAINT_REJECTED")
                .contains("status=MODEL_SKIPPED phase=COMPLETE modelStatus=AI_NOT_REQUESTED")
                .doesNotContain("private-provider-text", "private-schedule-title", PASSWORD);
    }

    @Test
    void scheduleReportsTwoModelCallsBeforeOneVersionConflict(CapturedOutput logs) throws Exception {
        var owner = new Browser();
        var otherTab = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_model_race", PASSWORD)).statusCode()).isEqualTo(204);
        otherTab.cookie = owner.cookie;
        createDeadlineTask(owner, """
                {"title":"Plan","steps":["Prepare","Review"]}
                """);
        String path = "/schedule/2035-08-02";
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-08-02T09:00:00Z","endsAt":"2035-08-02T11:00:00Z"}]
                """)));
        var bothCalled = new CountDownLatch(2);
        when(scheduleModel.generate(anyString(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            bothCalled.countDown();
            assertThat(bothCalled.await(5, TimeUnit.SECONDS)).isTrue();
            return modelResponse("{\"blocks\":[]}");
        });

        var ai = json.getNodeFactory().booleanNode(true);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> scheduleWrite(owner, path, ready, "GENERATE", "ai", ai).statusCode());
            var second = pool.submit(() -> scheduleWrite(otherTab, path, ready, "GENERATE", "ai", ai).statusCode());
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(schedule(owner, path).path("draft").path("source").asText()).isEqualTo("RULES");
        assertThat(logs.getAll()).containsPattern("generationKey=[a-f0-9]{64} status=FAILED phase=VERSION_RECHECK .*"
                + "modelCallStarted=true sameGenerationModelCalls=2 conflictAfterModel=true versionConflictAfterModel=true "
                + "duplicateModelCallBeforeConflict=true businessError=CONFLICT");
    }

    @Test
    void standardScheduleUsesActualProviderAndFallsBackOn429(CapturedOutput logs) throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_http_fixture", PASSWORD)).statusCode()).isEqualTo(204);
        createDeadlineTask(owner, """
                {"title":"private-schedule-http-title","steps":["Prepare","Review"]}
                """);
        String path = "/schedule/2035-08-03";
        clock.now = Instant.parse("2035-08-03T08:00:00Z");
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-08-03T09:00:00Z","endsAt":"2035-08-03T11:00:00Z"}]
                """)));
        var rule = scheduleResponse(scheduleWrite(owner, path, ready, "GENERATE", "ai", json.getNodeFactory().booleanNode(false)));
        var completion = json.createObjectNode();
        var blocks = completion.putArray("blocks");
        for (var block : rule.path("draft").path("blocks")) {
            var mapped = blocks.addObject();
            mapped.set("taskId", block.path("ref").path("taskId"));
            mapped.set("stepId", block.path("ref").path("stepId"));
            mapped.set("startsAt", block.path("startsAt"));
            mapped.set("endsAt", block.path("endsAt"));
        }
        try (var provider = new FakeScheduleProvider(json, completion.toString())) {
            when(scheduleModel.generate(anyString(), anyString())).thenAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return provider.generate(call.getArgument(0), call.getArgument(1));
            });
            var ai = json.getNodeFactory().booleanNode(true);
            var generated = scheduleResponse(scheduleWrite(owner, path, rule, "GENERATE", "ai", ai));
            assertThat(generated.path("draft").path("source").asText()).isEqualTo("QWEN");
            provider.status(429);
            var fallback = scheduleResponse(scheduleWrite(owner, path, generated, "GENERATE", "ai", ai));
            assertThat(fallback.path("draft").path("source").asText()).isEqualTo("RULES");
            assertThat(provider.requests()).isEqualTo(2);
        }
        assertThat(logs.getAll()).contains("scheduleKind=STANDARD", "sendStage=SENT providerOutcome=response_observed httpStatus=429",
                "failureCategory=HTTP_RATE_LIMITED", "status=RULES_FALLBACK")
                .containsPattern("entryPoint=schedule_generate .*status=RESPONSE_RECEIVED .*totalTokens=26 .*sentRequests=1")
                .doesNotContain("private-schedule-http-title", "fake-schedule-key");
    }

    @Test
    void scheduleFeedbackAddsOnlyTheLinkedStepAndKeepsExistingBlocks(CapturedOutput logs) throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_feedback", PASSWORD)).statusCode()).isEqualTo(204);
        var other = createDeadlineTask(owner, """
                {"title":"Unrelated work","steps":["First","Second"]}
                """);
        var task = createDeadlineTask(owner, """
                {"title":"Prepare report","steps":["Open report","Write findings"]}
                """);
        long taskId = task.path("id").asLong();
        long first = task.path("steps").get(0).path("id").asLong();
        long second = task.path("steps").get(1).path("id").asLong();
        long otherStep = other.path("steps").get(0).path("id").asLong();
        String path = "/schedule/2035-02-01";
        clock.now = Instant.parse("2035-02-01T08:00:00Z");
        var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-02-01T09:00:00Z","endsAt":"2035-02-01T10:00:00Z"}]
                """)));
        var existing = json.readTree("""
                [{"ref":{"taskId":%d,"stepId":%d},"startsAt":"2035-02-01T09:00:00Z","endsAt":"2035-02-01T09:10:00Z","manual":true},
                 {"ref":null,"startsAt":"2035-02-01T09:10:00Z","endsAt":"2035-02-01T09:15:00Z","manual":true},
                 {"ref":{"taskId":%d,"stepId":%d},"startsAt":"2035-02-01T09:40:00Z","endsAt":"2035-02-01T09:50:00Z","manual":true}]
                """.formatted(taskId, first, other.path("id").asLong(), otherStep));
        scheduleResponse(scheduleWrite(owner, path, ready, "CONFIRM", "blocks", existing));
        var sessionResponse = owner.write("POST", "/tasks/" + taskId + "/sessions",
                "{\"stepId\":" + second + ",\"durationSeconds\":60}");
        assertThat(sessionResponse.statusCode()).isEqualTo(200);
        long sessionId = json.readTree(sessionResponse.body()).path("id").asLong();
        long event = feedback(owner, taskId, "{\"sessionId\":" + sessionId + ",\"reportedStarted\":false}");
        clock.now = Instant.parse("2035-02-01T09:05:00Z");

        var before = schedule(owner, path);
        assertThat(before.path("draft").isNull()).isTrue();
        assertThat(before.path("locked").get(0)).isEqualTo(existing.get(0));
        feedbackProvider = new FakeScheduleProvider(json, """
                {"blocks":[{"taskId":%d,"stepId":%d,"startsAt":"2035-02-01T09:20:00Z","endsAt":"2035-02-01T09:30:00Z"}]}
                """.formatted(taskId, second));
        when(scheduleModel.generate(anyString(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var input = json.readTree(call.getArgument(0, String.class));
            assertThat(input.path("order").size()).isEqualTo(1);
            assertThat(input.path("order").get(0).path("ref").path("stepId").asLong()).isEqualTo(second);
            assertThat(input.has("feedback")).isFalse();
            return feedbackProvider.generate(call.getArgument(0), call.getArgument(1));
        });
        var result = scheduleResponse(generateFromFeedback(owner, path, before, event, true));
        assertThat(feedbackProvider.requests()).isEqualTo(1);
        assertThat(logs.getAll()).contains("scheduleKind=FEEDBACK")
                .containsPattern("entryPoint=schedule_generate .*status=RESPONSE_RECEIVED .*totalTokens=26 .*sentRequests=1");
        var draft = result.path("draft");
        var blocks = draft.path("blocks");
        assertThat(draft.path("source").asText()).isEqualTo("QWEN");
        assertThat(draft.path("feedback").path("eventId").asLong()).isEqualTo(event);
        assertThat(draft.path("feedback").path("sessionId").asLong()).isEqualTo(sessionId);
        assertThat(draft.path("feedbackTarget").path("stepId").asLong()).isEqualTo(second);
        assertThat(result.path("confirmed")).isEqualTo(existing);
        assertThat(blocks.size()).isEqualTo(4);
        assertThat(blocks.get(0)).isEqualTo(existing.get(0));
        assertThat(blocks.get(1)).isEqualTo(existing.get(1));
        assertThat(blocks.get(2).path("ref").path("stepId").asLong()).isEqualTo(second);
        assertThat(blocks.get(3)).isEqualTo(existing.get(2));
        var reloaded = schedule(owner, path);
        assertThat(reloaded.path("draft")).isEqualTo(draft);
        var outOfOrder = ((ArrayNode) blocks).deepCopy();
        ((ObjectNode) outOfOrder.get(2)).put("startsAt", "2035-02-01T09:50:00Z").put("endsAt", "2035-02-01T10:00:00Z");
        assertThat(scheduleWrite(owner, path, reloaded, "CONFIRM", "blocks", outOfOrder).statusCode()).isEqualTo(400);
        assertThat(scheduleWrite(owner, path, reloaded, "EDIT", "blocks", outOfOrder).statusCode()).isEqualTo(400);
        var missingManualBlock = ((ArrayNode) blocks).deepCopy();
        missingManualBlock.remove(1);
        assertThat(scheduleWrite(owner, path, reloaded, "CONFIRM", "blocks", missingManualBlock).statusCode()).isEqualTo(400);
        assertThat(schedule(owner, path)).isEqualTo(reloaded);

        long ownerId = owner.me().path("id").asLong();
        String reminderRows = "SELECT to_jsonb(r)::text FROM " + SCHEMA + ".schedule_reminder r"
                + " WHERE user_id=? AND day=DATE '2035-02-01' ORDER BY id";
        var initialReminders = jdbc.queryForList(reminderRows, String.class, ownerId);
        assertThat(initialReminders).hasSize(2);
        var rejected = scheduleResponse(scheduleWrite(owner, path, reloaded, "REJECT_UPDATE", null, null));
        assertThat(rejected.path("draft").isNull()).isTrue();
        assertThat(rejected.path("confirmed")).isEqualTo(existing);
        assertThat(jdbc.queryForList(reminderRows, String.class, ownerId)).isEqualTo(initialReminders);
        var regenerated = scheduleResponse(generateFromFeedback(owner, path, rejected, event, true));
        assertThat(regenerated.path("draft").path("blocks")).isEqualTo(blocks);
        assertThat(feedbackProvider.requests()).isEqualTo(2);

        String reminderTable = SCHEMA + ".schedule_reminder";
        jdbc.execute("ALTER TABLE " + reminderTable + " ADD CONSTRAINT fixture_fail_feedback_reminder"
                + " CHECK (starts_at <> TIMESTAMPTZ '2035-02-01 09:20:00+00')");
        try {
            assertThat(scheduleWrite(owner, path, regenerated, "CONFIRM", "blocks", blocks).statusCode()).isEqualTo(503);
            assertThat(schedule(owner, path)).isEqualTo(regenerated);
            assertThat(jdbc.queryForList(reminderRows, String.class, ownerId)).isEqualTo(initialReminders);
        } finally {
            jdbc.execute("ALTER TABLE " + reminderTable + " DROP CONSTRAINT fixture_fail_feedback_reminder");
        }

        var secondTab = new Browser();
        secondTab.cookie = owner.cookie;
        var startTogether = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> {
                startTogether.await();
                return scheduleWrite(owner, path, regenerated, "CONFIRM", "blocks", blocks).statusCode();
            });
            var two = pool.submit(() -> {
                startTogether.await();
                return scheduleWrite(secondTab, path, regenerated, "CONFIRM", "blocks", blocks).statusCode();
            });
            startTogether.countDown();
            assertThat(List.of(one.get(), two.get())).containsExactlyInAnyOrder(200, 409);
        }
        var confirmed = schedule(owner, path);
        assertThat(confirmed.path("confirmed")).isEqualTo(blocks);
        assertThat(confirmed.path("version").asLong()).isEqualTo(regenerated.path("version").asLong() + 1);
        assertThat(jdbc.queryForList(reminderRows, String.class, ownerId)).hasSize(3).containsAll(initialReminders);
        assertThat(generateFromFeedback(owner, path, confirmed, event, false).statusCode()).isEqualTo(400);
        assertThat(schedule(owner, path).path("draft").isNull()).isTrue();
        var edited = scheduleResponse(scheduleWrite(owner, path, confirmed, "EDIT", "blocks", existing));
        assertThat(generateFromFeedback(owner, path, edited, event, false).statusCode()).isEqualTo(400);
        assertThat(schedule(owner, path)).isEqualTo(edited);
    }

    @Test
    void scheduleFeedbackRejectsMissingSpaceAndChangedEvidenceWithoutReplacingTheDraft() throws Exception {
        var owner = new Browser();
        var other = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_feedback_stale", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(other.write("POST", AUTH + "/register", credentials("schedule_feedback_foreign", PASSWORD)).statusCode()).isEqualTo(204);
        var task = createDeadlineTask(owner, """
                {"title":"Read report","deadlineAt":"2035-03-01T09:30:00Z","steps":["Open report","Read findings"]}
                """);
        long taskId = task.path("id").asLong();
        long first = task.path("steps").get(0).path("id").asLong();
        long event = feedback(owner, taskId, "{\"reportedStarted\":false}");
        long positive = feedback(owner, taskId, "{\"reportedStarted\":true}");
        String path = "/schedule/2035-03-01";
        var before = schedule(owner, path);
        assertThat(generateFromFeedback(other, path, schedule(other, path), event, false).statusCode()).isEqualTo(404);
        assertThat(generateFromFeedback(owner, path, before, positive, false).statusCode()).isEqualTo(404);
        assertThat(generateFromFeedback(owner, path, before, event, false).body()).contains("尚未设置可用时段");
        assertThat(scheduleWrite(owner, path, before, "GENERATE", "feedbackEventId",
                json.readTree(event + ".5")).statusCode()).isEqualTo(400);
        var ready = scheduleResponse(scheduleWrite(owner, path, before, "WINDOWS", "windows", json.readTree("""
                [{"startsAt":"2035-03-01T09:00:00Z","endsAt":"2035-03-01T10:00:00Z"}]
                """)));
        var manual = scheduleResponse(scheduleWrite(owner, path, ready, "EDIT", "blocks", json.readTree("""
                [{"ref":null,"startsAt":"2035-03-01T09:00:00Z","endsAt":"2035-03-01T09:30:00Z","manual":true}]
                """)));
        var noSpace = generateFromFeedback(owner, path, manual, event, false);
        assertThat(noSpace.statusCode()).isEqualTo(400);
        assertThat(noSpace.body()).contains("空档");
        assertThat(schedule(owner, path)).isEqualTo(manual);
        var discarded = scheduleResponse(scheduleWrite(owner, path, manual, "DISCARD", null, null));
        when(scheduleModel.generate(anyString(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            jdbc.update("UPDATE " + SCHEMA + ".task_event SET created_at=created_at+interval '1 second' WHERE id=?", event);
            return new QwenScheduleModel.Result(null, QwenScheduleModel.Status.MODEL_TIMEOUT, true);
        });
        assertThat(generateFromFeedback(owner, path, discarded, event, true).statusCode()).isEqualTo(409);
        assertThat(schedule(owner, path)).isEqualTo(discarded);

        doReturn(modelResponse("""
                {"blocks":[{"taskId":%d,"stepId":%d,"startsAt":"2035-03-01T09:25:00Z","endsAt":"2035-03-01T09:35:00Z"}]}
                """.formatted(taskId, first))).when(scheduleModel).generate(anyString(), anyString());
        var result = scheduleResponse(generateFromFeedback(owner, path, discarded, event, true));
        var draft = result.path("draft");
        assertThat(draft.path("source").asText()).isEqualTo("RULES");
        assertThat(draft.path("blocks").size()).isEqualTo(1);
        assertThat(draft.path("blocks").get(0).path("ref").path("stepId").asLong()).isEqualTo(first);
        assertThat(scheduleWrite(other, path, result, "CONFIRM", "blocks", draft.path("blocks")).statusCode()).isEqualTo(409);
        var edited = scheduleResponse(scheduleWrite(owner, path, result, "EDIT", "blocks", draft.path("blocks")));
        assertThat(edited.path("draft").path("feedback")).isEqualTo(draft.path("feedback"));
        long replacementEvent = feedback(owner, taskId, "{\"reportedStarted\":false}");
        var replacement = scheduleResponse(generateFromFeedback(owner, path, edited, replacementEvent, false));
        assertThat(replacement.path("draft").path("blocks")).isEqualTo(draft.path("blocks"));
        assertThat(replacement.path("draft").path("feedback").path("eventId").asLong()).isEqualTo(replacementEvent);
        jdbc.update("DELETE FROM " + SCHEMA + ".task_event WHERE id=?", replacementEvent);
        var stale = schedule(owner, path);
        assertThat(stale.path("draft")).isEqualTo(replacement.path("draft"));
        assertThat(stale.path("basis")).isNotEqualTo(replacement.path("basis"));
        assertThat(scheduleWrite(owner, path, replacement, "CONFIRM", "blocks", draft.path("blocks")).statusCode()).isEqualTo(409);
        assertThat(scheduleWrite(owner, path, stale, "CONFIRM", "blocks", draft.path("blocks")).statusCode()).isEqualTo(409);
        assertThat(scheduleWrite(owner, path, stale, "EDIT", "blocks", draft.path("blocks")).statusCode()).isEqualTo(409);
        assertThat(schedule(owner, path).path("confirmed").size()).isZero();
        assertThat(scheduleResponse(scheduleWrite(owner, path, stale, "DISCARD", null, null)).path("draft").isNull()).isTrue();
    }

    @Test
    void scheduleFeedbackCannotConfirmAfterTaskStepOrScheduleChanges() throws Exception {
        var owner = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("schedule_feedback_changed", PASSWORD)).statusCode()).isEqualTo(204);
        long ownerId = owner.me().path("id").asLong();
        int day = 10;
        for (String change : List.of("complete", "cancel", "step", "windows", "duplicate")) {
            String date = "2035-03-" + day++;
            String path = "/schedule/" + date;
            var task = createDeadlineTask(owner, """
                    {"title":"Prepare agenda","steps":["Open notes","List topics"]}
                    """);
            long taskId = task.path("id").asLong();
            long stepId = task.path("steps").get(0).path("id").asLong();
            long event = feedback(owner, taskId, "{\"reportedStarted\":false}");
            var windows = json.readTree("""
                    [{"startsAt":"%sT09:00:00Z","endsAt":"%sT10:00:00Z"}]
                    """.formatted(date, date));
            var ready = scheduleResponse(scheduleWrite(owner, path, schedule(owner, path), "WINDOWS", "windows", windows));
            var drafted = scheduleResponse(generateFromFeedback(owner, path, ready, event, false));
            var blocks = drafted.path("draft").path("blocks");
            switch (change) {
                case "complete", "cancel" -> assertThat(owner.write("POST", "/tasks/" + taskId + "/" + change, null)
                        .statusCode()).isEqualTo(200);
                case "step" -> assertThat(owner.write("POST", "/tasks/" + taskId + "/steps/" + stepId + "/complete", null)
                        .statusCode()).isEqualTo(200);
                case "windows" -> {
                    ((ObjectNode) windows.get(0)).put("endsAt", date + "T11:00:00Z");
                    scheduleResponse(scheduleWrite(owner, path, drafted, "WINDOWS", "windows", windows));
                }
                case "duplicate" -> jdbc.update("INSERT INTO " + SCHEMA + ".schedule_block"
                                + " (user_id,day,starts_at,ends_at,task_id,step_id,manual) VALUES (?,?::date,?::timestamptz,?::timestamptz,?,?,true)",
                        ownerId, date, date + "T09:20:00Z", date + "T09:30:00Z", taskId, stepId);
                default -> throw new IllegalStateException(change);
            }
            var refreshed = schedule(owner, path);
            assertThat(scheduleWrite(owner, path, drafted, "CONFIRM", "blocks", blocks).statusCode()).as(change).isEqualTo(409);
            assertThat(scheduleWrite(owner, path, refreshed, "CONFIRM", "blocks", blocks).statusCode()).as(change).isEqualTo(409);
            assertThat(schedule(owner, path)).isEqualTo(refreshed);
        }
    }

    private long feedback(Browser owner, long taskId, String body) throws Exception {
        var response = owner.write("POST", "/tasks/" + taskId + "/feedback", body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body()).path("id").asLong();
    }

    private HttpResponse<String> generateFromFeedback(Browser owner, String path, JsonNode state, long eventId,
                                                       boolean ai) throws Exception {
        var request = json.createObjectNode().put("action", "GENERATE").put("version", state.path("version").asLong())
                .put("basis", state.path("basis").asText()).put("zone", "UTC").put("feedbackEventId", eventId).put("ai", ai);
        return owner.write("POST", path, request.toString());
    }

    private JsonNode scheduleResponse(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> scheduleWrite(Browser browser, String path, JsonNode state, String action,
                                                String field, JsonNode value) throws Exception {
        ObjectNode request = json.createObjectNode().put("action", action).put("version", state.path("version").asLong())
                .put("basis", state.path("basis").asText()).put("zone", "UTC");
        if (field != null) request.set(field, value);
        return browser.write("POST", path, request.toString());
    }

    @Test
    void savedTaskAndStepOrdersAreIndependentAndRejectStaleWrites() throws Exception {
        var owner = new Browser();
        var other = new Browser();
        assertThat(owner.write("POST", AUTH + "/register", credentials("order_owner", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(other.write("POST", AUTH + "/register", credentials("other_order_owner", PASSWORD)).statusCode()).isEqualTo(204);
        var one = createDeadlineTask(owner, """
                {"title":"first order","steps":["prepare","perform","review"],"deadlineAt":"2027-01-01T00:00:00Z"}
                """);
        var two = createDeadlineTask(owner, """
                {"title":"second order","steps":["prepare","perform"]}
                """);
        var firstId = one.path("id").asLong();
        var secondId = two.path("id").asLong();
        var cancelled = createDeadlineTask(owner, """
                {"title":"terminal order","steps":["prepare","perform"]}
                """);
        long cancelledId = cancelled.path("id").asLong();
        assertThat(owner.write("POST", "/tasks/" + cancelledId + "/cancel", null).statusCode()).isEqualTo(200);
        var base = "/tasks/" + firstId + "/step-order";
        var initial = owner.get(base);
        assertThat(initial.statusCode()).isEqualTo(200);
        assertThat(other.get(base).statusCode()).isEqualTo(404);
        assertThat(other.write("PUT", "/tasks/order", """
                {"version":0,"action":"MOVE","id":%d,"direction":-1}
                """.formatted(secondId)).statusCode()).isEqualTo(404);
        assertThat(owner.write("PUT", base, """
                {"version":0,"action":"SHUFFLE"}
                """).statusCode()).isEqualTo(409);
        assertThat(owner.write("PUT", base, """
                {"version":0,"action":"FLEXIBLE","links":[1]}
                """).statusCode()).isEqualTo(200);
        var shuffled = owner.write("PUT", base, """
                {"version":1,"action":"SHUFFLE"}
                """);
        assertThat(shuffled.statusCode()).isEqualTo(200);
        var steps = one.path("steps");
        var order = json.readTree(shuffled.body());
        assertThat(order.path("randomIds").get(0).asLong()).isEqualTo(steps.get(1).path("id").asLong());
        assertThat(order.path("randomIds").get(2).asLong()).isEqualTo(steps.get(2).path("id").asLong());
        assertThat(owner.write("PUT", base, """
                {"version":1,"action":"FLEXIBLE","links":[]}
                """).statusCode()).isEqualTo(409);
        var moved = owner.write("PUT", "/tasks/order", """
                {"version":0,"action":"MOVE","id":%d,"direction":-1}
                """.formatted(secondId));
        assertThat(moved.statusCode()).isEqualTo(200);
        var custom = json.readTree(owner.get("/tasks?sort=custom&limit=1").body());
        assertThat(custom.path("items").get(0).path("id").asLong()).isEqualTo(secondId);
        var next = json.readTree(owner.get("/tasks?sort=custom&limit=1&cursor=" + custom.path("nextCursor").asText()).body());
        assertThat(next.path("items").get(0).path("id").asLong()).isEqualTo(firstId);
        assertThat(json.readTree(owner.get(base).body())).isEqualTo(order);
        assertThat(json.readTree(owner.get("/tasks/" + firstId).body()).path("deadlineAt")).isEqualTo(one.path("deadlineAt"));

        String csrf = owner.csrf();
        var concurrent = new Browser();
        concurrent.cookie = owner.cookie;
        String shuffle = "{\"version\":1,\"action\":\"SHUFFLE\"}";
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CountDownLatch(1);
            var first = executor.submit(() -> {
                ready.await();
                return owner.raw("PUT", "/tasks/order", shuffle, csrf).statusCode();
            });
            var second = executor.submit(() -> {
                ready.await();
                return concurrent.raw("PUT", "/tasks/order", shuffle, csrf).statusCode();
            });
            ready.countDown();
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(owner.get("/tasks?sort=custom&limit=1&cursor=" + custom.path("nextCursor").asText()).statusCode()).isEqualTo(409);
        var random = json.readTree(owner.get("/tasks?sort=random").body());
        assertThat(random.path("items").get(0).path("id").asLong()).isEqualTo(secondId);
        assertThat(random.path("items").get(2).path("id").asLong()).isEqualTo(cancelledId);
        assertThat(random.path("items").get(2).path("status").asText()).isEqualTo("CANCELLED");
        assertThat(owner.write("PUT", "/tasks/order", """
                {"version":2,"action":"SHUFFLE"}
                """).statusCode()).isEqualTo(200);
        assertThat(json.readTree(owner.get("/tasks?sort=random").body()).path("items").get(0).path("id").asLong()).isEqualTo(firstId);
        assertThat(json.readTree(owner.get("/tasks?sort=custom").body()).path("items").get(0).path("id").asLong()).isEqualTo(secondId);

        var movedStep = owner.write("PUT", base, """
                {"version":2,"action":"MOVE","id":%d,"direction":-1}
                """.formatted(steps.get(1).path("id").asLong()));
        assertThat(movedStep.statusCode()).isEqualTo(200);
        var beforeCompletion = json.readTree(movedStep.body());
        assertThat(beforeCompletion.path("customIds")).isEqualTo(order.path("randomIds"));
        assertThat(owner.write("POST", "/tasks/" + firstId + "/steps/" + steps.get(0).path("id").asLong()
                + "/complete", null).statusCode()).isEqualTo(200);
        assertThat(owner.write("PUT", base, """
                {"version":3,"action":"SHUFFLE"}
                """).statusCode()).isEqualTo(409);
        assertThat(owner.write("PUT", base, """
                {"version":3,"action":"MOVE","id":%d,"direction":-1}
                """.formatted(steps.get(2).path("id").asLong())).statusCode()).isEqualTo(409);
        assertThat(json.readTree(owner.get(base).body())).isEqualTo(beforeCompletion);
    }

    @Test
    void deadlinesRoundTripAndSortAcrossPagesWithStableTiesAndEmptyValues() throws Exception {
        var a = new Browser();
        var b = new Browser();
        assertThat(a.write("POST", AUTH + "/register", credentials("deadline_a", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(b.write("POST", AUTH + "/register", credentials("deadline_b", PASSWORD)).statusCode()).isEqualTo(204);
        String earlyBody = """
                {"title":"early","steps":["open notes","write outline"],"deadlineAt":"2027-01-02T09:30:00+08:00",
                 "stepDeadlines":[null,"2027-01-02T12:00:00+08:00"]}
                """;
        String key = UUID.randomUUID().toString();
        var original = a.raw("POST", "/tasks", earlyBody, a.csrf(), key);
        assertThat(original.statusCode()).isEqualTo(200);
        var early = json.readTree(original.body());
        assertThat(early.path("deadlineAt").asText()).startsWith("2027-01-02T01:30:");
        assertThat(early.path("steps").get(0).path("deadlineAt").isNull()).isTrue();
        assertThat(early.path("steps").get(1).path("deadlineAt").asText()).startsWith("2027-01-02T04:00:");
        var earlyId = early.path("id").asText();
        var stepId = early.path("steps").get(1).path("id").asText();
        createDeadlineTask(a, earlyBody.replace("early", "later").replace("09:30", "19:30"));
        createDeadlineTask(a, earlyBody.replace("early", "tied"));
        createDeadlineTask(a, """
                {"title":"empty","steps":["open notes","write outline"]}
                """);
        createDeadlineTask(a, """
                {"title":"another empty","steps":["open notes","write outline"]}
                """);
        createDeadlineTask(b, earlyBody.replace("early", "other user"));
        for (String order : java.util.List.of("asc", "desc")) {
            var titles = new java.util.ArrayList<String>();
            String query = "/tasks?limit=1&deadlineOrder=" + order;
            String next = query;
            for (int pageNumber = 0; pageNumber < 5; pageNumber++) {
                var response = a.get(next);
                assertThat(response.statusCode()).isEqualTo(200);
                var page = json.readTree(response.body());
                titles.add(page.path("items").get(0).path("title").asText());
                var cursor = page.path("nextCursor");
                if (pageNumber < 4) {
                    assertThat(cursor.isTextual()).isTrue();
                    next = query + "&cursor=" + cursor.asText();
                    if (pageNumber == 0) {
                        String opposite = order.equals("asc") ? "desc" : "asc";
                        assertThat(a.get("/tasks?deadlineOrder=" + opposite + "&cursor=" + cursor.asText())
                                .statusCode()).isEqualTo(400);
                    }
                } else assertThat(cursor.isNull()).isTrue();
            }
            assertThat(titles).containsExactlyElementsOf(order.equals("asc")
                    ? java.util.List.of("tied", "early", "later", "another empty", "empty")
                    : java.util.List.of("later", "tied", "early", "another empty", "empty"));
        }
        String stepPath = "/tasks/" + earlyId + "/steps/" + stepId + "/deadline";
        String taskPath = "/tasks/" + earlyId + "/deadline";
        assertThat(b.write("PUT", stepPath, "{\"deadlineAt\":null}").statusCode()).isEqualTo(404);
        assertThat(a.write("PUT", taskPath, "{\"deadlineAt\":\"2027-01-02T01:30:00\"}").statusCode()).isEqualTo(400);
        assertThat(a.write("PUT", taskPath, "{\"deadlineAt\":null}").statusCode()).isEqualTo(200);
        assertThat(a.write("PUT", stepPath, "{\"deadlineAt\":null}").statusCode()).isEqualTo(200);
        var updated = json.readTree(a.get("/tasks/" + earlyId).body());
        assertThat(updated.path("deadlineAt").isNull()).isTrue();
        assertThat(updated.path("steps").get(1).path("deadlineAt").isNull()).isTrue();
        assertThat(updated.path("status").asText()).isEqualTo("TODO");
        var replay = a.raw("POST", "/tasks", earlyBody.replace("09:30:00+08:00", "01:30:00Z"), a.csrf(), key);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body()).path("id").asText()).isEqualTo(earlyId);
        assertThat(a.raw("POST", "/tasks", earlyBody.replace("09:30", "10:30"), a.csrf(), key).statusCode()).isEqualTo(409);
        assertThat(a.write("PUT", stepPath, "{\"deadlineAt\":\"2027-03-02T10:30:00Z\"}").statusCode()).isEqualTo(200);
        assertThat(a.write("POST", "/tasks/" + earlyId + "/complete", null).statusCode()).isEqualTo(200);
        assertThat(a.write("PUT", taskPath, "{\"deadlineAt\":null}").statusCode()).isEqualTo(409);

        assertThat(a.write("PUT", "/preferences", """
                {"key":"task_deadline_order","value":"desc","source":"USER"}
                """).statusCode()).isEqualTo(200);
        assertThat(a.write("PUT", "/preferences", """
                {"key":"step_deadline_order","value":"asc","source":"USER"}
                """).statusCode()).isEqualTo(200);
        assertThat(b.get("/preferences").body()).isEqualTo("[]");
        assertThat(a.write("POST", AUTH + "/logout", null).statusCode()).isEqualTo(204);
        assertThat(a.write("POST", AUTH + "/login", credentials("deadline_a", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(a.get("/preferences").body()).contains("task_deadline_order", "desc", "step_deadline_order", "asc");
    }

    private JsonNode createDeadlineTask(Browser browser, String body) throws Exception {
        var response = browser.write("POST", "/tasks", body);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    @Test
    void registrationLoginLogoutAndPasswordChangeRotateAndInvalidateSessions() throws Exception {
        assertThat(currentUser).isNotInstanceOf(LocalCurrentUserProvider.class);
        var first = new Browser();
        assertThat(first.get("/tasks").statusCode()).isEqualTo(401);
        assertThat(first.raw("POST", AUTH + "/register", "{\"username\":\"blocked\"}", null).statusCode()).isEqualTo(403);
        assertThat(first.write("POST", AUTH + "/register", credentials("invalid/name", PASSWORD)).statusCode()).isEqualTo(400);
        assertThat(first.write("POST", AUTH + "/register", credentials("Alice", "short")).statusCode()).isEqualTo(400);
        first.csrf();
        var anonymousCookie = first.cookie;
        assertThat(anonymousCookie).startsWith("FOCUSBUDDY_SESSION=");
        var created = first.write("POST", AUTH + "/register", credentials("Alice", PASSWORD));
        assertThat(created.statusCode()).isEqualTo(204);
        assertThat(created.headers().firstValue("Set-Cookie").orElseThrow())
                .contains("HttpOnly", "Secure", "SameSite=Lax", "Path=/api");
        assertThat(created.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(first.cookie).isNotEqualTo(anonymousCookie);
        var old = new Browser();
        old.cookie = anonymousCookie;
        assertThat(old.get("/me").statusCode()).isEqualTo(401);
        var id = first.me().path("id").asLong();
        assertThat(first.me().path("username").asText()).isEqualTo("alice");
        assertThat(jdbc.queryForObject("SELECT password_hash FROM " + SCHEMA + ".password_credential WHERE user_id=?",
                String.class, id)).startsWith("$2").doesNotContain(PASSWORD);
        var second = new Browser();
        assertThat(second.write("POST", AUTH + "/register", credentials("ALICE", PASSWORD)).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".app_user WHERE display_name='alice'",
                Integer.class)).isEqualTo(1);
        assertThat(second.write("POST", AUTH + "/login", credentials("alice", "wrong")).statusCode()).isEqualTo(401);
        assertThat(second.write("POST", AUTH + "/login", credentials("ALICE", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(second.me().path("id").asLong()).isEqualTo(id);
        String change = json.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", "changed-password-819").toString();
        assertThat(first.write("PUT", AUTH + "/password", change.replace(PASSWORD, "wrong")).statusCode()).isEqualTo(403);
        assertThat(first.write("PUT", AUTH + "/password", change).statusCode()).isEqualTo(204);
        assertThat(second.get("/me").statusCode()).isEqualTo(401);
        var active = first.cookie;
        assertThat(first.write("POST", AUTH + "/logout", null).statusCode()).isEqualTo(204);
        first.cookie = active;
        assertThat(first.get("/me").statusCode()).isEqualTo(401);
        assertThat(first.write("POST", AUTH + "/login", credentials("alice", PASSWORD)).statusCode()).isEqualTo(401);
        assertThat(first.write("POST", AUTH + "/login", credentials("alice", "changed-password-819")).statusCode()).isEqualTo(204);
        jdbc.update("UPDATE " + SCHEMA + ".spring_session SET last_access_time=0, expiry_time=0 WHERE principal_name=?",
                Long.toString(id));
        assertThat(first.get("/me").statusCode()).isEqualTo(401);
        assertThat(first.write("POST", AUTH + "/login", credentials("alice", "changed-password-819")).statusCode()).isEqualTo(204);
        jdbc.update("UPDATE " + SCHEMA + ".app_user SET status='DISABLED' WHERE id=?", id);
        assertThat(first.get("/me").statusCode()).isEqualTo(401);
    }

    @Test
    void passwordFailureBudgetIsEnforcedAcrossSessions() throws Exception {
        var browser = new Browser();
        for (int i = 0; i < 12; i++) {
            assertThat(browser.write("POST", AUTH + "/login", credentials("unknown_limited", "wrong")).statusCode())
                    .isEqualTo(401);
        }
        assertThat(new Browser().write("POST", AUTH + "/login", credentials("unknown_limited", "wrong")).statusCode())
                .isEqualTo(429);
    }

    @Test
    void realUsersCannotReadEachOthersTasksOrHistory() throws Exception {
        var a = new Browser();
        var b = new Browser();
        assertThat(a.write("POST", AUTH + "/register", credentials("isolation_a", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(b.write("POST", AUTH + "/register", credentials("isolation_b", PASSWORD)).statusCode()).isEqualTo(204);
        var task = a.raw("POST", "/tasks", """
                {"title":"private task","steps":["open notebook","write outline"]}
                """, a.csrf());
        assertThat(task.statusCode()).isEqualTo(200);
        var taskId = json.readTree(task.body()).path("id").asText();
        var eventId = jdbc.queryForObject("SELECT id FROM " + SCHEMA + ".task_event WHERE task_id=?",
                Long.class, Long.parseLong(taskId));
        assertThat(a.get("/tasks/" + taskId).statusCode()).isEqualTo(200);
        assertThat(a.get("/events/" + eventId).statusCode()).isEqualTo(200);
        assertThat(b.get("/tasks/" + taskId).statusCode()).isEqualTo(404);
        assertThat(b.get("/events/" + eventId).statusCode()).isEqualTo(404);
        assertThat(b.get("/tasks").body()).doesNotContain("private task");
    }

    String credentials(String username, String password) {
        return json.createObjectNode().put("username", username).put("password", password).toString();
    }

    @Test
    void qrOnlyAuthenticatesOriginalBrowserAfterExplicitConfirmation() throws Exception {
        var owner = new Browser();
        var other = new Browser();
        var phone = new Browser();
        String scene = createQr(owner, null);
        String second = createQr(other, null);
        assertThat(owner.get("/me").statusCode()).isEqualTo(401);
        assertThat(other.get(qr(scene)).statusCode()).isEqualTo(404);
        var scanned = scan(phone, scene, "first:openid-1");
        assertThat(scanned.path("confirmationCode").asText()).matches("[A-F0-9]{6}");
        String proof = scanned.path("proof").asText();
        assertThat(owner.write("POST", qr(scene) + "/consume", null).statusCode()).isEqualTo(409);
        assertThat(phone.raw("POST", AUTH + "/wechat/scan", scanBody(second, "first:openid-1"), null)
                .statusCode()).isEqualTo(409);
        assertThat(other.write("POST", qr(scene) + "/consume", null).statusCode()).isEqualTo(404);
        assertThat(decide(phone, scene, proof, true).statusCode()).isEqualTo(204);
        assertThat(decide(phone, scene, proof, true).statusCode()).isEqualTo(409);
        assertThat(owner.get(qr(scene)).body()).contains("APPROVED");
        var originalCookie = owner.cookie;
        assertThat(owner.write("POST", qr(scene) + "/consume", null).statusCode()).isEqualTo(200);
        assertThat(owner.cookie).isNotEqualTo(originalCookie);
        var account = owner.me();
        assertThat(account.path("wechatBound").asBoolean()).isTrue();
        assertThat(account.path("passwordEnabled").asBoolean()).isFalse();
        assertThat(other.get("/me").statusCode()).isEqualTo(401);
        assertThat(owner.write("POST", qr(scene) + "/consume", null).statusCode()).isEqualTo(404);
        assertThat(owner.write("POST", AUTH + "/password", credentials("wechat_added", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(other.write("POST", AUTH + "/login", credentials("wechat_added", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(other.me().path("id")).isEqualTo(account.path("id"));
    }

    @Test
    void bindingPreservesUserAndExistingBindingCannotBeTakenOver() throws Exception {
        var a = new Browser();
        var b = new Browser();
        var phone = new Browser();
        assertThat(a.write("POST", AUTH + "/register", credentials("bind_a", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(b.write("POST", AUTH + "/register", credentials("bind_b", PASSWORD)).statusCode()).isEqualTo(204);
        assertThat(a.write("POST", AUTH + "/wechat/bindings", "{\"password\":\"wrong\"}").statusCode()).isEqualTo(403);
        long id = a.me().path("id").asLong();
        var task = a.write("POST", "/tasks", """
                {"title":"same account task","steps":["open notebook","write outline"]}
                """);
        assertThat(task.statusCode()).isEqualTo(200);
        var taskId = json.readTree(task.body()).path("id").asText();
        String binding = createQr(a, PASSWORD);
        assertThat(decide(phone, binding, scan(phone, binding, "bind1:openid-2").path("proof").asText(), true)
                .statusCode()).isEqualTo(204);
        assertThat(a.write("POST", qr(binding) + "/consume", null).body()).contains("CONSUMED");
        assertThat(a.me().path("wechatBound").asBoolean()).isTrue();
        String repeated = createQr(a, PASSWORD);
        assertThat(decide(phone, repeated, scan(phone, repeated, "bind-repeat:openid-2").path("proof").asText(), true)
                .statusCode()).isEqualTo(204);
        assertThat(a.write("POST", qr(repeated) + "/consume", null).body()).contains("CONSUMED");
        String conflict = createQr(b, PASSWORD);
        assertThat(decide(phone, conflict, scan(phone, conflict, "bind2:openid-2").path("proof").asText(), true)
                .statusCode()).isEqualTo(204);
        assertThat(b.write("POST", qr(conflict) + "/consume", null).body()).contains("CONFLICT");
        assertThat(b.me().path("wechatBound").asBoolean()).isFalse();
        var next = new Browser();
        String login = createQr(next, null);
        assertThat(decide(phone, login, scan(phone, login, "bind3:openid-2").path("proof").asText(), true)
                .statusCode()).isEqualTo(204);
        assertThat(next.write("POST", qr(login) + "/consume", null).statusCode()).isEqualTo(200);
        assertThat(next.me().path("id").asLong()).isEqualTo(id);
        assertThat(next.get("/tasks/" + taskId).body()).contains("same account task");
    }

    @Test
    void qrExpiresOrCancelsAndFailedExchangeNeedsFreshCode() throws Exception {
        var browser = new Browser();
        var phone = new Browser();
        String expired = createQr(browser, null);
        jdbc.update("UPDATE " + SCHEMA + ".wechat_ticket SET expires_at = clock_timestamp() - interval '1 second' WHERE scene=?",
                expired);
        assertThat(browser.get(qr(expired)).body()).contains("EXPIRED");
        assertThat(phone.raw("POST", AUTH + "/wechat/scan", scanBody(expired, "unused:openid-3"), null)
                .statusCode()).isEqualTo(409);

        var retrying = new Browser();
        String scene = createQr(retrying, null);
        assertThat(phone.raw("POST", AUTH + "/wechat/scan", scanBody(scene, "timeout"), null).statusCode()).isEqualTo(503);
        assertThat(retrying.get(qr(scene)).body()).contains("WAITING");
        assertThat(phone.raw("POST", AUTH + "/wechat/scan", scanBody(scene, "timeout"), null).statusCode()).isEqualTo(409);
        String proof = scan(phone, scene, "fresh:openid-3").path("proof").asText();
        assertThat(decide(phone, scene, proof, false).statusCode()).isEqualTo(204);
        assertThat(retrying.write("POST", qr(scene) + "/consume", null).statusCode()).isEqualTo(409);
        assertThat(retrying.get("/me").statusCode()).isEqualTo(401);
        String cancelled = createQr(retrying, null);
        assertThat(retrying.write("DELETE", qr(cancelled), null).statusCode()).isEqualTo(204);
        assertThat(retrying.get(qr(cancelled)).body()).contains("CANCELLED");
    }

    @Test
    void concurrentFirstLoginsShareOneUserAndOnlyOneRequestCanConsumeEachTicket() throws Exception {
        var a = new Browser();
        var b = new Browser();
        var replay = new Browser();
        var phone = new Browser();
        String first = createQr(a, null);
        String second = createQr(b, null);
        assertThat(decide(phone, first, scan(phone, first, "race1:openid-race").path("proof").asText(), true)
                .statusCode()).isEqualTo(204);
        assertThat(decide(phone, second, scan(phone, second, "race2:openid-race").path("proof").asText(), true)
                .statusCode()).isEqualTo(204);
        String firstCsrf = a.csrf();
        String secondCsrf = b.csrf();
        replay.cookie = a.cookie;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CountDownLatch(1);
            var firstClaim = executor.submit(() -> {
                ready.await();
                return a.raw("POST", qr(first) + "/consume", null, firstCsrf).statusCode();
            });
            var otherClaim = executor.submit(() -> {
                ready.await();
                return b.raw("POST", qr(second) + "/consume", null, secondCsrf).statusCode();
            });
            var replayClaim = executor.submit(() -> {
                ready.await();
                return replay.raw("POST", qr(first) + "/consume", null, firstCsrf).statusCode();
            });
            ready.countDown();
            assertThat(otherClaim.get()).isEqualTo(200);
            assertThat(java.util.List.of(firstClaim.get(), replayClaim.get())).contains(200).doesNotContain(500);
            assertThat(java.util.List.of(firstClaim.get(), replayClaim.get()).stream().filter(status -> status == 200))
                    .hasSize(1);
            var winner = firstClaim.get() == 200 ? a : replay;
            assertThat(winner.me().path("id")).isEqualTo(b.me().path("id"));
            assertThat((winner == a ? replay : a).get("/me").statusCode()).isEqualTo(401);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + SCHEMA + ".wechat_identity WHERE open_id='openid-race'",
                Integer.class)).isEqualTo(1);
    }

    String createQr(Browser browser, String bindingPassword) throws Exception {
        var response = bindingPassword == null
                ? browser.write("POST", AUTH + "/wechat/tickets", null)
                : browser.write("POST", AUTH + "/wechat/bindings",
                        json.createObjectNode().put("password", bindingPassword).toString());
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body()).path("scene").asText();
    }

    static String qr(String scene) { return AUTH + "/wechat/tickets/" + scene; }

    String scanBody(String scene, String code) {
        return json.createObjectNode().put("scene", scene).put("code", code).toString();
    }

    JsonNode scan(Browser phone, String scene, String code) throws Exception {
        var result = phone.raw("POST", AUTH + "/wechat/scan", scanBody(scene, code), null);
        assertThat(result.statusCode()).isEqualTo(200);
        return json.readTree(result.body());
    }

    HttpResponse<String> decide(Browser phone, String scene, String proof, boolean approve) throws Exception {
        return phone.raw("POST", AUTH + "/wechat/decision",
                json.createObjectNode().put("scene", scene).put("proof", proof).put("approve", approve).toString(), null);
    }

    class Browser {
        final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String cookie;

        String csrf() throws Exception {
            var result = get(AUTH + "/csrf");
            assertThat(result.statusCode()).isEqualTo(200);
            return json.readTree(result.body()).path("token").asText();
        }

        JsonNode me() throws Exception {
            var result = get("/me");
            assertThat(result.statusCode()).isEqualTo(200);
            return json.readTree(result.body());
        }

        HttpResponse<String> get(String path) throws Exception {
            return raw("GET", path, null, null);
        }

        HttpResponse<String> write(String method, String path, String body) throws Exception {
            return raw(method, path, body, csrf());
        }

        HttpResponse<String> raw(String method, String path, String body, String csrf) throws Exception {
            return raw(method, path, body, csrf, UUID.randomUUID().toString());
        }

        HttpResponse<String> raw(String method, String path, String body, String csrf, String key) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/focusbuddy" + path))
                    .timeout(Duration.ofSeconds(10)).header("Idempotency-Key", key);
            if (cookie != null) request.header("Cookie", cookie);
            if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
            if (body != null) request.header("Content-Type", "application/json");
            var result = client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            result.headers().firstValue("Set-Cookie").ifPresent(value -> cookie = value.split(";", 2)[0]);
            return result;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            JacksonAutoConfiguration.class, WebMvcAutoConfiguration.class, SessionAutoConfiguration.class,
            SecurityFilterAutoConfiguration.class})
    @Import({AuthSecurity.class, AuthSession.class, AuthErrors.class, AccountController.class, PasswordAccounts.class,
            AuthLimits.class, AuthRepository.class, AppUserRepository.class, LocalIdentityConfiguration.class,
            LocalIdentityController.class, TaskController.class, TaskExceptionHandler.class, TaskEventController.class,
            TaskEventExceptionHandler.class, TaskEventService.class, TaskHistoryService.class, BusinessDataConfiguration.class, TaskRepository.class,
            TaskEventRepository.class, FocusSessionRepository.class, WeChatController.class, WeChatTickets.class,
            WeChatRepository.class, UserPreferenceController.class, UserPreferenceExceptionHandler.class,
            UserPreferenceService.class, UserPreferenceRepository.class, ScheduleController.class, ScheduleService.class,
            ScheduleRepository.class, ScheduleReminderService.class, ScheduleReminderRepository.class,
            TaskSessionController.class, SessionExceptionHandler.class})
    static class Config {
        @Bean DriverManagerDataSource dataSource() { return source; }
        @Bean JdbcTemplate jdbcTemplate() { return new JdbcTemplate(source); }
        @Bean DataSourceTransactionManager transactionManager() { return new DataSourceTransactionManager(source); }
        @Bean @Primary FixtureClock fixtureClock() { return new FixtureClock(); }
        @Bean QwenScheduleModel scheduleModel() { return mock(QwenScheduleModel.class); }
        @Bean WeChatGateway simulatedWeChat() {
            return new WeChatGateway() {
                @Override public boolean enabled() { return true; }
                @Override public String appId() { return "wx-fixture"; }
                @Override public String openId(String code) {
                    if (code.equals("timeout")) throw WeChatGateway.unavailable();
                    return code.split(":", 2)[1];
                }
                @Override public Image qrCode(String scene) { return new Image("image/png", new byte[]{1}); }
            };
        }
    }
}
