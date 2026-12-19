package com.sharkat.aiagent.focusbuddy.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.agent.QwenScheduleModel;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.Task;
import com.sharkat.aiagent.focusbuddy.model.TaskStatus;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Execution;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Job;
import com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository.ScheduleInput;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Registration;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Request;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Start;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduleServiceScopeTest {
    private static final long USER_ID = 7L;
    private static final LocalDate DATE = LocalDate.parse("2035-06-15");
    private static final String ZONE = "UTC";
    private static final Instant NOW = Instant.parse("2035-06-15T08:00:00Z");
    private static final List<Slot> WINDOWS = List.of(
            new Slot(Instant.parse("2035-06-15T09:00:00Z"), Instant.parse("2035-06-15T10:00:00Z"))
    );

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    private static PlatformTransactionManager stubTx() {
        return new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        };
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
            @Override public T getObject() { return value; }
        };
    }

    private record Harness(
            ScheduleService service,
            ScheduleRepository schedules,
            TaskRepository tasks,
            QwenScheduleModel model,
            AiJobRepository jobs,
            AiJobCoordinator coordinator,
            AtomicReference<Day> dayStore,
            AtomicReference<List<Block>> confirmedStore
    ) {}

    private Harness harness(List<ScheduleInput> inputs, boolean withJobs) {
        CurrentUserProvider identity = () -> new AppUser(USER_ID, "Tester", UserStatus.ACTIVE);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findActiveByIdForNoKeyUpdate(USER_ID)).thenReturn(Optional.of(new AppUser(USER_ID, "Tester", UserStatus.ACTIVE)));
        when(users.findActiveByIdForShare(USER_ID)).thenReturn(Optional.of(new AppUser(USER_ID, "Tester", UserStatus.ACTIVE)));

        TaskRepository tasks = mock(TaskRepository.class);
        when(tasks.scheduleInputs(eq(USER_ID), anyString(), anyBoolean(), anyString(), anyList())).thenReturn(inputs);

        FocusSessionRepository sessions = mock(FocusSessionRepository.class);
        when(sessions.findActive(USER_ID)).thenReturn(Optional.empty());

        UserPreferenceRepository preferences = mock(UserPreferenceRepository.class);
        when(preferences.findAllByUserId(USER_ID)).thenReturn(List.of());

        AtomicReference<Day> dayStore = new AtomicReference<>(new Day(1L, ZONE, WINDOWS, null, null, null));
        AtomicReference<List<Block>> confirmedStore = new AtomicReference<>(List.of());
        ScheduleRepository schedules = mock(ScheduleRepository.class);
        when(schedules.findDay(USER_ID, DATE)).thenAnswer(inv -> Optional.ofNullable(dayStore.get()));
        when(schedules.confirmed(USER_ID, DATE)).thenAnswer(inv -> confirmedStore.get());
        when(schedules.otherDays(eq(USER_ID), eq(DATE), any(), any())).thenReturn(List.of());
        when(schedules.saveDay(eq(USER_ID), eq(DATE), any())).thenAnswer(inv -> {
            Day next = inv.getArgument(2);
            Day prev = dayStore.get();
            if (prev != null && prev.version() != next.version() - 1) return false;
            dayStore.set(next);
            return true;
        });

        TaskHistoryService history = mock(TaskHistoryService.class);
        QwenScheduleModel model = mock(QwenScheduleModel.class);
        when(model.available()).thenReturn(true);
        when(model.inputConfiguration(any())).thenReturn(json.createArrayNode().add("model-v1"));

        AiJobRepository jobs = mock(AiJobRepository.class);
        AiJobCoordinator coordinator = mock(AiJobCoordinator.class);
        ScheduleJobConfiguration.Settings jobSettings = withJobs
                ? new ScheduleJobConfiguration.Settings(true, "http://127.0.0.1:0", "ws")
                : null;

        ScheduleService service = new ScheduleService(
                identity, users, tasks, sessions, preferences, schedules, history, model,
                json, Clock.fixed(NOW, java.time.ZoneOffset.UTC), stubTx(),
                provider(jobSettings), provider(withJobs ? jobs : null),
                provider(withJobs ? coordinator : null), provider(null)
        );
        return new Harness(service, schedules, tasks, model, jobs, coordinator, dayStore, confirmedStore);
    }

    private static List<ScheduleInput> threeTasks() {
        return List.of(
                new ScheduleInput(10L, "Task A", "TODO", null, 20, 101L, "A1", "TODO", null, 20),
                new ScheduleInput(20L, "Task B", "TODO", null, 30, null, null, null, null, null),
                new ScheduleInput(30L, "Task C", "TODO", null, 30, null, null, null, null, null),
                new ScheduleInput(40L, "Task Done", "COMPLETED", null, 15, null, null, null, null, null)
        );
    }

    @Test
    void validatesSelectedTaskIdsAndRejectsEmptyInvalidOrIneligibleTargets() throws Exception {
        var h = harness(threeTasks(), false);
        View base = h.service().get(DATE, ZONE);

        for (String raw : List.of("[]", "10", "[\"10\"]", "[10.5]", "[true]", "[0]", "[-3]", "[999]", "[40]", "[10, 999]")) {
            JsonNode node = json.readTree(raw);
            var cmd = new Change(Action.GENERATE, base.version(), base.basis(), ZONE, null, null, false, null, node);
            assertThatThrownBy(() -> h.service().change(DATE, cmd))
                    .as("Input %s should be rejected", raw)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Non-GENERATE action cannot carry selectedTaskIds
        var windowsCmd = new Change(Action.WINDOWS, base.version(), base.basis(), ZONE, WINDOWS, null, null, null, json.readTree("[10]"));
        assertThatThrownBy(() -> h.service().change(DATE, windowsCmd))
                .isInstanceOf(IllegalArgumentException.class);

        // Cannot combine selectedTaskIds with feedbackEventId
        var fbCmd = new Change(Action.GENERATE, base.version(), base.basis(), ZONE, null, null, false,
                json.readTree("123"), json.readTree("[10]"));
        assertThatThrownBy(() -> h.service().change(DATE, fbCmd))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void scopedRulesGenerationExcludesUnselectedTasksPreservesProtectedAndScopesUnplanned() throws Exception {
        var h = harness(threeTasks(), false);
        // Existing manual confirmed block on Task C (09:00-09:20) leaves 40 min (09:20-10:00)
        Block cManual = new Block(new Ref(30L, null), Instant.parse("2035-06-15T09:00:00Z"),
                Instant.parse("2035-06-15T09:20:00Z"), true);
        h.confirmedStore().set(List.of(cManual));

        // Add another 35-min task D that won't fit alongside A (20 min) in remaining 40 min
        var inputs = new ArrayList<>(threeTasks());
        inputs.add(new ScheduleInput(50L, "Task D", "TODO", null, 35, null, null, null, null, null));
        when(h.tasks().scheduleInputs(eq(USER_ID), anyString(), anyBoolean(), anyString(), anyList())).thenReturn(inputs);

        View base = h.service().get(DATE, ZONE);
        // Request selects [50, 10, 50] -> normalized to business order [10, 50]
        // Task B (20L) is NOT selected and must never appear in blocks or unplanned!
        // Task C (30L) manual block is preserved.
        View result = h.service().change(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, false, null, json.readTree("[50, 10, 50]")));

        assertThat(result.draft()).isNotNull();
        assertThat(result.draft().source()).isEqualTo(Source.RULES);
        assertThat(result.draft().selectedTaskIds()).containsExactly(10L, 50L);
        assertThat(result.draft().blocks()).extracting(b -> b.ref().taskId()).containsExactlyInAnyOrder(30L, 10L);
        assertThat(result.draft().blocks()).extracting(b -> b.ref().taskId()).doesNotContain(20L);
        assertThat(result.unplanned()).extracting(u -> u.ref().taskId()).containsExactly(50L);
        assertThat(result.unplanned()).extracting(u -> u.ref().taskId()).doesNotContain(20L);
    }

    @Test
    void scopedAiConstrainsModelInputAndFallsBackToScopedRulesIfModelEmitsUnselectedTask() throws Exception {
        var h = harness(threeTasks(), false);
        View base = h.service().get(DATE, ZONE);

        // 1. Valid scoped AI response for [10]
        String validOut = """
                {"blocks":[{"taskId":10,"stepId":101,"startsAt":"2035-06-15T09:00:00Z","endsAt":"2035-06-15T09:20:00Z"}]}
                """;
        when(h.model().generate(anyString(), anyString()))
                .thenReturn(new QwenScheduleModel.Result(validOut, QwenScheduleModel.Status.RESPONSE_RECEIVED, true, ProviderOutcome.RESPONSE_OBSERVED));

        View aiView = h.service().change(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, true, null, json.readTree("[10]")));

        ArgumentCaptor<String> inputCaptor = ArgumentCaptor.forClass(String.class);
        verify(h.model()).generate(inputCaptor.capture(), anyString());
        JsonNode modelOrder = json.readTree(inputCaptor.getValue()).path("order");
        assertThat(modelOrder).hasSize(1);
        assertThat(modelOrder.get(0).path("ref").path("taskId").asLong()).isEqualTo(10L);

        assertThat(aiView.draft().source()).isEqualTo(Source.QWEN);
        assertThat(aiView.draft().selectedTaskIds()).containsExactly(10L);
        assertThat(aiView.draft().blocks()).extracting(b -> b.ref().taskId()).containsExactly(10L);

        // 2. Sneaky AI response including unselected Task B (20L) -> rejected and falls back to scoped RULES ([10] only)
        String sneakyOut = """
                {"blocks":[
                  {"taskId":10,"stepId":101,"startsAt":"2035-06-15T09:00:00Z","endsAt":"2035-06-15T09:20:00Z"},
                  {"taskId":20,"stepId":null,"startsAt":"2035-06-15T09:20:00Z","endsAt":"2035-06-15T09:50:00Z"}
                ]}
                """;
        when(h.model().generate(anyString(), anyString()))
                .thenReturn(new QwenScheduleModel.Result(sneakyOut, QwenScheduleModel.Status.RESPONSE_RECEIVED, true, ProviderOutcome.RESPONSE_OBSERVED));

        View fallbackView = h.service().change(DATE, new Change(
                Action.GENERATE, aiView.version(), aiView.basis(), ZONE, null, null, true, null, json.readTree("[10]")));

        assertThat(fallbackView.draft().source()).isEqualTo(Source.RULES);
        assertThat(fallbackView.draft().selectedTaskIds()).containsExactly(10L);
        assertThat(fallbackView.draft().blocks()).extracting(b -> b.ref().taskId()).containsExactly(10L);
    }

    @Test
    void getAutoRecalcAndManualEditPreserveSelectedTaskIds() throws Exception {
        var h = harness(threeTasks(), false);
        View base = h.service().get(DATE, ZONE);
        View gen = h.service().change(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, false, null, json.readTree("[10]")));
        assertThat(gen.draft().selectedTaskIds()).containsExactly(10L);

        // Basis changes (window extended to 10:30) while draft is RULES -> GET auto-recalcs keeping scope [10]
        h.dayStore().set(new Day(gen.version(), ZONE,
                List.of(new Slot(Instant.parse("2035-06-15T09:00:00Z"), Instant.parse("2035-06-15T10:30:00Z"))),
                h.dayStore().get().draft(), null, null));
        View recalc = h.service().get(DATE, ZONE);
        assertThat(recalc.draft().selectedTaskIds()).containsExactly(10L);
        assertThat(recalc.draft().blocks()).extracting(b -> b.ref().taskId()).containsExactly(10L);
        assertThat(recalc.unplanned()).isEmpty();

        // EDIT converts to MANUAL while preserving selectedTaskIds = [10]
        View edited = h.service().change(DATE, new Change(
                Action.EDIT, recalc.version(), recalc.basis(), ZONE, null,
                List.of(new Block(new Ref(10L, 101L), Instant.parse("2035-06-15T09:10:00Z"),
                        Instant.parse("2035-06-15T09:30:00Z"), true)),
                null, null, null));
        assertThat(edited.draft().source()).isEqualTo(Source.MANUAL);
        assertThat(edited.draft().selectedTaskIds()).containsExactly(10L);
    }

    @Test
    void asyncJobRejectsSameKeyWithDifferentScopeAndHidesDeletedSelectedTask() throws Exception {
        var h = harness(threeTasks(), true);
        View base = h.service().get(DATE, ZONE);
        UUID reqId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        var storedDigest = new AtomicReference<byte[]>();
        when(h.jobs().find(USER_ID, reqId)).thenAnswer(inv -> {
            if (storedDigest.get() == null) return Optional.empty();
            return Optional.of(new Job(
                    new Execution(jobId, Status.RUNNING, 1L, new byte[32], false, false, false),
                    Operation.SCHEDULE_GENERATE, null, null, storedDigest.get(), 2, false, false, DATE, null, null));
        });
        when(h.coordinator().register(any(), any())).thenAnswer(inv -> {
            Request req = inv.getArgument(0);
            storedDigest.set(req.requestDigest());
            return new Registration(jobId, 1L, Start.NEW);
        });
        when(h.coordinator().admit(any(), any())).thenReturn(false);

        when(h.coordinator().current(USER_ID, reqId, Operation.SCHEDULE_GENERATE)).thenAnswer(inv -> Optional.of(
                new Job(new Execution(jobId, Status.RUNNING, 1L, new byte[32], false, false, false),
                        Operation.SCHEDULE_GENERATE, null, null, storedDigest.get(), 2, false, false, DATE, null, null)));

        // Submit with [10]
        var sub = h.service().submitGeneration(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, true, null, json.readTree("[10]")), reqId, false);
        assertThat(sub.job().status()).isEqualTo(Status.RUNNING);

        // Replay with equivalent [10, 10] succeeds without CONFLICT
        var replay = h.service().submitGeneration(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, true, null, json.readTree("[10, 10]")), reqId, false);
        assertThat(replay.job().status()).isEqualTo(Status.RUNNING);

        // Reuse same key with different scope [10, 20] or null throws CONFLICT
        assertThatThrownBy(() -> h.service().submitGeneration(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, true, null, json.readTree("[10, 20]")), reqId, false))
                .isInstanceOf(BusinessDataException.class)
                .extracting("reason").isEqualTo(CONFLICT);
        assertThatThrownBy(() -> h.service().submitGeneration(DATE, new Change(
                Action.GENERATE, base.version(), base.basis(), ZONE, null, null, true, null, null), reqId, false))
                .isInstanceOf(BusinessDataException.class)
                .extracting("reason").isEqualTo(CONFLICT);

        // Succeeded job result referencing deleted selected task (20L missing, even though blocks only contain 10L) -> RESULT_UNAVAILABLE
        String resultJson = json.writeValueAsString(new ScheduleGenerationJob.Result(
                DATE, ZONE, 2L,
                new Draft(base.basis(), Source.RULES,
                        List.of(new Block(new Ref(10L, 101L), Instant.parse("2035-06-15T09:00:00Z"),
                                Instant.parse("2035-06-15T09:20:00Z"), false)),
                        null, null, List.of(10L, 20L)),
                null));
        when(h.coordinator().current(USER_ID, reqId, Operation.SCHEDULE_GENERATE)).thenReturn(Optional.of(
                new Job(new Execution(jobId, Status.SUCCEEDED, 1L, new byte[32], false, false, false),
                        Operation.SCHEDULE_GENERATE, resultJson, null, storedDigest.get(), 2, false, false, DATE, null, null)));
        when(h.tasks().findById(USER_ID, 10L)).thenReturn(Optional.of(
                new Task(10L, USER_ID, UUID.randomUUID(), "fp", "Task A", null, TaskStatus.TODO, null, 1L,
                        OffsetDateTime.now(), OffsetDateTime.now())));
        when(h.tasks().findById(USER_ID, 20L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> h.service().findGeneration(reqId))
                .isInstanceOf(ScheduleGenerationJob.Unavailable.class)
                .extracting(e -> ((ScheduleGenerationJob.Unavailable) e).reason())
                .isEqualTo(ScheduleGenerationJob.Unavailable.Reason.RESULT_UNAVAILABLE);
    }
}
