package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.dto.FeedbackRequest;
import com.sharkat.aiagent.focusbuddy.dto.TaskDetails;
import com.sharkat.aiagent.focusbuddy.dto.CreateSessionCommand;
import com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutput;
import com.sharkat.aiagent.focusbuddy.controller.TaskEventController;
import com.sharkat.aiagent.focusbuddy.controller.TaskEventExceptionHandler;
import com.sharkat.aiagent.focusbuddy.controller.StatisticsController;
import com.sharkat.aiagent.focusbuddy.controller.StatisticsExceptionHandler;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsTool;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaskHistoryPostgresTest {
    private final String schema = "focusbuddy_history_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final ThreadLocal<Long> owner = new ThreadLocal<>();
    private JdbcTemplate jdbc;
    private AppUserRepository users;
    private TaskEventRepository events;
    private BusinessDataService business;
    private FocusSessionService timing;
    private TaskHistoryService history;
    private EvidenceValidationService evidence;
    private TaskEventService details;
    private TaskRepository tasks;
    private FocusSessionRepository sessions;
    private PlatformTransactionManager transactions;
    private StatisticsService statistics;
    private long userA;
    private long userB;

    @BeforeAll
    void createOnlyThisTestsSchemaFromRealV001() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        boolean localDefault = "jdbc:postgresql://127.0.0.1:5432/sharkat".equals(url);
        if (!localDefault) {
            assertThat(url).matches("jdbc:postgresql://127\\.0\\.0\\.1:[1-9][0-9]{0,4}/fb_history_test");
        }
        var dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        var fixtureJdbc = new JdbcTemplate(dataSource);
        assertThat(fixtureJdbc.queryForObject("SELECT current_database()", String.class))
                .isEqualTo(localDefault ? "sharkat" : "fb_history_test");
        jdbc = fixtureJdbc;
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            try {
                statement.execute(Files.readString(Path.of("src/main/resources/db/focusbuddy/V001__create_core_tables.sql"))
                        .replace("focusbuddy", schema));
                statement.execute(Files.readString(Path.of("src/main/resources/db/focusbuddy/V005__task_deadlines.sql"))
                        .replace("focusbuddy", schema));
            } catch (Exception failure) {
                statement.execute("ROLLBACK");
                throw failure;
            }
        }
        users = new AppUserRepository(jdbc, schema);
        tasks = new TaskRepository(jdbc, schema);
        sessions = new FocusSessionRepository(jdbc, schema);
        events = new TaskEventRepository(jdbc, schema, json);
        CurrentUserProvider identity = () -> users.findById(owner.get()).orElse(null);
        transactions = new DataSourceTransactionManager(dataSource);
        business = new BusinessDataService(identity, users, tasks, sessions, events, transactions);
        timing = new FocusSessionService(identity, users, tasks, sessions, events, transactions, Clock.systemUTC());
        history = new TaskHistoryService(identity, users, events);
        evidence = new EvidenceValidationService(identity, users, events);
        details = new TaskEventService(identity, users, events, json);
        statistics = new StatisticsService(identity, users, tasks, sessions, events, transactions);
    }

    @BeforeEach
    void createFreshGeneratedUsersWithoutClearingOtherTests() {
        userA = newUser();
        userB = newUser();
        owner.set(userA);
    }

    private long newUser() {
        return jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('History test') RETURNING id", Long.class);
    }

    private TaskDetails task(String category) {
        return business.createTask(new CreateTaskCommand(UUID.randomUUID(), "Task " + category, category, List.of("Open notes", "Read first page")));
    }

    private TaskEvent report(TaskDetails task, Long session, boolean started) {
        return business.reportFeedback(task.task().id(), new FeedbackRequest(session, started));
    }

    @Test
    void planningEvidenceUsesExactlyTheSelectedEventAndItsExplicitSession() {
        var task = task("study");
        var step = task.steps().getFirst();
        var session = business.createSession(new CreateSessionCommand(task.task().id(), step.id(), 60));
        var selected = report(task, session.id(), false);
        var newer = report(task, session.id(), false);
        var started = report(task, session.id(), true);
        var unbound = report(task, null, false);
        var taskSession = business.createSession(new CreateSessionCommand(task.task().id(), null, 60));
        var taskScoped = report(task, taskSession.id(), false);

        assertThat(history.findNotStartedFeedbackEvidence(selected.id())).contains(new NotStartedFeedbackEvidence(
                selected.id(), task.task().id(), step.id(), session.id(), selected.createdAt(), "USER_REPORTED_NOT_STARTED"));
        assertThat(history.findNotStartedFeedbackEvidence(newer.id())).get().extracting(NotStartedFeedbackEvidence::eventId)
                .isEqualTo(newer.id());
        assertThat(history.findNotStartedFeedbackEvidence(unbound.id())).contains(new NotStartedFeedbackEvidence(
                unbound.id(), task.task().id(), null, null, unbound.createdAt(), "USER_REPORTED_NOT_STARTED"));
        assertThat(history.findNotStartedFeedbackEvidence(taskScoped.id())).contains(new NotStartedFeedbackEvidence(
                taskScoped.id(), task.task().id(), null, taskSession.id(), taskScoped.createdAt(), "USER_REPORTED_NOT_STARTED"));
        assertThat(history.findNotStartedFeedbackEvidence(started.id())).isEmpty();
        assertThat(history.findNotStartedFeedbackEvidence(Long.MAX_VALUE)).isEmpty();

        jdbc.update("UPDATE " + schema + ".task SET status='IN_PROGRESS' WHERE id=?", task.task().id());
        assertThat(history.findNotStartedFeedbackEvidence(selected.id())).isPresent();
        owner.set(userB);
        assertThat(history.findNotStartedFeedbackEvidence(selected.id())).isEmpty();
    }

    @Test
    void planningEvidenceRejectsASessionStepFromAnotherTask() {
        var task = task("study");
        var session = business.createSession(new CreateSessionCommand(task.task().id(), task.steps().getFirst().id(), 60));
        var selected = report(task, session.id(), false);
        var unrelatedStep = task("other").steps().getFirst();

        // The V001 step foreign key is deferred. Check the inconsistent association before rolling back.
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.update("UPDATE " + schema + ".focus_session SET step_id=? WHERE id=?", unrelatedStep.id(), session.id());
            assertThat(history.findNotStartedFeedbackEvidence(selected.id())).isEmpty();
        });
        assertThat(history.findNotStartedFeedbackEvidence(selected.id())).isPresent();
    }

    @Test
    void returnsRealFeedbackAndOnlyItsExplicitSessionContextWithoutSettlingAnExpiredTimer() {
        var task = task("study");
        var session = timing.startNew(task.task().id(), task.steps().getFirst().id(), 300, UUID.randomUUID());
        var now = OffsetDateTime.now();
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,due_at=?,updated_at=? WHERE id=? AND user_id=?",
                now.minusMinutes(7), now.minusMinutes(6), now.minusMinutes(1), now, session.id(), userA);
        var yes = report(task, session.id(), true);
        var no = report(task, null, false);
        var beforeSession = jdbc.queryForObject("SELECT to_jsonb(s)::text FROM " + schema + ".focus_session s WHERE id=?", String.class, session.id());
        long beforeEvents = jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=?", Long.class, userA);
        var found = history.findRecent("study", 2);
        assertThat(found).extracting(TaskHistoryEntry::eventId).containsExactly(no.id(), yes.id());
        var negative = found.getFirst();
        assertThat(negative.reportedStarted()).isFalse();
        assertThat(negative.sessionId()).isNull();
        assertThat(negative.plannedDurationSeconds()).isNull();
        var positive = found.getLast();
        assertThat(positive.eventTime().toInstant()).isEqualTo(yes.createdAt().toInstant());
        assertThat(positive.eventType()).isEqualTo("USER_REPORTED_STARTED");
        assertThat(positive.taskId()).isEqualTo(task.task().id());
        assertThat(positive.category()).isEqualTo("study");
        assertThat(positive.taskTitle()).isEqualTo(task.task().title());
        assertThat(positive.currentTaskStatus()).isEqualTo(TaskStatus.TODO);
        assertThat(positive.reportedStarted()).isTrue();
        assertThat(positive.sessionId()).isEqualTo(session.id());
        assertThat(positive.plannedDurationSeconds()).isEqualTo(300);
        assertThat(jdbc.queryForObject("SELECT to_jsonb(s)::text FROM " + schema + ".focus_session s WHERE id=?", String.class, session.id()))
                .isEqualTo(beforeSession);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=?", Long.class, userA)).isEqualTo(beforeEvents);
    }

    @Test
    void filtersOwnerAndCategoryThenOrdersByTimeAndIdWithAHardTenRowLimit() {
        var study = task("study");
        var feedback = new ArrayList<TaskEvent>();
        for (int index = 0; index < 13; index++) feedback.add(report(study, null, index % 2 == 0));
        var tie = feedback.getFirst().createdAt();
        jdbc.update("UPDATE " + schema + ".task_event SET created_at=? WHERE user_id=? AND event_type LIKE 'USER_REPORTED_%'", tie, userA);
        jdbc.update("UPDATE " + schema + ".task_event SET created_at=? WHERE id=?", feedback.getLast().createdAt(), feedback.getFirst().id());
        report(task("work"), null, true);
        owner.set(userB);
        report(task("study"), null, true);
        owner.set(userA);
        var expected = new ArrayList<Long>();
        expected.add(feedback.getFirst().id());
        expected.addAll(feedback.subList(1, feedback.size()).stream().map(TaskEvent::id).sorted(Comparator.reverseOrder()).toList());
        assertThat(history.findRecent("study", 3)).extracting(TaskHistoryEntry::eventId).containsExactlyElementsOf(expected.subList(0, 3));
        assertThat(history.findRecent("study", 10)).extracting(TaskHistoryEntry::eventId).containsExactlyElementsOf(expected.subList(0, 10));
        assertThat(events.findRecentFeedback(userA, "study", 1)).hasSize(1);
        assertThatIllegalArgumentException().isThrownBy(() -> events.findRecentFeedback(userA, "study", 11));
        assertThatIllegalArgumentException().isThrownBy(() -> events.findRecentFeedback(userA, "study", 0));
    }

    @Test
    void taskCreationCompletionAndTimerEndingAreNotSelfReportedSuccess() {
        var task = task("study");
        var session = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        timing.end(session.id());
        business.completeTask(task.task().id());
        assertThat(history.findRecent("study", 10)).isEmpty();
        assertThat(history.findRecent("unmatched", 5)).isEmpty();
        owner.set(userB);
        assertThat(history.findRecent("study", 5)).isEmpty();
    }

    @Test
    void invalidPayloadsAndSystemActorsAreExcludedBeforeApplyingTheLimit() throws Exception {
        var task = task("study");
        var valid = report(task, null, false);
        for (String payload : List.of("{}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":true,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":false,\"source\":\"MODEL\"}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":999,\"reported_started\":false,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":999999,\"session_id\":null,\"reported_started\":false,\"source\":\"USER\"}",
                "{\"schema_version\":2,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":false,\"source\":\"USER\"}",
                "{\"schema_version\":[1],\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":false,\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":[false],\"source\":\"USER\"}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":false,\"source\":[\"USER\"]}",
                "{\"schema_version\":1,\"task_id\":" + task.task().id() + ",\"session_id\":null,\"reported_started\":\"false\",\"source\":\"USER\"}")) {
            Long invalidId = jdbc.queryForObject("INSERT INTO " + schema + ".task_event(user_id,task_id,event_type,actor_type,payload_json)"
                            + " VALUES (?,?,'USER_REPORTED_NOT_STARTED','USER',?::jsonb) RETURNING id", Long.class, userA, task.task().id(), payload);
            assertThat(events.findFeedbackEvidence(userA, invalidId)).isEmpty();
            assertThat(history.findNotStartedFeedbackEvidence(invalidId)).isEmpty();
        }
        Long systemId = jdbc.queryForObject("INSERT INTO " + schema + ".task_event(user_id,task_id,event_type,actor_type,payload_json)"
                        + " VALUES (?,?,'USER_REPORTED_NOT_STARTED','SYSTEM',?::jsonb) RETURNING id", Long.class,
                userA, task.task().id(), json.writeValueAsString(valid.payload()));
        assertThat(history.findNotStartedFeedbackEvidence(systemId)).isEmpty();
        // An omitted nullable session reference is also a valid unbound DTO representation.
        jdbc.update("UPDATE " + schema + ".task_event SET payload_json=payload_json-'session_id' WHERE id=?", valid.id());
        assertThat(history.findRecent("study", 1)).extracting(TaskHistoryEntry::eventId).containsExactly(valid.id());
        assertThat(history.findRecent("study", 10)).hasSize(1);
    }

    @Test
    void deletingAnEventSessionOrTaskRemovesItsEvidenceFromSubsequentReads() {
        var task = task("study");
        var session = business.createSession(new CreateSessionCommand(task.task().id(), null, 60));
        report(task, session.id(), true);
        var unbound = report(task, null, false);
        assertThat(history.findRecent("study", 10)).hasSize(2);
        jdbc.update("DELETE FROM " + schema + ".focus_session WHERE id=? AND user_id=?", session.id(), userA);
        assertThat(history.findRecent("study", 10)).extracting(TaskHistoryEntry::eventId).containsExactly(unbound.id());
        jdbc.update("DELETE FROM " + schema + ".task_event WHERE id=? AND user_id=?", unbound.id(), userA);
        assertThat(history.findRecent("study", 10)).isEmpty();
        report(task, null, true);
        jdbc.update("DELETE FROM " + schema + ".task WHERE id=? AND user_id=?", task.task().id(), userA);
        assertThat(history.findRecent("study", 10)).isEmpty();
    }

    @Test
    void terminalTaskStatusDoesNotRewriteTheUsersOriginalFeedback() {
        var cancelled = task("study");
        var yes = report(cancelled, null, true);
        var beforeCancellation = report(cancelled, null, false);
        business.cancelTask(cancelled.task().id());
        var completed = task("study");
        var no = report(completed, null, false);
        business.completeTask(completed.task().id());
        var found = history.findRecent("study", 10);
        assertThat(found).extracting(TaskHistoryEntry::eventId).containsExactly(no.id(), beforeCancellation.id(), yes.id());
        assertThat(found.getFirst().currentTaskStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(found.getFirst().reportedStarted()).isFalse();
        assertThat(found.getLast().currentTaskStatus()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(found.getLast().reportedStarted()).isTrue();
        assertThat(history.findNotStartedFeedbackEvidence(no.id())).isEmpty();
        assertThat(history.findNotStartedFeedbackEvidence(beforeCancellation.id())).isEmpty();
    }

    @Test
    void citationValidationReturnsFreshRealFactsWithoutChangingRowsOrRewritingTheSelfReport() {
        var task = task("study");
        var reported = report(task, null, false);
        business.completeTask(task.task().id());
        var shown = snapshot(reported.id());
        var before = jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(e) ORDER BY e.id)::text FROM " + schema
                + ".task_event e WHERE user_id=?", String.class, userA);
        var verified = evidence.validate(answer(shown, false), List.of(shown));
        assertThat(verified).containsExactly(shown);
        assertThat(verified.getFirst().currentTaskStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(verified.getFirst().reportedStarted()).isFalse();
        assertThat(jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(e) ORDER BY e.id)::text FROM " + schema
                + ".task_event e WHERE user_id=?", String.class, userA)).isEqualTo(before);
        assertThat(evidence.validate(new FocusBuddyAgentOutput("通用建议", List.of(), List.of()), List.of())).isEmpty();
    }

    @Test
    void citationsRejectWrongClaimsChangedPayloadAndStaleTaskContext() {
        var task = task("study");
        var reported = report(task, null, false);
        var shown = snapshot(reported.id());
        invalidCitation(() -> evidence.validate(answer(shown, true), List.of(shown)));
        jdbc.update("UPDATE " + schema + ".task_event SET payload_json=jsonb_set(payload_json,'{reported_started}','true') WHERE id=?", reported.id());
        invalidCitation(() -> evidence.validate(answer(shown, false), List.of(shown)));
        jdbc.update("UPDATE " + schema + ".task_event SET payload_json=?::jsonb WHERE id=?", reported.payload().toString(), reported.id());
        jdbc.update("UPDATE " + schema + ".task SET title='Changed title' WHERE id=?", task.task().id());
        invalidCitation(() -> evidence.validate(answer(shown, false), List.of(shown)));
    }

    @Test
    void citationsCannotUseForeignNeverSuppliedOrNonFeedbackEvents() {
        var current = report(task("study"), null, false);
        var shown = snapshot(current.id());
        invalidCitation(() -> evidence.validate(answer(shown, false), List.of()));
        owner.set(userB);
        var foreign = snapshot(report(task("study"), null, true).id());
        owner.set(userA);
        invalidCitation(() -> evidence.validate(answer(foreign, true), List.of(foreign)));
        long creation = jdbc.queryForObject("SELECT id FROM " + schema + ".task_event WHERE user_id=? AND event_type='TASK_CREATED' LIMIT 1", Long.class, userA);
        assertThat(events.findFeedbackEvidence(userA, creation)).isEmpty();
        assertThat(events.findFeedbackEvidence(userA, Long.MAX_VALUE)).isEmpty();
        var stale = new EvidenceValidationService(() -> new AppUser(userA, "Cached", UserStatus.ACTIVE), users, events);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertThatThrownBy(() -> stale.validate(answer(shown, false), List.of(shown)))
                .isInstanceOfSatisfying(BusinessDataException.class, failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
    }

    @Test
    void deletingAnEventLinkedSessionOrTaskInvalidatesPreviouslySuppliedCitations() {
        var task = task("study");
        var session = business.createSession(new CreateSessionCommand(task.task().id(), null, 60));
        var bound = snapshot(report(task, session.id(), true).id());
        jdbc.update("DELETE FROM " + schema + ".focus_session WHERE id=?", session.id());
        invalidCitation(() -> evidence.validate(answer(bound, true), List.of(bound)));
        var unbound = snapshot(report(task, null, false).id());
        jdbc.update("DELETE FROM " + schema + ".task_event WHERE id=?", Long.parseLong(unbound.eventId()));
        invalidCitation(() -> evidence.validate(answer(unbound, false), List.of(unbound)));
        var beforeTaskDelete = snapshot(report(task, null, true).id());
        jdbc.update("DELETE FROM " + schema + ".task WHERE id=?", task.task().id());
        invalidCitation(() -> evidence.validate(answer(beforeTaskDelete, true), List.of(beforeTaskDelete)));
    }

    @Test
    void detailHttpReturnsRealTaskTimeTypeAndSanitizedPayloadWithoutWritingOrSettlingTimers() throws Exception {
        var task = task("study");
        var session = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        var feedback = report(task, session.id(), false);
        jdbc.update("UPDATE " + schema + ".task_event SET payload_json=payload_json || '{\"dialogue\":\"private chat\",\"user_id\":999}'::jsonb WHERE id=?", feedback.id());
        var now = OffsetDateTime.now();
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,due_at=?,updated_at=? WHERE id=?",
                now.minusMinutes(3), now.minusMinutes(2), now.minusMinutes(1), now, session.id());
        var before = jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(e) ORDER BY id)::text FROM " + schema + ".task_event e WHERE user_id=?", String.class, userA);
        var client = MockMvcBuilders.standaloneSetup(new TaskEventController(details)).setControllerAdvice(new TaskEventExceptionHandler()).build();
        var response = client.perform(get("/focusbuddy/events/" + feedback.id()).header("X-User-Id", userB))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.event_id").value(Long.toString(feedback.id())))
                .andExpect(jsonPath("$.task_id").value(Long.toString(task.task().id())))
                .andExpect(jsonPath("$.session_id").value(Long.toString(session.id())))
                .andExpect(jsonPath("$.event_type").value("USER_REPORTED_NOT_STARTED"))
                .andExpect(jsonPath("$.payload.reported_started").value(false))
                .andExpect(jsonPath("$.payload.dialogue").doesNotExist()).andExpect(jsonPath("$.user_id").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(OffsetDateTime.parse(json.readTree(response).path("event_time").textValue()).toInstant()).isEqualTo(feedback.createdAt().toInstant());
        assertThat(jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(e) ORDER BY id)::text FROM " + schema + ".task_event e WHERE user_id=?", String.class, userA)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".focus_session WHERE id=?", String.class, session.id())).isEqualTo("RUNNING");
    }

    @Test
    void detailsExposeProducedTaskStepAndTimerFactsWithoutTreatingExpiryAsUserSuccess() {
        var task = task("study");
        var session = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        timing.pause(session.id());
        timing.resume(session.id());
        timing.end(session.id());
        business.completeStep(task.task().id(), task.steps().getFirst().id());
        business.completeTask(task.task().id());
        var produced = jdbc.queryForList("SELECT id FROM " + schema + ".task_event WHERE task_id=? ORDER BY id", Long.class, task.task().id());
        assertThat(produced).hasSize(8);
        for (long id : produced) {
            var result = details.get(id);
            assertThat(result.eventId()).isEqualTo(Long.toString(id));
            assertThat(result.currentTaskStatus()).isEqualTo(TaskStatus.COMPLETED);
            assertThat(result.payload().has("reported_started")).isFalse();
        }
        var second = task("study");
        var expiring = timing.startNew(second.task().id(), null, 60, UUID.randomUUID());
        var now = OffsetDateTime.now();
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,due_at=?,updated_at=? WHERE id=?",
                now.minusMinutes(3), now.minusMinutes(2), now.minusMinutes(1), now, expiring.id());
        timing.expireIfDue(expiring.id());
        long expiry = jdbc.queryForObject("SELECT id FROM " + schema + ".task_event WHERE session_id=? AND event_type='SESSION_ENDED'", Long.class, expiring.id());
        assertThat(details.get(expiry).payload().path("end_reason").textValue()).isEqualTo("EXPIRED");
        assertThat(details.get(expiry).payload().path("scheduled_due_at").isTextual()).isTrue();
        assertThat(details.get(expiry).currentTaskStatus()).isEqualTo(TaskStatus.TODO);
    }

    @Test
    void detailHttpHidesForeignMissingDeletedAndInvalidEventsWithTheSameNotFoundBody() throws Exception {
        var ownTask = task("study");
        var own = report(ownTask, null, true);
        owner.set(userB);
        var foreign = report(task("study"), null, true);
        owner.set(userA);
        jdbc.update("UPDATE " + schema + ".task_event SET payload_json='{}'::jsonb WHERE id=?", own.id());
        var client = MockMvcBuilders.standaloneSetup(new TaskEventController(details)).setControllerAdvice(new TaskEventExceptionHandler()).build();
        String expected = null;
        for (long id : new long[] {own.id(), foreign.id(), Long.MAX_VALUE}) {
            var body = client.perform(get("/focusbuddy/events/" + id)).andExpect(status().isNotFound())
                    .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
            if (expected == null) expected = body;
            assertThat(body).isEqualTo(expected);
        }
        var unbound = report(ownTask, null, false);
        details.get(unbound.id());
        jdbc.update("DELETE FROM " + schema + ".task_event WHERE id=?", unbound.id());
        invalidCitation(() -> details.get(unbound.id()));
        var session = business.createSession(new CreateSessionCommand(ownTask.task().id(), null, 60));
        var bound = report(ownTask, session.id(), true);
        details.get(bound.id());
        jdbc.update("DELETE FROM " + schema + ".focus_session WHERE id=?", session.id());
        invalidCitation(() -> details.get(bound.id()));
        var last = report(ownTask, null, true);
        jdbc.update("DELETE FROM " + schema + ".task WHERE id=?", ownTask.task().id());
        invalidCitation(() -> details.get(last.id()));
    }

    @Test
    void staleActiveIdentityCannotReadDetailsAfterAccountIsDisabled() {
        var event = report(task("study"), null, true);
        var stale = new TaskEventService(() -> new AppUser(userA, "Cached", UserStatus.ACTIVE), users, events, json);
        stale.get(event.id());
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertThatThrownBy(() -> stale.get(event.id())).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
    }

    private StatisticsRange statisticsRange() {
        return new StatisticsRange(OffsetDateTime.parse("2026-10-01T00:00Z"), OffsetDateTime.parse("2026-10-02T00:00Z"));
    }

    private void reportTime(TaskEvent event, OffsetDateTime time) {
        jdbc.update("UPDATE " + schema + ".task_event SET created_at=? WHERE id=?", time, event.id());
    }

    private void completionTime(TaskDetails task, OffsetDateTime time) {
        jdbc.update("UPDATE " + schema + ".task SET created_at=?,completed_at=? WHERE id=?",
                time.minusDays(1), time, task.task().id());
    }

    @Test
    void statisticsSeparateUnitsRespectBothTimeBoundariesAndDoNotCountCancelledSessions() {
        var range = statisticsRange();
        var task = task("study");
        reportTime(report(task, null, true), range.from());
        reportTime(report(task, null, true), range.from().plusHours(1));
        reportTime(report(task, null, false), range.from().plusHours(2));
        reportTime(report(task, null, false), range.from().minusNanos(1000));
        reportTime(report(task, null, true), range.to());
        var ended = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        timing.end(ended.id());
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,ended_at=? WHERE id=?",
                range.from().minusHours(2), range.from().minusHours(1), range.from(), ended.id());
        var expired = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,due_at=? WHERE id=?",
                range.from().minusHours(2), range.from().minusHours(1), range.from().plusHours(1), expired.id());
        timing.expireIfDue(expired.id());
        var excluded = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        timing.end(excluded.id());
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,ended_at=? WHERE id=?",
                range.from(), range.from(), range.to(), excluded.id());
        var cancelled = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        timing.cancel(cancelled.id());
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,ended_at=? WHERE id=?",
                range.from(), range.from(), range.from().plusHours(1), cancelled.id());
        business.completeTask(task.task().id());
        completionTime(task, range.from());
        var completedAtTo = task("work");
        business.completeTask(completedAtTo.task().id());
        completionTime(completedAtTo, range.to());
        var beforeFrom = task("work");
        business.completeTask(beforeFrom.task().id());
        completionTime(beforeFrom, range.from().minusNanos(1000));
        var found = statistics.overview(range);
        assertThat(found.tasks().completedCount()).isEqualTo(1);
        assertThat(found.sessions()).isEqualTo(new StatisticsResponse.Sessions(1, 1));
        assertThat(found.selfReports()).isEqualTo(new StatisticsResponse.SelfReports(2, 1));
        var adjacent = statistics.overview(new StatisticsRange(range.to(), range.to().plusDays(1)));
        assertThat(adjacent.tasks().completedCount()).isEqualTo(1);
        assertThat(adjacent.sessions()).isEqualTo(new StatisticsResponse.Sessions(0, 1));
        assertThat(adjacent.selfReports()).isEqualTo(new StatisticsResponse.SelfReports(1, 0));
    }

    @Test
    void statisticsHttpUsesExplicitOffsetRangeAndReturnsZerosForTheOtherUser() throws Exception {
        var range = statisticsRange();
        var task = task("study");
        reportTime(report(task, null, false), range.from());
        business.completeTask(task.task().id());
        completionTime(task, range.from());
        var client = MockMvcBuilders.standaloneSetup(new StatisticsController(statistics))
                .setControllerAdvice(new StatisticsExceptionHandler()).build();
        client.perform(get("/focusbuddy/stats/overview").param("from", "2026-10-01T08:00+08:00").param("to", "2026-10-02T08:00+08:00")
                        .header("X-User-Id", userB)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.from").value(range.from().toString()))
                .andExpect(jsonPath("$.tasks.completed_count").value(1)).andExpect(jsonPath("$.self_reports.not_started_count").value(1))
                .andExpect(jsonPath("$.sessions.expired_count").value(0));
        owner.set(userB);
        client.perform(get("/focusbuddy/stats/overview").param("from", range.from().toString()).param("to", range.to().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tasks.completed_count").value(0))
                .andExpect(jsonPath("$.sessions.expired_count").value(0)).andExpect(jsonPath("$.sessions.user_ended_count").value(0))
                .andExpect(jsonPath("$.self_reports.started_count").value(0)).andExpect(jsonPath("$.self_reports.not_started_count").value(0));
    }

    @Test
    void statisticsExcludeInvalidSystemFeedbackAndImmediatelyReflectDeletion() throws Exception {
        var range = statisticsRange();
        var task = task("study");
        var unbound = report(task, null, false);
        reportTime(unbound, range.from());
        var session = business.createSession(new CreateSessionCommand(task.task().id(), null, 60));
        reportTime(report(task, session.id(), true), range.from());
        jdbc.update("INSERT INTO " + schema + ".task_event(user_id,task_id,event_type,actor_type,payload_json,created_at) VALUES (?,?,'USER_REPORTED_NOT_STARTED','SYSTEM',?::jsonb,?)",
                userA, task.task().id(), unbound.payload().toString(), range.from());
        jdbc.update("INSERT INTO " + schema + ".task_event(user_id,task_id,event_type,actor_type,payload_json,created_at) VALUES (?,?,'USER_REPORTED_STARTED','USER','{}'::jsonb,?)",
                userA, task.task().id(), range.from());
        assertThat(statistics.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(1, 1));
        jdbc.update("DELETE FROM " + schema + ".focus_session WHERE id=?", session.id());
        assertThat(statistics.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(0, 1));
        jdbc.update("DELETE FROM " + schema + ".task_event WHERE id=?", unbound.id());
        assertThat(statistics.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(0, 0));
        reportTime(report(task, null, true), range.from());
        business.completeTask(task.task().id());
        completionTime(task, range.from());
        assertThat(statistics.overview(range).tasks().completedCount()).isEqualTo(1);
        jdbc.update("DELETE FROM " + schema + ".task WHERE id=?", task.task().id());
        assertThat(statistics.overview(range).tasks().completedCount()).isZero();
        assertThat(statistics.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(0, 0));
    }

    @Test
    void statisticsReadDoesNotSettleOverdueTimersAndUsesBusinessExpiryInsteadOfProcessingTime() {
        var range = statisticsRange();
        var task = task("study");
        var running = timing.startNew(task.task().id(), null, 60, UUID.randomUUID());
        jdbc.update("UPDATE " + schema + ".focus_session SET created_at=?,start_at=?,due_at=? WHERE id=?",
                range.from().minusHours(1), range.from(), range.from().plusSeconds(60), running.id());
        var before = jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(e) ORDER BY id)::text FROM " + schema + ".task_event e WHERE user_id=?", String.class, userA);
        assertThat(statistics.overview(range).sessions()).isEqualTo(new StatisticsResponse.Sessions(0, 0));
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".focus_session WHERE id=?", String.class, running.id())).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(e) ORDER BY id)::text FROM " + schema + ".task_event e WHERE user_id=?", String.class, userA)).isEqualTo(before);
        timing.expireIfDue(running.id());
        assertThat(statistics.overview(range).sessions()).isEqualTo(new StatisticsResponse.Sessions(1, 0));
        assertThat(statistics.overview(range).tasks().completedCount()).isZero();
        assertThat(statistics.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(0, 0));
        assertThat(jdbc.queryForObject("SELECT created_at FROM " + schema + ".task_event WHERE session_id=? AND event_type='SESSION_ENDED'",
                OffsetDateTime.class, running.id()).isAfter(range.to())).isTrue();
    }

    @Test
    void statisticsUseOneRealReadOnlySnapshotEvenWhenAnotherConnectionAddsFeedback() throws Exception {
        var range = statisticsRange();
        var task = task("study");
        var original = report(task, null, true);
        reportTime(original, range.from());
        var racingTasks = new TaskRepository(jdbc, schema) {
            @Override
            public long countCompleted(long user, StatisticsRange window) {
                long count = super.countCompleted(user, window);
                assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
                assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
                try (var writer = Executors.newSingleThreadExecutor()) {
                    writer.submit(() -> jdbc.update("INSERT INTO " + schema + ".task_event(user_id,task_id,event_type,actor_type,payload_json,created_at) VALUES (?,?,'USER_REPORTED_STARTED','USER',?::jsonb,?)",
                            userA, task.task().id(), original.payload().toString(), range.from())).get(5, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new IllegalStateException("Concurrent statistics fixture failed", failure);
                }
                return count;
            }
        };
        var racing = new StatisticsService(() -> users.findById(userA).orElseThrow(), users, racingTasks, sessions, events, transactions);
        assertThat(racing.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(1, 0));
        assertThat(statistics.overview(range).selfReports()).isEqualTo(new StatisticsResponse.SelfReports(2, 0));
    }

    @Test
    void statisticsRejectSubMicrosecondHttpBoundariesRatherThanRoundingAcrossARealRecord() throws Exception {
        var range = statisticsRange();
        reportTime(report(task("study"), null, true), range.from());
        assertThat(statistics.overview(range).selfReports().startedCount()).isEqualTo(1);
        assertThat(statistics.overview(new StatisticsRange(range.from().plusNanos(1000), range.to())).selfReports().startedCount()).isZero();
        assertThat(statistics.overview(new StatisticsRange(range.from().minusNanos(1000), range.from())).selfReports().startedCount()).isZero();
        assertThat(statistics.overview(new StatisticsRange(range.from(), range.from().plusNanos(1000))).selfReports().startedCount()).isEqualTo(1);
        var client = MockMvcBuilders.standaloneSetup(new StatisticsController(statistics))
                .setControllerAdvice(new StatisticsExceptionHandler()).build();
        client.perform(get("/focusbuddy/stats/overview").param("from", range.from().plusNanos(1).toString()).param("to", range.to().toString()))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.self_reports").doesNotExist());
        client.perform(get("/focusbuddy/stats/overview").param("from", range.from().minusNanos(1000).toString()).param("to", range.from().plusNanos(1).toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.self_reports").doesNotExist());
    }

    @Test
    void statisticsRejectAStoredDisabledUserEvenWithACachedActiveIdentity() {
        var stale = new StatisticsService(() -> new AppUser(userA, "Cached", UserStatus.ACTIVE), users, tasks, sessions, events, transactions);
        stale.overview(statisticsRange());
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertThatThrownBy(() -> stale.overview(statisticsRange())).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
    }

    private RecentTaskRecordsTool.Evidence snapshot(long eventId) {
        return RecentTaskRecordsTool.Evidence.from(events.findFeedbackEvidence(owner.get(), eventId).orElseThrow());
    }

    private FocusBuddyAgentOutput answer(RecentTaskRecordsTool.Evidence shown, boolean started) {
        return new FocusBuddyAgentOutput("可以先打开资料。", List.of(shown.eventId()),
                List.of(new FocusBuddyAgentOutput.Claim(shown.eventId(), shown.taskId(), started)));
    }

    private static void invalidCitation(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.NOT_FOUND));
    }

    @Test
    void categoryIsAQuotedSqlParameterAndAnUnavailableStoredUserCannotReadHistory() {
        String category = "study' OR 1=1 --";
        var feedback = report(task(category), null, true);
        report(task("study"), null, false);
        assertThat(history.findRecent(category, 10)).extracting(TaskHistoryEntry::eventId).containsExactly(feedback.id());
        var staleIdentity = new TaskHistoryService(() -> new AppUser(userA, "Cached identity", UserStatus.ACTIVE), users, events);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertThatThrownBy(() -> staleIdentity.findRecent("study", 10)).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.FORBIDDEN));
    }

    @AfterAll
    void removeOnlyThisTestsSchema() {
        owner.remove();
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, schema)).isZero();
        }
    }
}
