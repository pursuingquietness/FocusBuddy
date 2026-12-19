package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.dto.*;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import com.sharkat.aiagent.focusbuddy.model.*;
import com.sharkat.aiagent.focusbuddy.repository.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessDataPostgresTest {
    private final String schema = "focusbuddy_business_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper();
    private final ThreadLocal<Long> identity = new ThreadLocal<>();
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private AppUserRepository users;
    private TaskRepository tasks;
    private FocusSessionRepository sessions;
    private TaskEventRepository events;
    private BusinessDataService service;
    private long userA;
    private long userB;

    @BeforeAll
    void createOnlyThisTestsSchemaFromRealMigration() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        BusinessTestMigrations.apply(jdbc, schema);
        users = new AppUserRepository(jdbc, schema);
        tasks = new TaskRepository(jdbc, schema);
        sessions = new FocusSessionRepository(jdbc, schema);
        events = new TaskEventRepository(jdbc, schema, json);
    }

    @BeforeEach
    void useFreshGeneratedUserIdsWithoutClearingOtherTests() {
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Test A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Test B') RETURNING id", Long.class);
        identity.set(userA);
        service = service(tasks, events);
    }

    private BusinessDataService service(TaskRepository taskRepository, TaskEventRepository eventRepository) {
        return new BusinessDataService(() -> users.findById(identity.get() == null ? userA : identity.get()).orElseThrow(),
                users, taskRepository, sessions, eventRepository, new DataSourceTransactionManager(dataSource), new AgentTaskConfirmationRepository(jdbc, schema));
    }

    private CreateTaskCommand command(UUID key) {
        return new CreateTaskCommand(key, "准备组会 😀", null, List.of("Read notes", "Write slides"));
    }

    private TaskDetails task() {
        return service.createTask(command(UUID.randomUUID()));
    }

    private long count(String table, long owner) {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + "." + table + " WHERE user_id=?", Long.class, owner);
    }

    private long eventId(String type) {
        return jdbc.queryForObject("SELECT id FROM " + schema + ".task_event WHERE user_id=? AND event_type=? ORDER BY id DESC LIMIT 1",
                Long.class, identity.get(), type);
    }

    private void assertReason(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, BusinessDataException.Reason reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

    @Test
    void taskStepsAndTypedCreationEventCommitAndRoundTripTogether() {
        var saved = task();
        var read = service.getTask(saved.task().id()).orElseThrow();
        assertThat(read).isEqualTo(saved);
        assertThat(read.task().title()).isEqualTo("准备组会 😀");
        assertThat(read.task().category()).isEqualTo("general");
        assertThat(read.task().status()).isEqualTo(TaskStatus.TODO);
        assertThat(read.task().version()).isZero();
        assertThat(read.task().completedAt()).isNull();
        assertThat(read.task().createdAt()).isNotNull();
        assertThat(read.steps()).extracting(TaskStep::stepOrder).containsExactly(1, 2);
        assertThat(read.steps()).extracting(TaskStep::description).containsExactly("Read notes", "Write slides");
        assertThat(read.steps()).allSatisfy(step -> {
            assertThat(step.userId()).isEqualTo(userA);
            assertThat(step.taskId()).isEqualTo(read.task().id());
            assertThat(step.status()).isEqualTo(StepStatus.TODO);
            assertThat(service.getStep(read.task().id(), step.id())).contains(step);
        });
        var event = service.getEvent(eventId("TASK_CREATED")).orElseThrow();
        assertThat(event.taskId()).isEqualTo(saved.task().id());
        assertThat(event.sessionId()).isNull();
        assertThat(event.actorType()).isEqualTo("USER");
        assertThat(event.payload().path("schema_version").asInt()).isEqualTo(1);
        assertThat(event.payload().path("initial_status").asText()).isEqualTo("TODO");
        assertThat(event.payload().path("confirmation_source").asText()).isEqualTo("USER_CONFIRMATION");
        assertThat(event.payload().path("task_id").asLong()).isEqualTo(saved.task().id());
        var payloadStepIds = new java.util.ArrayList<Long>();
        event.payload().path("step_ids").forEach(id -> {
            assertThat(id.isIntegralNumber()).isTrue();
            payloadStepIds.add(id.longValue());
        });
        assertThat(payloadStepIds).containsExactlyElementsOf(saved.steps().stream().map(TaskStep::id).toList());
        assertThat(count("task", userA)).isEqualTo(1);
        assertThat(count("task_step", userA)).isEqualTo(2);
        assertThat(count("task_event", userA)).isEqualTo(1);
    }

    @Test
    void replayUsesOriginalFingerprintAndReturnsCurrentTaskWithoutAnotherEvent() {
        var input = command(UUID.randomUUID());
        var saved = service.createTask(input);
        assertThat(service.createTask(new CreateTaskCommand(input.requestId(), " " + input.title(), " general ",
                List.of(" Read notes ", "Write slides")))).isEqualTo(saved);
        jdbc.update("UPDATE " + schema + ".task SET title='Edited', version=version+1, updated_at=clock_timestamp() WHERE id=? AND user_id=?",
                saved.task().id(), userA);
        var replayed = service.createTask(input);
        assertThat(replayed.task().title()).isEqualTo("Edited");
        assertThat(replayed.task().version()).isEqualTo(1);
        assertThat(replayed.task().requestFingerprint()).isEqualTo(input.fingerprint());
        assertThat(count("task", userA)).isEqualTo(1);
        assertThat(count("task_step", userA)).isEqualTo(2);
        assertThat(count("task_event", userA)).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentContentsConflictsButOtherUsersHaveIndependentKeys() {
        UUID key = UUID.randomUUID();
        var first = service.createTask(command(key));
        assertReason(() -> service.createTask(new CreateTaskCommand(key, "Different", null, command(key).steps())),
                BusinessDataException.Reason.CONFLICT);
        identity.set(userB);
        var second = service.createTask(command(key));
        assertThat(second.task().id()).isNotEqualTo(first.task().id());
        assertThat(second.task().userId()).isEqualTo(userB);
        assertThat(count("task_event", userA)).isEqualTo(1);
        assertThat(count("task_event", userB)).isEqualTo(1);
    }

    @Test
    void fiveStepsHaveConsecutiveOrderAndAreAllPersisted() {
        var saved = service.createTask(new CreateTaskCommand(UUID.randomUUID(), "Task", null,
                List.of("One", "Two", "Three", "Four", "Five")));
        assertThat(service.getTask(saved.task().id()).orElseThrow().steps())
                .extracting(TaskStep::stepOrder).containsExactly(1, 2, 3, 4, 5);
        assertThat(count("task_step", userA)).isEqualTo(5);
    }

    @Test
    void completingAStepCommitsItsStateAndOneTypedEvent() {
        var saved = task();
        long taskId = saved.task().id();
        long stepId = saved.steps().getFirst().id();
        var updated = service.completeStep(taskId, stepId);
        var step = updated.steps().getFirst();
        assertThat(step.status()).isEqualTo(StepStatus.COMPLETED);
        assertThat(step.completedAt()).isNotNull();
        assertThat(updated.task().status()).isEqualTo(TaskStatus.TODO);
        assertThat(updated.task().completedAt()).isNull();
        var event = service.getEvent(eventId("STEP_COMPLETED")).orElseThrow();
        assertThat(event.taskId()).isEqualTo(taskId);
        assertThat(event.sessionId()).isNull();
        assertThat(event.actorType()).isEqualTo("USER");
        assertThat(event.payload().path("schema_version").asInt()).isEqualTo(1);
        assertThat(event.payload().path("task_id").asLong()).isEqualTo(taskId);
        assertThat(event.payload().path("step_id").asLong()).isEqualTo(stepId);
        assertThat(event.payload().path("from_status").asText()).isEqualTo("TODO");
        assertThat(event.payload().path("to_status").asText()).isEqualTo("COMPLETED");
        assertThat(event.payload().path("source").asText()).isEqualTo("USER");
        assertThat(count("task_event", userA)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type LIKE 'USER_REPORTED_%'",
                Long.class, userA)).isZero();
    }

    @Test
    void replayingAStepCompletionReturnsTheSameStateWithoutAnotherEvent() {
        var saved = task();
        long taskId = saved.task().id();
        long stepId = saved.steps().getFirst().id();
        var first = service.completeStep(taskId, stepId);
        var replay = service.completeStep(taskId, stepId);
        assertThat(replay.steps().getFirst()).isEqualTo(first.steps().getFirst());
        assertThat(count("task_event", userA)).isEqualTo(2);
    }

    @Test
    void stepCompletionRejectsForeignStepsInactiveUsersAndTerminalTasks() {
        var owned = task();
        identity.set(userB);
        var foreign = service.createTask(command(UUID.randomUUID()));
        identity.set(userA);
        assertReason(() -> service.completeStep(foreign.task().id(), foreign.steps().getFirst().id()),
                BusinessDataException.Reason.NOT_FOUND);
        assertReason(() -> service.completeStep(owned.task().id(), foreign.steps().getFirst().id()),
                BusinessDataException.Reason.NOT_FOUND);
        jdbc.update("UPDATE " + schema + ".task SET status='CANCELLED' WHERE id=?", owned.task().id());
        assertReason(() -> service.completeStep(owned.task().id(), owned.steps().getFirst().id()),
                BusinessDataException.Reason.CONFLICT);
        var finished = task();
        jdbc.update("UPDATE " + schema + ".task SET status='COMPLETED', completed_at=clock_timestamp() WHERE id=?",
                finished.task().id());
        assertReason(() -> service.completeStep(finished.task().id(), finished.steps().getFirst().id()),
                BusinessDataException.Reason.CONFLICT);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.completeStep(owned.task().id(), owned.steps().getFirst().id()),
                BusinessDataException.Reason.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type='STEP_COMPLETED'",
                Long.class, userA)).isZero();
    }

    @Test
    void completingATaskSetsCompletionFieldsAndOneTypedEvent() {
        var saved = task();
        long taskId = saved.task().id();
        assertThat(saved.task().version()).isZero();
        var completed = service.completeTask(taskId);
        assertThat(completed.task().status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(completed.task().completedAt()).isNotNull();
        assertThat(completed.task().version()).isEqualTo(1);
        assertThat(completed.steps()).extracting(TaskStep::status)
                .containsOnly(StepStatus.TODO);
        var event = service.getEvent(eventId("TASK_COMPLETED")).orElseThrow();
        assertThat(event.taskId()).isEqualTo(taskId);
        assertThat(event.sessionId()).isNull();
        assertThat(event.actorType()).isEqualTo("USER");
        assertThat(event.payload().path("schema_version").asInt()).isEqualTo(1);
        assertThat(event.payload().path("task_id").asLong()).isEqualTo(taskId);
        assertThat(event.payload().path("from_status").asText()).isEqualTo("TODO");
        assertThat(event.payload().path("to_status").asText()).isEqualTo("COMPLETED");
        assertThat(event.payload().path("source").asText()).isEqualTo("USER");
        assertThat(count("task_event", userA)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type LIKE 'USER_REPORTED_%'",
                Long.class, userA)).isZero();

        var inProgress = task();
        jdbc.update("UPDATE " + schema + ".task SET status='IN_PROGRESS' WHERE id=?", inProgress.task().id());
        service.completeTask(inProgress.task().id());
        assertThat(service.getEvent(eventId("TASK_COMPLETED")).orElseThrow()
                .payload().path("from_status").asText()).isEqualTo("IN_PROGRESS");
    }

    @Test
    void replayingTaskCompletionReturnsTheSameStateWithoutAnotherEvent() {
        var saved = task();
        long taskId = saved.task().id();
        var first = service.completeTask(taskId);
        var replay = service.completeTask(taskId);
        assertThat(replay.task()).isEqualTo(first.task());
        assertThat(replay.steps()).isEqualTo(first.steps());
        assertThat(count("task_event", userA)).isEqualTo(2);
    }

    @Test
    void taskCompletionRejectsCancelledForeignAndDisabledContexts() {
        var cancelled = task();
        jdbc.update("UPDATE " + schema + ".task SET status='CANCELLED' WHERE id=?", cancelled.task().id());
        assertReason(() -> service.completeTask(cancelled.task().id()), BusinessDataException.Reason.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT completed_at FROM " + schema + ".task WHERE id=?", Object.class,
                cancelled.task().id())).isNull();

        identity.set(userB);
        var foreign = service.createTask(command(UUID.randomUUID()));
        identity.set(userA);
        assertReason(() -> service.completeTask(foreign.task().id()), BusinessDataException.Reason.NOT_FOUND);

        var owned = task();
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.completeTask(owned.task().id()), BusinessDataException.Reason.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type='TASK_COMPLETED'",
                Long.class, userA)).isZero();
    }

    @Test
    void cancellingATaskCommitsItsStateAndOneTypedEvent() {
        var saved = task();
        long taskId = saved.task().id();
        var cancelled = service.cancelTask(taskId);
        assertThat(cancelled.task().status()).isEqualTo(TaskStatus.CANCELLED);
        assertThat(cancelled.task().completedAt()).isNull();
        assertThat(cancelled.task().version()).isEqualTo(1);
        assertThat(cancelled.steps()).extracting(TaskStep::status).containsOnly(StepStatus.TODO);
        var event = service.getEvent(eventId("TASK_CANCELLED")).orElseThrow();
        assertThat(event.taskId()).isEqualTo(taskId);
        assertThat(event.sessionId()).isNull();
        assertThat(event.actorType()).isEqualTo("USER");
        assertThat(event.payload().path("schema_version").asInt()).isEqualTo(1);
        assertThat(event.payload().path("task_id").asLong()).isEqualTo(taskId);
        assertThat(event.payload().path("from_status").asText()).isEqualTo("TODO");
        assertThat(event.payload().path("to_status").asText()).isEqualTo("CANCELLED");
        assertThat(event.payload().path("source").asText()).isEqualTo("USER");
        assertThat(count("task_event", userA)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type LIKE 'USER_REPORTED_%'",
                Long.class, userA)).isZero();
    }

    @Test
    void taskCancellationIsBlockedWhileItsOpenSessionIsStillRunning() {
        var saved = task();
        long taskId = saved.task().id();
        long sessionId = openRunningSession(taskId);
        assertReason(() -> service.cancelTask(taskId), BusinessDataException.Reason.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task WHERE id=?", String.class, taskId))
                .isEqualTo("TODO");
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".focus_session WHERE id=?", String.class, sessionId))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type='TASK_CANCELLED'",
                Long.class, userA)).isZero();

        jdbc.update("UPDATE " + schema + ".focus_session SET status='ENDED', due_at=NULL, remaining_seconds=0,"
                + " ended_at=clock_timestamp(), end_reason='USER_ENDED' WHERE id=?", sessionId);
        assertThat(service.cancelTask(taskId).task().status()).isEqualTo(TaskStatus.CANCELLED);
    }

    @Test
    void replayingTaskCancellationReturnsTheSameStateWithoutAnotherEvent() {
        var saved = task();
        long taskId = saved.task().id();
        var first = service.cancelTask(taskId);
        var replay = service.cancelTask(taskId);
        assertThat(replay.task()).isEqualTo(first.task());
        assertThat(replay.steps()).isEqualTo(first.steps());
        assertThat(count("task_event", userA)).isEqualTo(2);
    }

    @Test
    void taskCancellationRejectsCompletedForeignAndDisabledContexts() {
        var completed = task();
        service.completeTask(completed.task().id());
        assertReason(() -> service.cancelTask(completed.task().id()), BusinessDataException.Reason.CONFLICT);

        identity.set(userB);
        var foreign = service.createTask(command(UUID.randomUUID()));
        identity.set(userA);
        assertReason(() -> service.cancelTask(foreign.task().id()), BusinessDataException.Reason.NOT_FOUND);

        var owned = task();
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.cancelTask(owned.task().id()), BusinessDataException.Reason.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type='TASK_CANCELLED'",
                Long.class, userA)).isZero();
    }

    @Test
    void userReportedFeedbackIsStoredAsOneTypedEvent() {
        var saved = task();
        long taskId = saved.task().id();
        var started = service.reportFeedback(taskId, new FeedbackRequest(null, true));
        assertThat(started.eventType()).isEqualTo("USER_REPORTED_STARTED");
        assertThat(started.actorType()).isEqualTo("USER");
        assertThat(started.sessionId()).isNull();
        assertThat(started.payload().path("schema_version").asInt()).isEqualTo(1);
        assertThat(started.payload().path("task_id").asLong()).isEqualTo(taskId);
        assertThat(started.payload().path("reported_started").asBoolean()).isTrue();
        assertThat(started.payload().path("source").asText()).isEqualTo("USER");

        var notStarted = service.reportFeedback(taskId, new FeedbackRequest(null, false));
        assertThat(notStarted.eventType()).isEqualTo("USER_REPORTED_NOT_STARTED");

        var feedback = service.listFeedback(taskId, 10);
        assertThat(feedback).extracting(TaskEvent::id).containsExactly(notStarted.id(), started.id());
        assertThat(count("task_event", userA)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type IN"
                + " ('SESSION_STARTED','SESSION_ENDED','TASK_COMPLETED')", Long.class, userA)).isZero();
    }

    @Test
    void feedbackSessionMustBelongToTheSameTaskAndUser() {
        var saved = task();
        long taskId = saved.task().id();
        var own = service.createSession(new CreateSessionCommand(taskId, saved.steps().getFirst().id(), 60));
        var reported = service.reportFeedback(taskId, new FeedbackRequest(own.id(), true));
        var key = UUID.randomUUID();
        var keyed = service.reportFeedback(taskId, new FeedbackRequest(own.id(), true), key);
        assertThat(keyed.id()).isNotEqualTo(reported.id());
        assertThat(service.reportFeedback(taskId, new FeedbackRequest(own.id(), true), key).id()).isEqualTo(keyed.id());
        assertReason(() -> service.reportFeedback(taskId, new FeedbackRequest(null, true), key),
                BusinessDataException.Reason.CONFLICT);
        assertThat(reported.sessionId()).isEqualTo(own.id());
        assertThat(reported.payload().path("session_id").asLong()).isEqualTo(own.id());

        var otherTask = task();
        var otherSession = service.createSession(new CreateSessionCommand(otherTask.task().id(), null, 60));
        assertReason(() -> service.reportFeedback(taskId, new FeedbackRequest(otherSession.id(), true)),
                BusinessDataException.Reason.NOT_FOUND);
        identity.set(userB);
        var foreignTask = service.createTask(command(UUID.randomUUID()));
        var foreignSession = service.createSession(new CreateSessionCommand(foreignTask.task().id(), null, 60));
        identity.set(userA);
        assertReason(() -> service.reportFeedback(taskId, new FeedbackRequest(foreignSession.id(), true)),
                BusinessDataException.Reason.NOT_FOUND);
    }

    @Test
    void feedbackRejectsTerminalForeignAndDisabledContexts() {
        var completed = task();
        service.completeTask(completed.task().id());
        assertReason(() -> service.reportFeedback(completed.task().id(), new FeedbackRequest(null, true)),
                BusinessDataException.Reason.CONFLICT);
        var cancelled = task();
        service.cancelTask(cancelled.task().id());
        assertReason(() -> service.reportFeedback(cancelled.task().id(), new FeedbackRequest(null, true)),
                BusinessDataException.Reason.CONFLICT);

        identity.set(userB);
        var foreign = service.createTask(command(UUID.randomUUID()));
        identity.set(userA);
        assertReason(() -> service.listFeedback(foreign.task().id(), 10), BusinessDataException.Reason.NOT_FOUND);
        assertReason(() -> service.reportFeedback(foreign.task().id(), new FeedbackRequest(null, true)),
                BusinessDataException.Reason.NOT_FOUND);

        var owned = task();
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.reportFeedback(owned.task().id(), new FeedbackRequest(null, true)),
                BusinessDataException.Reason.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND task_id=?"
                + " AND event_type LIKE 'USER_REPORTED_%'", Long.class, userA, owned.task().id())).isZero();
    }

    private long openRunningSession(long taskId) {
        return jdbc.queryForObject("INSERT INTO " + schema + ".focus_session"
                        + " (task_id, user_id, status, duration_seconds, start_at, due_at,"
                        + " start_request_id, start_request_fingerprint)"
                        + " VALUES (?,?, 'RUNNING', 600, clock_timestamp(), clock_timestamp() + interval '10 minutes', ?, ?)"
                        + " RETURNING id",
                Long.class, taskId, userA, UUID.randomUUID(), "a".repeat(64));
    }

    @Test
    void staleOrMissingTrustedIdentityIsRecheckedAgainstTheDatabase() {
        var stale = new BusinessDataService(() -> new AppUser(userA, "Stale", UserStatus.ACTIVE),
                users, tasks, sessions, events, new DataSourceTransactionManager(dataSource), new AgentTaskConfirmationRepository(jdbc, schema));
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> stale.createTask(command(UUID.randomUUID())), BusinessDataException.Reason.FORBIDDEN);
        assertReason(() -> stale.getTask(Long.MAX_VALUE), BusinessDataException.Reason.FORBIDDEN);
        var missing = new BusinessDataService(() -> new AppUser(Long.MAX_VALUE, "Missing", UserStatus.ACTIVE),
                users, tasks, sessions, events, new DataSourceTransactionManager(dataSource), new AgentTaskConfirmationRepository(jdbc, schema));
        assertReason(() -> missing.createTask(command(UUID.randomUUID())), BusinessDataException.Reason.FORBIDDEN);
        assertThat(count("task", userA)).isZero();
    }

    @Test
    void anotherUserCannotReadTaskStepSessionOrEventOrBindForeignObjects() {
        var owned = task();
        var session = service.createSession(new CreateSessionCommand(owned.task().id(), owned.steps().getFirst().id(), 60));
        long ownedEvent = eventId("TASK_CREATED");
        identity.set(userB);
        assertThat(service.getTask(owned.task().id())).isEmpty();
        assertThat(service.getStep(owned.task().id(), owned.steps().getFirst().id())).isEmpty();
        assertThat(service.getSession(session.id())).isEmpty();
        assertThat(service.getEvent(ownedEvent)).isEmpty();
        assertThat(service.getTask(Long.MAX_VALUE)).isEmpty();
        assertReason(() -> service.createSession(new CreateSessionCommand(owned.task().id(), null, 60)),
                BusinessDataException.Reason.NOT_FOUND);
        var other = task();
        assertReason(() -> service.createSession(new CreateSessionCommand(other.task().id(), owned.steps().getFirst().id(), 60)),
                BusinessDataException.Reason.NOT_FOUND);
        assertThat(count("focus_session", userB)).isZero();
    }

    @Test
    void stepFromAnotherTaskOfTheSameUserIsAlsoRejected() {
        var first = task();
        var second = task();
        assertReason(() -> service.createSession(new CreateSessionCommand(first.task().id(), second.steps().getFirst().id(), 60)),
                BusinessDataException.Reason.NOT_FOUND);
        assertThat(count("focus_session", userA)).isZero();
    }

    @Test
    void createdSessionsStayUnstartedAndRecordBothTaskLevelAndStepLevelTimeBoxes() {
        var task = task();
        for (var input : List.of(new CreateSessionCommand(task.task().id(), null, 60),
                new CreateSessionCommand(task.task().id(), task.steps().getFirst().id(), 7200))) {
            var session = service.createSession(input);
            assertThat(service.getSession(session.id())).contains(session);
            assertThat(session.status()).isEqualTo(SessionStatus.CREATED);
            assertThat(session.stepId()).isEqualTo(input.stepId());
            assertThat(session.remainingSeconds()).isEqualTo(input.durationSeconds());
            assertThat(session.startAt()).isNull();
            assertThat(session.dueAt()).isNull();
            assertThat(session.startRequestId()).isNull();
            assertThat(session.endedAt()).isNull();
            var event = service.getEvent(eventId("SESSION_CREATED")).orElseThrow();
            assertThat(event.sessionId()).isEqualTo(session.id());
            assertThat(event.payload().path("schema_version").asInt()).isEqualTo(1);
            assertThat(event.payload().path("initial_status").asText()).isEqualTo("CREATED");
            assertThat(event.payload().path("duration_seconds").asInt()).isEqualTo(input.durationSeconds());
            if (input.stepId() == null) assertThat(event.payload().path("step_id").isNull()).isTrue();
            else assertThat(event.payload().path("step_id").asLong()).isEqualTo(input.stepId());
        }
        assertThat(count("focus_session", userA)).isEqualTo(2);
        assertThat(count("task_event", userA)).isEqualTo(3);
        assertThat(service.getTask(task.task().id()).orElseThrow().task().status()).isEqualTo(TaskStatus.TODO);
        assertThatThrownBy(() -> jdbc.update("UPDATE " + schema + ".focus_session SET due_at=clock_timestamp() WHERE user_id=?", userA))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void disabledUsersCannotWriteAndCancelledOrMissingTasksCannotCreateSessions() {
        var owned = task();
        jdbc.update("UPDATE " + schema + ".task SET status='CANCELLED' WHERE id=?", owned.task().id());
        assertReason(() -> service.createSession(new CreateSessionCommand(owned.task().id(), null, 60)), BusinessDataException.Reason.CONFLICT);
        assertReason(() -> service.createSession(new CreateSessionCommand(Long.MAX_VALUE, null, 60)), BusinessDataException.Reason.NOT_FOUND);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.createTask(command(UUID.randomUUID())), BusinessDataException.Reason.FORBIDDEN);
        assertReason(() -> service.createSession(new CreateSessionCommand(owned.task().id(), null, 60)), BusinessDataException.Reason.FORBIDDEN);
        assertThat(count("task", userA)).isEqualTo(1);
        assertThat(count("focus_session", userA)).isZero();
    }

    @Test
    void failureInSecondStepRollsBackTheTaskAndFirstStep() {
        jdbc.execute("ALTER TABLE " + schema + ".task_step ADD CONSTRAINT reject_step CHECK (description <> 'reject-write')");
        var input = new CreateTaskCommand(UUID.randomUUID(), "Task", null, List.of("valid", "reject-write"));
        try {
            assertThatThrownBy(() -> service.createTask(input)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(count("task", userA)).isZero();
            assertThat(count("task_step", userA)).isZero();
            assertThat(count("task_event", userA)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE " + schema + ".task_step DROP CONSTRAINT reject_step");
        }
        assertThat(service.createTask(input).steps()).hasSize(2);
    }

    @Test
    void eventFailureRollsBackTaskAndIdempotencyKeyAndAllowsRetry() {
        jdbc.execute("ALTER TABLE " + schema + ".task_event ADD CONSTRAINT reject_event CHECK (user_id <> " + userA + ")");
        var input = command(UUID.randomUUID());
        try {
            assertThatThrownBy(() -> service.createTask(input)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(count("task", userA)).isZero();
            assertThat(count("task_step", userA)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE " + schema + ".task_event DROP CONSTRAINT reject_event");
        }
        assertThat(service.createTask(input).task().clientRequestId()).isEqualTo(input.requestId());
        assertThat(count("task_event", userA)).isEqualTo(1);
    }

    @Test
    void sessionEventFailureRollsBackOnlyTheNewSession() {
        var owned = task();
        jdbc.execute("ALTER TABLE " + schema + ".task_event ADD CONSTRAINT reject_session_event CHECK (event_type <> 'SESSION_CREATED' OR user_id <> " + userA + ")");
        try {
            assertThatThrownBy(() -> service.createSession(new CreateSessionCommand(owned.task().id(), null, 60)))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(count("focus_session", userA)).isZero();
            assertThat(count("task_event", userA)).isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE " + schema + ".task_event DROP CONSTRAINT reject_session_event");
        }
    }

    private List<Object> race(CreateTaskCommand first, CreateTaskCommand second) throws Exception {
        var gate = new CyclicBarrier(2);
        var racingTasks = new TaskRepository(jdbc, schema) {
            @Override
            public java.util.Optional<Task> insertIfAbsent(long userId, CreateTaskCommand command, String fingerprint) {
                try { gate.await(10, TimeUnit.SECONDS); }
                catch (Exception failure) { throw new IllegalStateException(failure); }
                return super.insertIfAbsent(userId, command, fingerprint);
            }
        };
        var racingService = service(racingTasks, events);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var futures = List.of(first, second).stream().map(command -> workers.submit(() -> {
                try { return (Object) racingService.createTask(command); }
                catch (BusinessDataException conflict) { return conflict; }
            })).toList();
            return List.of(futures.getFirst().get(15, TimeUnit.SECONDS), futures.getLast().get(15, TimeUnit.SECONDS));
        }
    }

    @Test
    void simultaneousIdenticalRequestsCreateOneTaskAndOneCreationEvent() throws Exception {
        var input = command(UUID.randomUUID());
        var results = race(input, input);
        assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(TaskDetails.class));
        assertThat(results.getFirst()).isEqualTo(results.getLast());
        assertThat(count("task", userA)).isEqualTo(1);
        assertThat(count("task_step", userA)).isEqualTo(2);
        assertThat(count("task_event", userA)).isEqualTo(1);
    }

    @Test
    void simultaneousDifferentContentsWithOneKeyReturnOneConflict() throws Exception {
        var first = command(UUID.randomUUID());
        var results = race(first, new CreateTaskCommand(first.requestId(), "Other", null, first.steps()));
        assertThat(results.stream().filter(TaskDetails.class::isInstance).count()).isEqualTo(1);
        assertThat(results.stream().filter(BusinessDataException.class::isInstance).map(BusinessDataException.class::cast).toList())
                .singleElement().satisfies(failure -> assertThat(failure.reason()).isEqualTo(BusinessDataException.Reason.CONFLICT));
        assertThat(count("task", userA)).isEqualTo(1);
        assertThat(count("task_event", userA)).isEqualTo(1);
    }

    @Test
    void taskListReturnsOnlyTheCurrentUsersTasksNewestFirstWithACursor() {
        var first = service.createTask(command(UUID.randomUUID()));
        var second = service.createTask(command(UUID.randomUUID()));
        var third = service.createTask(command(UUID.randomUUID()));
        identity.set(userB);
        var foreign = service.createTask(command(UUID.randomUUID()));
        identity.set(userA);

        var page = service.listTasks(2, null);
        assertThat(page.tasks()).extracting(Task::id).containsExactly(third.task().id(), second.task().id());
        assertThat(page.nextBeforeId()).isEqualTo(second.task().id());

        var next = service.listTasks(2, page.nextBeforeId());
        assertThat(next.tasks()).extracting(Task::id).containsExactly(first.task().id());
        assertThat(next.nextBeforeId()).isNull();
        assertThat(service.listTasks(10, null).tasks()).extracting(Task::id)
                .containsExactly(third.task().id(), second.task().id(), first.task().id())
                .doesNotContain(foreign.task().id());
    }

    @Test
    void taskListRequiresBoundedPagingAndAnActiveUser() {
        assertThatThrownBy(() -> service.listTasks(0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listTasks(51, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listTasks(10, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listTasks(10, -5L)).isInstanceOf(IllegalArgumentException.class);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.listTasks(10, null), BusinessDataException.Reason.FORBIDDEN);
    }

    @Test
    void stepEstimatedMinutesPersistThroughCreateReadAndScheduleInputs() {
        UUID key = UUID.randomUUID();
        var saved = service.createTask(new CreateTaskCommand(key, "减少含糖饮料的摄入", "健康",
                List.of("写下今天喝过的含糖饮料", "选一种无糖饮品替代", "把含糖饮料收进柜子"),
                null, null, List.of(5, 2, 1)));
        assertThat(saved.task().estimatedMinutes()).isEqualTo(8);
        assertThat(saved.steps()).extracting(TaskStep::estimatedMinutes).containsExactly(5, 2, 1);

        var loaded = service.getTask(saved.task().id()).orElseThrow();
        assertThat(loaded.task().estimatedMinutes()).isEqualTo(8);
        assertThat(loaded.steps()).extracting(TaskStep::estimatedMinutes).containsExactly(5, 2, 1);

        // Idempotent replay returns identical estimates, whereas changing estimates conflicts
        var replayed = service.createTask(new CreateTaskCommand(key, "减少含糖饮料的摄入", "健康",
                List.of("写下今天喝过的含糖饮料", "选一种无糖饮品替代", "把含糖饮料收进柜子"),
                null, null, List.of(5, 2, 1)));
        assertThat(replayed.task().id()).isEqualTo(saved.task().id());
        assertReason(() -> service.createTask(new CreateTaskCommand(key, "减少含糖饮料的摄入", "健康",
                List.of("写下今天喝过的含糖饮料", "选一种无糖饮品替代", "把含糖饮料收进柜子"),
                null, null, List.of(2, 2, 1))), BusinessDataException.Reason.CONFLICT);

        // Schedule repository reads the exact persisted task & step estimates
        var scheduleRows = tasks.executionSteps(userA, saved.task().id());
        assertThat(scheduleRows).extracting(TaskRepository.ScheduleInput::taskEstimate).containsOnly(8);
        assertThat(scheduleRows).extracting(TaskRepository.ScheduleInput::stepEstimate).containsExactly(5, 2, 1);
    }

    @AfterAll
    void dropOnlyTheRandomSchemaOwnedByThisTest() {
        identity.remove();
        if (jdbc != null) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_namespace WHERE nspname=?", Long.class, schema)).isZero();
        }
    }
}
