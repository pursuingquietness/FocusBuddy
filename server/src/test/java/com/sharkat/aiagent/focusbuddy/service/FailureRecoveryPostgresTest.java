package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import com.sharkat.aiagent.focusbuddy.dto.FeedbackRequest;
import com.sharkat.aiagent.focusbuddy.dto.SessionResponse;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.Task;
import com.sharkat.aiagent.focusbuddy.model.TaskEvent;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.repository.AgentTaskConfirmationRepository;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static com.sharkat.aiagent.focusbuddy.model.SessionStatus.ENDED;
import static com.sharkat.aiagent.focusbuddy.model.SessionStatus.PAUSED;
import static com.sharkat.aiagent.focusbuddy.model.SessionStatus.RUNNING;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.NOT_FOUND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Failure-injection evidence on a real isolated PostgreSQL schema: restart reads, bounded-batch
 * late expiry, cross-user citation, and transaction rollback when the event write fails.
 */
@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FailureRecoveryPostgresTest {
    private final String schema = "focusbuddy_failure_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final ThreadLocal<Long> identity = new ThreadLocal<>();
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private PlatformTransactionManager transactions;
    private AppUserRepository users;
    private TaskRepository tasks;
    private FocusSessionRepository sessions;
    private TaskEventRepository events;
    private Clock clock;
    private long userA;
    private long userB;
    private long taskId;
    private long stepId;

    @BeforeAll
    void createOnlyThisTestsSchemaFromRealMigration() throws Exception {
        String url = System.getenv("FOCUSBUDDY_TEST_JDBC_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:5432/sharkat");
        dataSource = new DriverManagerDataSource(url, System.getenv("FOCUSBUDDY_TEST_JDBC_USERNAME"),
                System.getenv("FOCUSBUDDY_TEST_JDBC_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo("sharkat");
        BusinessTestMigrations.apply(jdbc, schema);
        transactions = new DataSourceTransactionManager(dataSource);
        users = new AppUserRepository(jdbc, schema);
        tasks = new TaskRepository(jdbc, schema);
        sessions = new FocusSessionRepository(jdbc, schema);
        events = new TaskEventRepository(jdbc, schema, json);
    }

    @AfterAll
    void dropOnlyThisTestsSchema() {
        if (jdbc != null) jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    @BeforeEach
    void freshUsersTaskAndClock() {
        jdbc.execute("TRUNCATE TABLE " + schema + ".task_event, " + schema + ".focus_session, "
                + schema + ".task_step, " + schema + ".task, " + schema + ".app_user CASCADE");
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Failure A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Failure B') RETURNING id", Long.class);
        identity.set(userA);
        // The schema requires start_at >= created_at, so the controllable clock starts ahead of real time.
        clock = Clock.fixed(Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS), ZoneOffset.UTC);
        var created = data().createTask(new CreateTaskCommand(UUID.randomUUID(), "故障恢复演练", null,
                List.of("准备材料", "写下结论")));
        taskId = created.task().id();
        stepId = created.steps().getFirst().id();
    }

    @Test
    void aReplayedStartRequestAfterRestartReturnsTheStoredSessionOnly() {
        var key = UUID.randomUUID();
        var started = service(clock, events).startNew(taskId, stepId, 600, key);

        var restarted = service(at(120), events);
        var replay = restarted.startNew(taskId, stepId, 600, key);

        assertThat(replay.id()).isEqualTo(started.id());
        assertThat(replay.status()).isEqualTo(RUNNING);
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
    }

    @Test
    void aRestartedServiceReadsTheRunningSessionAndServerDerivedRemainingWithoutWriting() {
        var started = service(clock, events).startNew(taskId, stepId, 600, UUID.randomUUID());

        var restarted = service(at(90), events);
        var read = restarted.find(started.id()).orElseThrow();
        assertThat(read.status()).isEqualTo(RUNNING);
        assertThat(read.dueAt()).isEqualTo(started.dueAt());
        assertThat(read.remainingSeconds()).isNull();
        assertThat(SessionResponse.from(read, at(90).instant()).remainingSeconds()).isEqualTo(510);
        assertThat(restarted.active()).get().extracting(session -> session.id()).isEqualTo(started.id());
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
        assertThat(countSessions()).isEqualTo(1);
    }

    @Test
    void aPausedSessionKeepsItsStoredRemainingAfterRestartAndNeverExpires() {
        var started = service(clock, events).startNew(taskId, stepId, 600, UUID.randomUUID());
        var paused = service(at(60), events).pause(started.id());
        assertThat(paused.remainingSeconds()).isEqualTo(540);

        var restarted = service(at(7200), events);
        var read = restarted.find(started.id()).orElseThrow();
        assertThat(read.status()).isEqualTo(PAUSED);
        assertThat(read.remainingSeconds()).isEqualTo(540);
        assertThat(read.dueAt()).isNull();
        assertThat(restarted.active()).get().extracting(session -> session.id()).isEqualTo(started.id());
        assertThat(countEvents("SESSION_ENDED")).isZero();
    }

    @Test
    void aLateBackgroundExpiryAfterRestartSettlesExactlyOnce() throws Exception {
        var started = service(clock, events).startNew(taskId, stepId, 600, UUID.randomUUID());

        var restarted = service(at(600 + 1800), events);
        assertThat(restarted.expireDueSessions(50)).isEqualTo(1);
        var ended = restarted.find(started.id()).orElseThrow();
        assertThat(ended.status()).isEqualTo(ENDED);
        assertThat(ended.remainingSeconds()).isZero();
        assertThat(ended.endReason()).isEqualTo("EXPIRED");
        assertThat(ended.endedAt()).isEqualTo(started.dueAt());
        assertThat(restarted.active()).isEmpty();
        assertThat(restarted.expireDueSessions(50)).isZero();
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);

        var payload = payload("SESSION_ENDED");
        assertThat(payload.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toString());
        assertThat(payload.path("processed_at").asText()).isEqualTo(at(600 + 1800).instant().toString());
    }

    @Test
    void aFailingStartEventRollsBackTheWholeTransaction() {
        TaskEventRepository failing = mock(TaskEventRepository.class);
        when(failing.insertSessionEvent(anyLong(), anyLong(), anyLong(), anyString(), any()))
                .thenThrow(new IllegalStateException("event store unavailable"));
        var broken = service(clock, failing);

        assertThatThrownBy(() -> broken.startNew(taskId, stepId, 600, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(countSessions()).as("the inserted CREATED row must be rolled back").isZero();
        assertThat(countEvents("SESSION_CREATED")).isZero();
        assertThat(countEvents("SESSION_STARTED")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"end", "cancel", "scan"})
    void aPostgresFailureAfterWritingTheTerminalEventRollsBackThenAllowsRetry(String action) {
        var started = service(clock, events).startNew(taskId, stepId, 600, UUID.randomUUID());
        var processorClock = at(action.equals("scan") ? 611 : 100);
        var healthy = service(processorClock, events);
        var failing = new TaskEventRepository(jdbc, schema, json) {
            @Override
            public TaskEvent insertSessionEvent(long owner, long task, long id, String type, Object payload) {
                var inserted = super.insertSessionEvent(owner, task, id, type, payload);
                jdbc.execute("SELECT 1 / 0");
                return inserted;
            }

            @Override
            public TaskEvent insertSystemSessionEvent(long owner, long task, long id, String type, Object payload) {
                var inserted = super.insertSystemSessionEvent(owner, task, id, type, payload);
                // The deferred step FK rejects this only at commit, after the expiry callback returns.
                assertThat(jdbc.update("UPDATE " + schema + ".focus_session SET step_id=? WHERE id=? AND user_id=?",
                        -1L, id, owner)).isEqualTo(1);
                return inserted;
            }
        };
        var broken = service(processorClock, failing);
        switch (action) {
            case "end" -> assertThatThrownBy(() -> broken.end(started.id())).isInstanceOf(DataAccessException.class);
            case "cancel" -> assertThatThrownBy(() -> broken.cancel(started.id())).isInstanceOf(DataAccessException.class);
            case "scan" -> assertThat(broken.expireDueSessions(1)).isZero();
            default -> throw new AssertionError(action);
        }
        assertThat(healthy.find(started.id())).contains(started);
        assertThat(countEvents("SESSION_ENDED")).isZero();
        assertThat(countEvents("SESSION_CANCELLED")).isZero();

        FocusSession retried = switch (action) {
            case "end" -> healthy.end(started.id());
            case "cancel" -> healthy.cancel(started.id());
            case "scan" -> {
                assertThat(healthy.expireDueSessions(1)).isEqualTo(1);
                assertThat(healthy.expireDueSessions(1)).isZero();
                yield healthy.find(started.id()).orElseThrow();
            }
            default -> throw new AssertionError(action);
        };
        assertThat(retried.version()).isEqualTo(started.version() + 1);
        assertThat(retried.dueAt()).isNull();
        assertThat(retried.endReason()).isEqualTo(switch (action) {
            case "end" -> "USER_ENDED";
            case "cancel" -> "USER_CANCELLED";
            default -> "EXPIRED";
        });
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(action.equals("cancel") ? 0 : 1);
        assertThat(countEvents("SESSION_CANCELLED")).isEqualTo(action.equals("cancel") ? 1 : 0);
    }

    @Test
    void aFailingCompletionEventRollsBackTheTaskStatus() {
        TaskEventRepository failing = mock(TaskEventRepository.class);
        when(failing.insertTaskCompleted(anyLong(), anyLong(), any()))
                .thenThrow(new IllegalStateException("event store unavailable"));
        var broken = new BusinessDataService(identity(), users, tasks, sessions, failing, transactions, new AgentTaskConfirmationRepository(jdbc, schema));

        assertThatThrownBy(() -> broken.completeTask(taskId)).isInstanceOf(IllegalStateException.class);

        Task stored = tasks.findById(userA, taskId).orElseThrow();
        assertThat(stored.status()).isEqualTo(TaskStatus.TODO);
        assertThat(stored.completedAt()).isNull();
        assertThat(stored.version()).isZero();
        assertThat(countEvents("TASK_COMPLETED")).isZero();
    }

    @Test
    void anotherUsersFeedbackCannotBeCitedInTheDatabase() {
        var reported = data().reportFeedback(taskId, new FeedbackRequest(null, true));
        assertThat(events.findFeedbackEvidence(userA, reported.id())).isPresent();
        assertThat(events.findFeedbackEvidence(userB, reported.id())).isEmpty();

        identity.set(userB);
        assertThatThrownBy(() -> data().listFeedback(taskId, 10))
                .isInstanceOfSatisfying(BusinessDataException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(NOT_FOUND));
    }

    private Clock at(int secondsAfterStart) {
        return Clock.fixed(clock.instant().plusSeconds(secondsAfterStart), ZoneOffset.UTC);
    }

    private FocusSessionService service(Clock source, TaskEventRepository eventRepository) {
        return new FocusSessionService(identity(), users, tasks, sessions, eventRepository, transactions, source);
    }

    private BusinessDataService data() {
        return new BusinessDataService(identity(), users, tasks, sessions, events, transactions, new AgentTaskConfirmationRepository(jdbc, schema));
    }

    private com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider identity() {
        return () -> users.findById(identity.get()).orElseThrow();
    }

    private long countSessions() {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".focus_session", Long.class);
    }

    private long countEvents(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type=?",
                Long.class, identity.get(), type);
    }

    private JsonNode payload(String type) throws Exception {
        String raw = jdbc.queryForObject("SELECT payload_json::text FROM " + schema + ".task_event WHERE user_id=?"
                + " AND event_type=? ORDER BY id DESC LIMIT 1", String.class, identity.get(), type);
        return json.readTree(raw);
    }
}
