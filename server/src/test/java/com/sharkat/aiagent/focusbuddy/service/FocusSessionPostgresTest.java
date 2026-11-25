package com.sharkat.aiagent.focusbuddy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sharkat.aiagent.focusbuddy.dto.CreateSessionCommand;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsRange;
import com.sharkat.aiagent.focusbuddy.dto.StatisticsResponse;
import com.sharkat.aiagent.focusbuddy.support.BusinessTestMigrations;
import com.sharkat.aiagent.focusbuddy.dto.CreateTaskCommand;
import com.sharkat.aiagent.focusbuddy.controller.SessionController;
import com.sharkat.aiagent.focusbuddy.controller.SessionExceptionHandler;
import com.sharkat.aiagent.focusbuddy.controller.TaskSessionController;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.SessionStatus;
import com.sharkat.aiagent.focusbuddy.repository.AgentTaskConfirmationRepository;
import com.sharkat.aiagent.focusbuddy.repository.AppUserRepository;
import com.sharkat.aiagent.focusbuddy.repository.FocusSessionRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskEventRepository;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static com.sharkat.aiagent.focusbuddy.model.SessionStatus.*;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.NOT_FOUND;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "FOCUSBUDDY_PG_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FocusSessionPostgresTest {
    private final String schema = "focusbuddy_session_it_" + UUID.randomUUID().toString().replace("-", "");
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final ThreadLocal<Long> identity = new ThreadLocal<>();
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private AppUserRepository users;
    private TaskRepository tasks;
    private FocusSessionRepository sessions;
    private TaskEventRepository events;
    private BusinessDataService data;
    private FocusSessionService service;
    private MutableClock clock;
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
        // Background-scan tests query across users, so every test starts from an empty schema.
        jdbc.execute("TRUNCATE TABLE " + schema + ".task_event, " + schema + ".focus_session, "
                + schema + ".task_step, " + schema + ".task, " + schema + ".app_user CASCADE");
        userA = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Timer A') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO " + schema + ".app_user(display_name) VALUES ('Timer B') RETURNING id", Long.class);
        identity.set(userA);
        // The schema requires start_at >= created_at, so the controllable clock starts ahead of real time.
        clock = new MutableClock(Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS));
        data = new BusinessDataService(() -> users.findById(identity.get()).orElseThrow(),
                users, tasks, sessions, events, new DataSourceTransactionManager(dataSource),
                new AgentTaskConfirmationRepository(jdbc, schema));
        service = new FocusSessionService(() -> users.findById(identity.get()).orElseThrow(),
                users, tasks, sessions, events, new DataSourceTransactionManager(dataSource), clock);
        var created = data.createTask(new CreateTaskCommand(UUID.randomUUID(), "整理周报", null,
                List.of("收集数据", "写摘要")));
        taskId = created.task().id();
        stepId = created.steps().getFirst().id();
    }

    private com.sharkat.aiagent.focusbuddy.model.FocusSession createdSession(int durationSeconds) {
        return data.createSession(new CreateSessionCommand(taskId, stepId, durationSeconds));
    }

    private com.sharkat.aiagent.focusbuddy.model.FocusSession running(int durationSeconds) {
        return service.startNew(taskId, stepId, durationSeconds, UUID.randomUUID());
    }

    private long countEvents(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE user_id=? AND event_type=?",
                Long.class, identity.get(), type);
    }

    private JsonNode payload(String type) throws Exception {
        String stored = jdbc.queryForObject("SELECT payload_json::text FROM " + schema
                        + ".task_event WHERE user_id=? AND event_type=? ORDER BY id DESC LIMIT 1",
                String.class, identity.get(), type);
        return json.readTree(stored);
    }

    private void assertReason(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
                             BusinessDataException.Reason reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessDataException.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }

                    @Test
    void pauseStoresRemainingTimeAndKeepsTheOldDeadlineInTheEvent() throws Exception {
        var session = running(1500);
        var started = session;
        clock.advance(Duration.ofSeconds(400));
        var paused = service.pause(session.id());
        assertThat(paused.status()).isEqualTo(PAUSED);
        assertThat(paused.remainingSeconds()).isEqualTo(1100);
        assertThat(paused.dueAt()).isNull();
        assertThat(paused.version()).isEqualTo(2);
        var stored = payload("SESSION_PAUSED");
        assertThat(stored.path("schema_version").asInt()).isEqualTo(1);
        assertThat(stored.path("remaining_seconds").asInt()).isEqualTo(1100);
        assertThat(stored.path("paused_at").asText()).isNotBlank();
        assertThat(stored.path("scheduled_due_at").asText())
                .isEqualTo(started.dueAt().toInstant().toString());
        assertThat(service.pause(session.id()).status()).isEqualTo(PAUSED);
        assertThat(countEvents("SESSION_PAUSED")).isEqualTo(1);
    }

    @Test
    void pausingAfterTheDeadlineEndsAsExpiredInsteadOfSavingZeroSeconds() throws Exception {
        var session = running(1500);
        var started = session;
        clock.advance(Duration.ofSeconds(1500));
        var ended = service.pause(session.id());
        assertThat(ended.status()).isEqualTo(ENDED);
        assertThat(ended.endReason()).isEqualTo("EXPIRED");
        assertThat(ended.remainingSeconds()).isZero();
        assertThat(ended.dueAt()).isNull();
        assertThat(ended.endedAt().toInstant()).isEqualTo(started.dueAt().toInstant());
        var stored = payload("SESSION_ENDED");
        assertThat(stored.path("end_reason").asText()).isEqualTo("EXPIRED");
        assertThat(stored.path("remaining_seconds").asInt()).isZero();
        assertThat(stored.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
        assertThat(service.active()).isEmpty();
        assertThat(countEvents("SESSION_PAUSED")).isZero();
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
    }

    @Test
    void pausingHalfAMillisecondBeforeTheDeadlineKeepsOneRemainingSecond() {
        var started = running(60);
        clock.advance(Duration.ofSeconds(60).minusNanos(500_000));
        var paused = service.pause(started.id());
        assertThat(paused.status()).isEqualTo(PAUSED);
        assertThat(paused.remainingSeconds()).isEqualTo(1);
        assertThat(countEvents("SESSION_PAUSED")).isEqualTo(1);
        assertThat(countEvents("SESSION_ENDED")).isZero();
    }

    @Test
    void pausingTheRunningSessionLeavesTheTaskUntouched() {
        var session = running(1500);
        clock.advance(Duration.ofSeconds(400));
        var paused = service.pause(session.id());
        assertThat(paused.status()).isEqualTo(PAUSED);
        assertThat(paused.remainingSeconds()).isEqualTo(1100);
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task WHERE id=?", String.class, taskId))
                .isEqualTo("TODO");
        assertThat(jdbc.queryForObject("SELECT completed_at::text FROM " + schema + ".task WHERE id=?",
                String.class, taskId)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task_step WHERE id=?", String.class, stepId))
                .isEqualTo("TODO");
        assertThat(countEvents("SESSION_PAUSED")).isEqualTo(1);
        assertThat(countEvents("SESSION_ENDED")).isZero();
        assertThat(service.active().orElseThrow().id()).isEqualTo(session.id());
    }

    @Test
    void pausingACreatedSessionIsAConflict() {
        var session = createdSession(600);
        assertReason(() -> service.pause(session.id()), BusinessDataException.Reason.CONFLICT);
        assertThat(service.find(session.id()).orElseThrow().status()).isEqualTo(CREATED);
        assertThat(countEvents("SESSION_PAUSED")).isZero();
    }

    @Test
    void resumeRecomputesTheDeadlineFromTheStoredRemainingTime() throws Exception {
        var session = running(1500);
        clock.advance(Duration.ofSeconds(400));
        service.pause(session.id());
        clock.advance(Duration.ofSeconds(300));
        var resumed = service.resume(session.id());
        assertThat(resumed.status()).isEqualTo(RUNNING);
        assertThat(resumed.remainingSeconds()).isNull();
        assertThat(resumed.dueAt().toInstant()).isEqualTo(clock.instant().plusSeconds(1100));
        assertThat(resumed.version()).isEqualTo(3);
        var stored = payload("SESSION_RESUMED");
        assertThat(stored.path("remaining_seconds").asInt()).isEqualTo(1100);
        assertThat(stored.path("due_at").asText()).isNotBlank();
    }

    @Test
    void resumingKeepsTheFirstStartAndUsesTheStoredRemainingTime() throws Exception {
        var session = running(1500);
        var started = session;
        clock.advance(Duration.ofSeconds(400));
        service.pause(session.id());
        clock.advance(Duration.ofSeconds(300));
        var resumed = service.resume(session.id());
        assertThat(resumed.status()).isEqualTo(RUNNING);
        assertThat(resumed.startAt().toInstant()).isEqualTo(started.startAt().toInstant());
        assertThat(resumed.dueAt().toInstant()).isEqualTo(clock.instant().plusSeconds(1100));
        assertThat(resumed.remainingSeconds()).isNull();
        assertThat(resumed.version()).isEqualTo(3);
        assertThat(countEvents("SESSION_RESUMED")).isEqualTo(1);
        var stored = payload("SESSION_RESUMED");
        assertThat(stored.path("remaining_seconds").asInt()).isEqualTo(1100);
        assertThat(stored.path("due_at").asText()).isEqualTo(clock.instant().plusSeconds(1100).toString());
        assertThat(service.active().orElseThrow().id()).isEqualTo(session.id());
        assertThat(service.resume(session.id()).status()).isEqualTo(RUNNING);
        assertThat(countEvents("SESSION_RESUMED")).isEqualTo(1);
    }

    @Test
    void terminalOrForeignSessionsCannotBeResumed() {
        var ended = running(600);
        service.end(ended.id());
        assertReason(() -> service.resume(ended.id()), BusinessDataException.Reason.CONFLICT);

        var cancelled = createdSession(600);
        service.cancel(cancelled.id());
        assertReason(() -> service.resume(cancelled.id()), BusinessDataException.Reason.CONFLICT);

        var paused = running(600);
        service.pause(paused.id());
        identity.set(userB);
        assertReason(() -> service.resume(paused.id()), BusinessDataException.Reason.NOT_FOUND);
        identity.set(userA);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.resume(paused.id()), BusinessDataException.Reason.FORBIDDEN);
        assertThat(countEvents("SESSION_RESUMED")).isZero();
    }

    @Test
    void aCancelledTaskCannotResumeItsPausedSession() {
        var started = running(600);
        var paused = service.pause(started.id());
        jdbc.update("UPDATE " + schema + ".task SET status='CANCELLED' WHERE id=? AND user_id=?", taskId, userA);
        assertReason(() -> service.resume(started.id()), BusinessDataException.Reason.CONFLICT);
        assertThat(service.find(started.id()).orElseThrow()).isEqualTo(paused);
        assertThat(countEvents("SESSION_RESUMED")).isZero();
    }

    @Test
    void endingAPausedSessionHasNoCurrentDeadline() throws Exception {
        var session = running(1500);
        clock.advance(Duration.ofSeconds(200));
        service.pause(session.id());
        clock.advance(Duration.ofSeconds(100));
        var ended = service.end(session.id());
        assertThat(ended.status()).isEqualTo(ENDED);
        assertThat(ended.endReason()).isEqualTo("USER_ENDED");
        assertThat(ended.remainingSeconds()).isEqualTo(1300);
        assertThat(ended.dueAt()).isNull();
        var stored = payload("SESSION_ENDED");
        assertThat(stored.path("scheduled_due_at").isNull()).isTrue();
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
    }

    @Test
    void endingTheRunningSessionRecordsTheOldDeadlineAndUserReason() throws Exception {
        var session = running(1500);
        var started = session;
        clock.advance(Duration.ofSeconds(400));
        var ended = service.end(session.id());
        assertThat(ended.status()).isEqualTo(ENDED);
        assertThat(ended.endReason()).isEqualTo("USER_ENDED");
        assertThat(ended.remainingSeconds()).isEqualTo(1100);
        assertThat(ended.dueAt()).isNull();
        assertThat(ended.endedAt().toInstant()).isEqualTo(clock.instant());
        var stored = payload("SESSION_ENDED");
        assertThat(stored.path("schema_version").asInt()).isEqualTo(1);
        assertThat(stored.path("end_reason").asText()).isEqualTo("USER_ENDED");
        assertThat(stored.path("remaining_seconds").asInt()).isEqualTo(1100);
        assertThat(stored.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task WHERE id=?", String.class, taskId))
                .isEqualTo("TODO");
        assertThat(jdbc.queryForObject("SELECT completed_at::text FROM " + schema + ".task WHERE id=?",
                String.class, taskId)).isNull();
        assertThat(service.end(session.id())).isEqualTo(ended);
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
        assertThat(service.active()).isEmpty();
    }

    @Test
    void endingADueRunningSessionExpiresItFirst() throws Exception {
        var session = running(600);
        var started = session;
        clock.advance(Duration.ofSeconds(700));
        var ended = service.end(session.id());
        assertThat(ended.status()).isEqualTo(ENDED);
        assertThat(ended.endReason()).isEqualTo("EXPIRED");
        assertThat(ended.remainingSeconds()).isZero();
        assertThat(ended.endedAt().toInstant()).isEqualTo(started.dueAt().toInstant());
        var stored = payload("SESSION_ENDED");
        assertThat(stored.path("end_reason").asText()).isEqualTo("EXPIRED");
        assertThat(stored.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
    }

    @Test
    void cancellingACreatedSessionKeepsTheFullDurationAsRemaining() throws Exception {
        var session = createdSession(600);
        var cancelled = service.cancel(session.id());
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.endReason()).isEqualTo("USER_CANCELLED");
        assertThat(cancelled.remainingSeconds()).isEqualTo(600);
        assertThat(cancelled.dueAt()).isNull();
        assertThat(cancelled.endedAt()).isNotNull();
        assertThat(payload("SESSION_CANCELLED").path("previous_status").asText()).isEqualTo("CREATED");
        assertThat(payload("SESSION_CANCELLED").path("scheduled_due_at").isNull()).isTrue();
        assertThat(payload("SESSION_CANCELLED").path("processed_at").asText()).isEqualTo(clock.instant().toString());
        assertThat(service.cancel(session.id())).isEqualTo(cancelled);
        assertThat(countEvents("SESSION_CANCELLED")).isEqualTo(1);
    }

    @Test
    void cancellingARunningSessionKeepsStartAndRecordsTheOldDeadline() throws Exception {
        var session = running(600);
        var started = session;
        clock.advance(Duration.ofSeconds(100));
        var cancelled = service.cancel(session.id());
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.endReason()).isEqualTo("USER_CANCELLED");
        assertThat(cancelled.remainingSeconds()).isEqualTo(500);
        assertThat(cancelled.startAt().toInstant()).isEqualTo(started.startAt().toInstant());
        assertThat(cancelled.dueAt()).isNull();
        assertThat(cancelled.endedAt().toInstant()).isEqualTo(clock.instant());
        var stored = payload("SESSION_CANCELLED");
        assertThat(stored.path("previous_status").asText()).isEqualTo("RUNNING");
        assertThat(stored.path("remaining_seconds").asInt()).isEqualTo(500);
        assertThat(stored.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task WHERE id=?", String.class, taskId))
                .isEqualTo("TODO");
        assertThat(jdbc.queryForObject("SELECT completed_at::text FROM " + schema + ".task WHERE id=?",
                String.class, taskId)).isNull();
        assertThat(service.active()).isEmpty();
        assertThat(countEvents("SESSION_CANCELLED")).isEqualTo(1);
    }

    @Test
    void cancellingAPausedSessionHasNoCurrentDeadline() throws Exception {
        var session = running(1500);
        clock.advance(Duration.ofSeconds(200));
        service.pause(session.id());
        clock.advance(Duration.ofSeconds(100));
        var cancelled = service.cancel(session.id());
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.remainingSeconds()).isEqualTo(1300);
        assertThat(cancelled.dueAt()).isNull();
        var stored = payload("SESSION_CANCELLED");
        assertThat(stored.path("previous_status").asText()).isEqualTo("PAUSED");
        assertThat(stored.path("scheduled_due_at").isNull()).isTrue();
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
    }

    @Test
    void cancellingAtOrAfterTheDeadlineSettlesAsExpired() throws Exception {
        for (int elapsed : new int[]{60, 61}) {
            var started = running(60);
            clock.advance(Duration.ofSeconds(elapsed));
            var ended = service.cancel(started.id());
            assertThat(ended.status()).isEqualTo(ENDED);
            assertThat(ended.endReason()).isEqualTo("EXPIRED");
            assertThat(ended.endedAt()).isEqualTo(started.dueAt());
            assertThat(ended.remainingSeconds()).isZero();
            var stored = payload("SESSION_ENDED");
            assertThat(stored.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
            assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
            assertThat(countEvents("SESSION_CANCELLED")).isZero();
            assertThat(service.active()).isEmpty();
        }
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(2);
    }

    @Test
    void anEndedSessionCannotBeCancelled() {
        var session = running(600);
        var ended = service.end(session.id());
        assertReason(() -> service.cancel(session.id()), BusinessDataException.Reason.CONFLICT);
        assertThat(service.find(session.id()).orElseThrow()).isEqualTo(ended);
        assertThat(countEvents("SESSION_CANCELLED")).isZero();
    }

    @Test
    void aSecondUserCannotReadOrChangeTheSession() {
        var session = running(600);
        identity.set(userB);
        assertThat(service.find(session.id())).isEmpty();
        assertThat(service.active()).isEmpty();
        assertReason(() -> service.pause(session.id()), BusinessDataException.Reason.NOT_FOUND);
        assertReason(() -> service.end(session.id()), BusinessDataException.Reason.NOT_FOUND);
        assertReason(() -> service.cancel(session.id()), BusinessDataException.Reason.NOT_FOUND);
    }

                @Test
    void expireIfDueEndsTheRunningSessionOnceWithBothTimestamps() throws Exception {
        var session = running(600);
        var started = session;
        clock.advance(Duration.ofSeconds(700));
        var ended = service.expireIfDue(session.id());
        assertThat(ended.status()).isEqualTo(ENDED);
        assertThat(ended.endReason()).isEqualTo("EXPIRED");
        assertThat(ended.remainingSeconds()).isZero();
        assertThat(ended.dueAt()).isNull();
        assertThat(ended.endedAt().toInstant()).isEqualTo(started.dueAt().toInstant());
        assertThat(service.active()).isEmpty();
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
        var stored = payload("SESSION_ENDED");
        assertThat(stored.path("end_reason").asText()).isEqualTo("EXPIRED");
        assertThat(stored.path("remaining_seconds").asInt()).isZero();
        assertThat(stored.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
        assertThat(stored.path("processed_at").asText()).isEqualTo(clock.instant().toString());
        assertThat(service.expireIfDue(session.id())).isEqualTo(ended);
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task WHERE id=?", String.class, taskId))
                .isEqualTo("TODO");
    }

    @Test
    void expireIfDueLeavesASessionThatIsNotDueAlone() {
        var session = running(600);
        var started = session;
        clock.advance(Duration.ofSeconds(10));
        assertThat(service.expireIfDue(session.id())).isEqualTo(started);
        assertThat(countEvents("SESSION_ENDED")).isZero();
        assertThat(service.active().orElseThrow().id()).isEqualTo(session.id());
    }

    @Test
    void expireIfDueIgnoresCreatedAndPausedSessions() {
        var created = createdSession(600);
        assertThat(service.expireIfDue(created.id()).status()).isEqualTo(CREATED);
        var paused = running(600);
        clock.advance(Duration.ofSeconds(100));
        var pausedNow = service.pause(paused.id());
        assertThat(service.expireIfDue(paused.id())).isEqualTo(pausedNow);
        assertThat(countEvents("SESSION_ENDED")).isZero();
    }

    @Test
    void aSecondUserCannotExpireTheSession() {
        var session = running(600);
        clock.advance(Duration.ofSeconds(700));
        identity.set(userB);
        assertReason(() -> service.expireIfDue(session.id()), BusinessDataException.Reason.NOT_FOUND);
        identity.set(userA);
        assertThat(service.find(session.id()).orElseThrow().status()).isEqualTo(RUNNING);
        assertThat(countEvents("SESSION_ENDED")).isZero();
    }

    @Test
    void concurrentExpiryWritesExactlyOneEvent() throws Exception {
        var session = running(600);
        clock.advance(Duration.ofSeconds(700));
        var gate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var outcomes = List.of(
                    pool.submit(() -> attemptExpire(session.id(), gate)),
                    pool.submit(() -> attemptExpire(session.id(), gate)));
            gate.countDown();
            for (var outcome : outcomes) outcome.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        identity.set(userA);
        assertThat(service.find(session.id()).orElseThrow().status()).isEqualTo(ENDED);
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
    }

    private String attemptExpire(long sessionId, CountDownLatch gate) throws Exception {
        identity.set(userA);
        gate.await(10, TimeUnit.SECONDS);
        service.expireIfDue(sessionId);
        return "DONE";
    }

    @Test
    void concurrentConfirmedStartsKeepOnlyOneActiveSession() throws Exception {
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var outcomes = List.of(
                    pool.submit(() -> attemptConfirmedStart(gate)),
                    pool.submit(() -> attemptConfirmedStart(gate)));
            var results = outcomes.stream().map(future -> {
                try {
                    return future.get(15, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            }).toList();
            assertThat(results).containsExactlyInAnyOrder("STARTED", "REJECTED");
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema
                        + ".focus_session WHERE user_id=? AND status IN ('RUNNING','PAUSED')", Long.class, userA))
                .isEqualTo(1);
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
    }

    @Test
    void concurrentSameKeyStartsBothReturnTheOriginalSession() throws Exception {
        var bothLookedUp = new CountDownLatch(2);
        var coordinatedSessions = new FocusSessionRepository(jdbc, schema) {
            @Override
            public java.util.Optional<com.sharkat.aiagent.focusbuddy.model.FocusSession> findByStartRequestId(
                    long userId, UUID requestId) {
                var original = super.findByStartRequestId(userId, requestId);
                bothLookedUp.countDown();
                if (original.isEmpty()) {
                    try {
                        // A serialized request waits on the user lock instead; keep this overlap window bounded.
                        bothLookedUp.await(1, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                return original;
            }
        };
        var concurrentService = new FocusSessionService(() -> users.findById(userA).orElseThrow(),
                users, tasks, coordinatedSessions, events, new DataSourceTransactionManager(dataSource), clock);
        var key = UUID.randomUUID();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> concurrentService.startNew(taskId, stepId, 600, key));
            var second = pool.submit(() -> concurrentService.startNew(taskId, stepId, 600, key));
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(second.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
    }

    @Test
    void backgroundExpiryAndANewStartCanCommitOverlappingTransactions() throws Exception {
        var expired = running(60);
        clock.advance(Duration.ofSeconds(61));
        var expiryHasSessionLock = new CountDownLatch(1);
        var startHasUserLock = new CountDownLatch(1);
        var coordinatedEvents = new TaskEventRepository(jdbc, schema, json) {
            @Override
            public com.sharkat.aiagent.focusbuddy.model.TaskEvent insertSystemSessionEvent(
                    long userId, long taskId, long sessionId, String type, Object payload) {
                expiryHasSessionLock.countDown();
                try {
                    assertThat(startHasUserLock.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return super.insertSystemSessionEvent(userId, taskId, sessionId, type, payload);
            }
        };
        var coordinatedUsers = new AppUserRepository(jdbc, schema) {
            @Override
            public java.util.Optional<com.sharkat.aiagent.focusbuddy.model.AppUser> findActiveByIdForNoKeyUpdate(long id) {
                var user = super.findActiveByIdForNoKeyUpdate(id);
                startHasUserLock.countDown();
                return user;
            }
        };
        var expiryService = new FocusSessionService(() -> users.findById(userA).orElseThrow(),
                users, tasks, sessions, coordinatedEvents, new DataSourceTransactionManager(dataSource), clock);
        var startService = new FocusSessionService(() -> users.findById(userA).orElseThrow(),
                coordinatedUsers, tasks, sessions, events, new DataSourceTransactionManager(dataSource), clock);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var expiry = pool.submit(() -> expiryService.expireDueSessions(1));
            assertThat(expiryHasSessionLock.await(10, TimeUnit.SECONDS)).isTrue();
            var next = pool.submit(() -> startService.startNew(taskId, stepId, 60, UUID.randomUUID()));
            assertThat(expiry.get(15, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(next.get(15, TimeUnit.SECONDS).status()).isEqualTo(RUNNING);
        } finally {
            pool.shutdownNow();
        }
        assertThat(service.find(expired.id()).orElseThrow().endReason()).isEqualTo("EXPIRED");
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"end", "cancel", "scan", "otherScan"})
    void anOverlappingScanCountsOnlyTheTransitionItCommits(String winner) throws Exception {
        var started = running(60);
        var processedAt = started.dueAt().plusSeconds(11);
        var candidateSelected = new CountDownLatch(1);
        var finishScan = new CountDownLatch(1);
        var coordinatedSessions = new FocusSessionRepository(jdbc, schema) {
            @Override
            public List<FocusSession> findDueRunning(OffsetDateTime now, int limit) {
                var found = super.findDueRunning(now, limit);
                assertThat(found).extracting(FocusSession::id).containsExactly(started.id());
                candidateSelected.countDown();
                await(finishScan);
                return found;
            }
        };
        var scanning = fixedTimer(coordinatedSessions, processedAt.toInstant());
        var competing = fixedTimer(sessions, processedAt.toInstant());
        try (var pool = Executors.newSingleThreadExecutor()) {
            var scan = pool.submit(() -> scanning.expireDueSessions(1));
            try {
                await(candidateSelected);
                switch (winner) {
                    case "end" -> assertThat(competing.end(started.id()).endReason()).isEqualTo("EXPIRED");
                    case "cancel" -> assertThat(competing.cancel(started.id()).endReason()).isEqualTo("EXPIRED");
                    case "otherScan" -> assertThat(competing.expireDueSessions(1)).isEqualTo(1);
                    case "scan" -> { }
                    default -> throw new AssertionError(winner);
                }
            } finally {
                finishScan.countDown();
            }
            int scanCount = scan.get(15, TimeUnit.SECONDS);
            var terminal = competing.find(started.id()).orElseThrow();
            assertThat(competing.end(started.id())).isEqualTo(terminal);
            assertReason(() -> competing.cancel(started.id()), CONFLICT);
            assertThat(competing.expireDueSessions(1)).isZero();
            assertThat(terminal.status()).isEqualTo(ENDED);
            assertThat(terminal.endReason()).isEqualTo("EXPIRED");
            assertThat(terminal.version()).isEqualTo(started.version() + 1);
            assertThat(terminal.endedAt()).isEqualTo(started.dueAt());
            assertThat(terminal.dueAt()).isNull();
            assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
            assertThat(countEvents("SESSION_CANCELLED")).isZero();
            var event = payload("SESSION_ENDED");
            assertThat(event.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
            assertThat(event.path("processed_at").asText()).isEqualTo(processedAt.toInstant().toString());
            assertThat(sessions.countEnded(userA, new StatisticsRange(started.dueAt(), processedAt)))
                    .isEqualTo(new StatisticsResponse.Sessions(1, 0));
            assertThat(sessions.countEnded(userA, new StatisticsRange(processedAt, processedAt.plusSeconds(1))))
                    .isEqualTo(new StatisticsResponse.Sessions(0, 0));
            assertTaskAndStepStillOpen();
            assertThat(scanCount).as("rows settled by this scan").isEqualTo(winner.equals("scan") ? 1 : 0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void competingManualTerminalRequestsKeepTheFirstClassification(boolean endWins) throws Exception {
        var started = running(60);
        var processedAt = started.startAt().plusSeconds(30);
        var winnerHasLock = new CountDownLatch(1);
        var contenderReady = new CountDownLatch(1);
        var coordinatedSessions = new FocusSessionRepository(jdbc, schema) {
            @Override
            public Optional<FocusSession> findByIdForUpdate(long userId, long sessionId) {
                var locked = super.findByIdForUpdate(userId, sessionId);
                winnerHasLock.countDown();
                await(contenderReady);
                return locked;
            }
        };
        var first = fixedTimer(coordinatedSessions, processedAt.toInstant());
        var second = fixedTimer(sessions, processedAt.toInstant());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var winner = pool.submit(() -> endWins ? first.end(started.id()) : first.cancel(started.id()));
            var contender = pool.submit(() -> {
                await(winnerHasLock);
                contenderReady.countDown();
                assertReason(() -> {
                    if (endWins) second.cancel(started.id());
                    else second.end(started.id());
                }, CONFLICT);
            });
            var settled = winner.get(15, TimeUnit.SECONDS);
            contender.get(15, TimeUnit.SECONDS);
            assertThat(second.find(started.id()).orElseThrow()).isEqualTo(settled);
            assertThat(settled.status()).isEqualTo(endWins ? ENDED : CANCELLED);
            assertThat(settled.endReason()).isEqualTo(endWins ? "USER_ENDED" : "USER_CANCELLED");
            assertThat(settled.endedAt()).isEqualTo(processedAt);
            assertThat(settled.version()).isEqualTo(started.version() + 1);
            assertThat(countEvents("SESSION_ENDED")).isEqualTo(endWins ? 1 : 0);
            assertThat(countEvents("SESSION_CANCELLED")).isEqualTo(endWins ? 0 : 1);
            var event = payload(endWins ? "SESSION_ENDED" : "SESSION_CANCELLED");
            assertThat(event.path("scheduled_due_at").asText()).isEqualTo(started.dueAt().toInstant().toString());
            assertThat(event.path("processed_at").asText()).isEqualTo(processedAt.toInstant().toString());
            assertThat(sessions.countEnded(userA, new StatisticsRange(started.startAt(), started.dueAt())))
                    .isEqualTo(new StatisticsResponse.Sessions(0, endWins ? 1 : 0));
            assertTaskAndStepStillOpen();
        }
    }

    private FocusSessionService fixedTimer(FocusSessionRepository repository, Instant now) {
        return new FocusSessionService(() -> users.findById(userA).orElseThrow(), users, tasks, repository, events,
                new DataSourceTransactionManager(dataSource), Clock.fixed(now, ZoneOffset.UTC));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).as("concurrent test checkpoint reached").isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private void assertTaskAndStepStillOpen() {
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task WHERE id=?", String.class, taskId))
                .isEqualTo("TODO");
        assertThat(jdbc.queryForObject("SELECT completed_at::text FROM " + schema + ".task WHERE id=?",
                String.class, taskId)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM " + schema + ".task_step WHERE id=?", String.class, stepId))
                .isEqualTo("TODO");
        assertThat(countEvents("TASK_COMPLETED")).isZero();
        assertThat(countEvents("STEP_COMPLETED")).isZero();
    }

    @Test
    void timerHttpOperationsUseRealTransactionsAndReturnTheCorrectBoundaryStates() {
        new WebApplicationContextRunner()
                .withInitializer(context -> context.getEnvironment().setActiveProfiles("focusbuddy-dev"))
                .withUserConfiguration(TimerWebConfiguration.class, TaskSessionController.class,
                        SessionController.class, SessionExceptionHandler.class)
                .withBean(FocusSessionService.class, () -> service)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(Clock.class, () -> clock)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var mvc = MockMvcBuilders.webAppContextSetup(context).build();
                    var requestId = UUID.randomUUID();
                    String startPath = "/api/focusbuddy/tasks/" + taskId + "/sessions";
                    var started = mvc.perform(post(startPath).contextPath("/api")
                                    .header("Idempotency-Key", requestId).contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"durationSeconds\":60}"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"))
                            .andReturn();
                    long id = json.readTree(started.getResponse().getContentAsString()).path("id").asLong();
                    String sessionPath = "/api/focusbuddy/sessions/" + id;
                    String activePath = "/api/focusbuddy/sessions/active";
                    mvc.perform(post(startPath).contextPath("/api")
                                    .header("Idempotency-Key", requestId).contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"durationSeconds\":60}"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
                    mvc.perform(post(startPath).contextPath("/api")
                                    .header("Idempotency-Key", requestId).contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"durationSeconds\":61}"))
                            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
                    mvc.perform(get(activePath).contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
                    mvc.perform(get(sessionPath).contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));
                    identity.set(userB);
                    try {
                        for (String path : List.of(sessionPath, activePath)) {
                            mvc.perform(get(path).contextPath("/api"))
                                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
                        }
                        for (String action : List.of("pause", "resume", "end", "cancel")) {
                            mvc.perform(post(sessionPath + "/" + action).contextPath("/api"))
                                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
                        }
                        mvc.perform(post(startPath).contextPath("/api")
                                        .header("Idempotency-Key", requestId).contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"durationSeconds\":60}"))
                                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
                    } finally {
                        identity.set(userA);
                    }
                    assertThat(service.find(id)).get().extracting(FocusSession::version).isEqualTo(1L);
                    assertThat(countAllEvents("SESSION_PAUSED")).isZero();
                    assertThat(countAllEvents("SESSION_RESUMED")).isZero();
                    assertThat(countAllEvents("SESSION_ENDED")).isZero();
                    assertThat(countAllEvents("SESSION_CANCELLED")).isZero();
                    clock.advance(Duration.ofSeconds(60).minusNanos(500_000));
                    mvc.perform(post(sessionPath + "/pause").contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"))
                            .andExpect(jsonPath("$.remainingSeconds").value(1));
                    jdbc.update("UPDATE " + schema + ".task SET status='CANCELLED' WHERE id=?", taskId);
                    mvc.perform(post(sessionPath + "/resume").contextPath("/api"))
                            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
                    jdbc.update("UPDATE " + schema + ".task SET status='TODO' WHERE id=?", taskId);
                    mvc.perform(post(sessionPath + "/resume").contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));
                    var resumedDueAt = service.find(id).orElseThrow().dueAt();
                    clock.advance(Duration.ofSeconds(2));
                    mvc.perform(post(sessionPath + "/cancel").contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"))
                            .andExpect(jsonPath("$.endReason").value("EXPIRED"));
                    assertThat(countSessions()).isEqualTo(1);
                    assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
                    assertThat(countEvents("SESSION_CANCELLED")).isZero();
                    var cancelEvent = payload("SESSION_ENDED");
                    assertThat(Instant.parse(cancelEvent.path("scheduled_due_at").asText()))
                            .isEqualTo(resumedDueAt.toInstant());
                    assertThat(Instant.parse(cancelEvent.path("processed_at").asText())).isEqualTo(clock.instant());
                    mvc.perform(get(sessionPath).contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.endReason").value("EXPIRED"));
                    mvc.perform(get(activePath).contextPath("/api"))
                            .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
                    identity.set(userB);
                    try {
                        mvc.perform(get(sessionPath).contextPath("/api"))
                                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
                    } finally {
                        identity.set(userA);
                    }
                    mvc.perform(post(startPath).contextPath("/api")
                                    .header("Idempotency-Key", requestId).contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"durationSeconds\":60}"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id))
                            .andExpect(jsonPath("$.endReason").value("EXPIRED"));
                    assertThat(countSessions()).isEqualTo(1);
                    assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
                    assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);

                    var manualEnd = running(60);
                    mvc.perform(post("/api/focusbuddy/sessions/" + manualEnd.id() + "/end").contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"))
                            .andExpect(jsonPath("$.endReason").value("USER_ENDED"));
                    var manualCancel = running(60);
                    mvc.perform(post("/api/focusbuddy/sessions/" + manualCancel.id() + "/cancel").contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"))
                            .andExpect(jsonPath("$.endReason").value("USER_CANCELLED"));
                    var lateEnd = running(60);
                    clock.advance(Duration.ofSeconds(61));
                    mvc.perform(post("/api/focusbuddy/sessions/" + lateEnd.id() + "/end").contextPath("/api"))
                            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ENDED"))
                            .andExpect(jsonPath("$.endReason").value("EXPIRED"));
                    var endEvent = payload("SESSION_ENDED");
                    assertThat(Instant.parse(endEvent.path("scheduled_due_at").asText()))
                            .isEqualTo(lateEnd.dueAt().toInstant());
                    assertThat(Instant.parse(endEvent.path("processed_at").asText())).isEqualTo(clock.instant());
                    assertTaskAndStepStillOpen();
                });
    }

    private String attemptConfirmedStart(CyclicBarrier gate) throws Exception {
        identity.set(userA);
        gate.await(10, TimeUnit.SECONDS);
        try {
            service.startNew(taskId, stepId, 600, UUID.randomUUID());
            return "STARTED";
        } catch (BusinessDataException rejected) {
            assertThat(rejected.reason()).isEqualTo(CONFLICT);
            return "REJECTED";
        }
    }

    @Test
    void confirmedStartPersistsOneRunningSessionWithKeyAndBothEvents() throws Exception {
        var key = UUID.randomUUID();
        var started = service.startNew(taskId, stepId, 900, key);
        assertThat(started.status()).isEqualTo(RUNNING);
        assertThat(started.startAt().toInstant()).isEqualTo(clock.instant());
        assertThat(started.dueAt().toInstant()).isEqualTo(clock.instant().plusSeconds(900));
        assertThat(started.remainingSeconds()).isNull();
        assertThat(started.startRequestId()).isEqualTo(key);
        assertThat(started.startRequestFingerprint()).matches("[0-9a-f]{64}");
        assertThat(started.version()).isEqualTo(1);
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
        assertThat(service.active().orElseThrow().id()).isEqualTo(started.id());
        var created = payload("SESSION_CREATED");
        assertThat(created.path("task_id").asLong()).isEqualTo(taskId);
        assertThat(created.path("step_id").asLong()).isEqualTo(stepId);
        assertThat(created.path("duration_seconds").asInt()).isEqualTo(900);
    }

    @Test
    void replayingTheConfirmedStartReturnsTheOriginalWithoutMoreWrites() {
        var key = UUID.randomUUID();
        var first = service.startNew(taskId, stepId, 900, key);
        var replay = service.startNew(taskId, stepId, 900, key);
        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(replay.version()).isEqualTo(first.version());
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentContentIsRejectedAndAddsNoSession() {
        var key = UUID.randomUUID();
        service.startNew(taskId, stepId, 900, key);
        assertReason(() -> service.startNew(taskId, stepId, 1200, key), BusinessDataException.Reason.CONFLICT);
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
    }

    @Test
    void anActiveSessionBlocksConfirmedStartWithoutEndingIt() {
        var started = running(600);
        assertReason(() -> service.startNew(taskId, stepId, 300, UUID.randomUUID()),
                BusinessDataException.Reason.CONFLICT);
        assertThat(service.active().orElseThrow().id()).isEqualTo(started.id());
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_ENDED")).isZero();
    }

    @Test
    void aPausedSessionBlocksASecondStartWithoutWriting() {
        var paused = service.pause(running(600).id());
        assertReason(() -> service.startNew(taskId, stepId, 300, UUID.randomUUID()), CONFLICT);
        assertThat(service.active()).contains(paused);
        assertThat(countSessions()).isEqualTo(1);
        assertThat(countEvents("SESSION_CREATED")).isEqualTo(1);
        assertThat(countEvents("SESSION_STARTED")).isEqualTo(1);
        assertThat(countEvents("SESSION_ENDED")).isZero();
    }

    @Test
    void confirmedStartCannotUseAnotherUsersTaskOrStep() {
        identity.set(userB);
        var other = data.createTask(new CreateTaskCommand(UUID.randomUUID(), "另一人的任务", null,
                List.of("写一", "写二")));
        identity.set(userA);
        assertReason(() -> service.startNew(other.task().id(), other.steps().getFirst().id(), 60, UUID.randomUUID()),
                NOT_FOUND);
        assertReason(() -> service.startNew(taskId, other.steps().getFirst().id(), 60, UUID.randomUUID()), NOT_FOUND);
        assertThat(countSessions()).isZero();
        assertThat(countAllEvents("SESSION_CREATED")).isZero();
        assertThat(countAllEvents("SESSION_STARTED")).isZero();
    }

    @Test
    void confirmedStartRejectsCancelledTaskAndDisabledUser() {
        jdbc.update("UPDATE " + schema + ".task SET status='CANCELLED' WHERE id=?", taskId);
        assertReason(() -> service.startNew(taskId, stepId, 300, UUID.randomUUID()),
                BusinessDataException.Reason.CONFLICT);
        jdbc.update("UPDATE " + schema + ".task SET status='TODO' WHERE id=?", taskId);
        jdbc.update("UPDATE " + schema + ".app_user SET status='DISABLED' WHERE id=?", userA);
        assertReason(() -> service.startNew(taskId, stepId, 300, UUID.randomUUID()),
                BusinessDataException.Reason.FORBIDDEN);
        assertThat(countSessions()).isZero();
    }

    @Test
    void confirmedStartRejectsAForeignStepAndAnUnknownTask() {
        assertReason(() -> service.startNew(taskId, stepId + 9999, 300, UUID.randomUUID()),
                BusinessDataException.Reason.NOT_FOUND);
        assertReason(() -> service.startNew(taskId + 9999, null, 300, UUID.randomUUID()),
                BusinessDataException.Reason.NOT_FOUND);
        assertThat(countSessions()).isZero();
    }

    @Test
    void confirmedStartSettlesAnAlreadyDueSessionFirst() {
        var expired = running(600);
        clock.advance(Duration.ofSeconds(700));
        var started = service.startNew(taskId, stepId, 300, UUID.randomUUID());
        assertThat(started.status()).isEqualTo(RUNNING);
        assertThat(service.find(expired.id()).orElseThrow().status()).isEqualTo(ENDED);
        assertThat(countEvents("SESSION_ENDED")).isEqualTo(1);
        assertThat(service.active().orElseThrow().id()).isEqualTo(started.id());
    }

    @Test
    void theBackgroundScanSettlesEachDueSessionOnceAcrossBoundedBatches() {
        var first = running(600);
        var second = sessionForSecondUser(600);
        clock.advance(Duration.ofSeconds(700));

        assertThat(service.expireDueSessions(1)).isEqualTo(1);
        assertThat(service.expireDueSessions(1)).isEqualTo(1);
        assertThat(service.expireDueSessions(1)).isZero();

        assertThat(statusOf(first.id())).isEqualTo("ENDED");
        assertThat(statusOf(second.id())).isEqualTo("ENDED");
        assertThat(countAllEvents("SESSION_ENDED")).isEqualTo(2);
        assertThat(service.find(first.id()).orElseThrow().endReason()).isEqualTo("EXPIRED");
        assertThat(service.active()).isEmpty();
    }

    @Test
    void theBackgroundScanLeavesSessionsThatAreNotDueRunning() {
        var active = running(600);
        clock.advance(Duration.ofSeconds(10));

        assertThat(service.expireDueSessions(10)).isZero();
        assertThat(service.find(active.id()).orElseThrow().status()).isEqualTo(RUNNING);
        assertThat(service.active().orElseThrow().id()).isEqualTo(active.id());
    }

    @Test
    void aRestartedApplicationFindsDueSessionsInTheDatabase() {
        var started = running(600);
        clock.advance(Duration.ofSeconds(700));

        // A fresh service instance has no in-memory timer state; the scan must read the database.
        var restarted = new FocusSessionService(() -> users.findById(identity.get()).orElseThrow(),
                users, tasks, sessions, events, new DataSourceTransactionManager(dataSource), clock);

        assertThat(restarted.expireDueSessions(50)).isEqualTo(1);
        assertThat(statusOf(started.id())).isEqualTo("ENDED");
        assertThat(countAllEvents("SESSION_ENDED")).isEqualTo(1);
    }

    private com.sharkat.aiagent.focusbuddy.model.FocusSession sessionForSecondUser(int durationSeconds) {
        identity.set(userB);
        try {
            var task = data.createTask(new CreateTaskCommand(UUID.randomUUID(), "备份任务", null, List.of("写一", "写二")));
            return service.startNew(task.task().id(), task.steps().getFirst().id(), durationSeconds, UUID.randomUUID());
        } finally {
            identity.set(userA);
        }
    }

    private String statusOf(long sessionId) {
        return jdbc.queryForObject("SELECT status FROM " + schema + ".focus_session WHERE id=?", String.class, sessionId);
    }

    private long countAllEvents(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".task_event WHERE event_type=?", Long.class, type);
    }

    private long countSessions() {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".focus_session WHERE user_id=?",
                Long.class, identity.get());
    }

    /** Controllable time source; timer rules are tested by advancing time, never by sleeping. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class TimerWebConfiguration { }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
