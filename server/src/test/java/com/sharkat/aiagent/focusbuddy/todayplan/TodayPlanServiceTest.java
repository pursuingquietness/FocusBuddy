package com.sharkat.aiagent.focusbuddy.todayplan;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharkat.aiagent.focusbuddy.agent.QwenTodayPlanModel;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.AppUser;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository.ScheduleInput;
import com.sharkat.aiagent.focusbuddy.repository.TodayPlanRepository.SavedRequest;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.CONFLICT;
import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TodayPlanServiceTest {
    private static final long USER_ID = 11L;
    private static final LocalDate DATE = LocalDate.parse("2035-06-15");
    private static final String ZONE = "Asia/Shanghai";

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    private static PlatformTransactionManager stubTx() {
        return new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
            @Override protected void doCommit(DefaultTransactionStatus status) { }
            @Override protected void doRollback(DefaultTransactionStatus status) { }
        };
    }

    private record Harness(
            TodayPlanService service,
            TaskRepository tasks,
            TodayPlanRepository plans,
            QwenTodayPlanModel model,
            AtomicReference<DayRecord> dayStore
    ) { }

    private Harness harness(List<ScheduleInput> inputs, boolean aiAvailable) {
        CurrentUserProvider identity = () -> new AppUser(USER_ID, "Tester", UserStatus.ACTIVE);
        AppUserRepository users = mock(AppUserRepository.class);
        when(users.findActiveByIdForNoKeyUpdate(USER_ID)).thenReturn(Optional.of(new AppUser(USER_ID, "Tester", UserStatus.ACTIVE)));

        TaskRepository tasks = mock(TaskRepository.class);
        when(tasks.scheduleInputs(eq(USER_ID), anyString(), anyBoolean(), anyString(), anyList())).thenReturn(inputs);

        FocusSessionRepository sessions = mock(FocusSessionRepository.class);
        when(sessions.findActive(USER_ID)).thenReturn(Optional.empty());

        UserPreferenceRepository prefs = mock(UserPreferenceRepository.class);
        when(prefs.findAllByUserId(USER_ID)).thenReturn(List.of());

        AtomicReference<DayRecord> dayStore = new AtomicReference<>();
        Map<UUID, SavedRequest> requestStore = new HashMap<>();
        TodayPlanRepository plans = mock(TodayPlanRepository.class);
        when(plans.findDay(USER_ID, DATE)).thenAnswer(inv -> Optional.ofNullable(dayStore.get()));
        when(plans.saveDay(eq(USER_ID), eq(DATE), any())).thenAnswer(inv -> {
            DayRecord next = inv.getArgument(2);
            DayRecord prev = dayStore.get();
            long expectedPrev = prev == null ? 0L : prev.version();
            if (expectedPrev != next.version() - 1) return false;
            dayStore.set(next);
            return true;
        });
        when(plans.findRequest(eq(USER_ID), any())).thenAnswer(inv -> Optional.ofNullable(requestStore.get(inv.getArgument(1))));
        when(plans.saveRequest(eq(USER_ID), any(), anyString(), eq(DATE))).thenAnswer(inv -> {
            UUID key = inv.getArgument(1);
            if (requestStore.containsKey(key)) return false;
            requestStore.put(key, new SavedRequest(inv.getArgument(2), inv.getArgument(3)));
            return true;
        });

        QwenTodayPlanModel model = mock(QwenTodayPlanModel.class);
        when(model.available()).thenReturn(aiAvailable);

        TodayPlanService service = new TodayPlanService(identity, users, tasks, sessions, prefs, plans, model, json, stubTx());
        return new Harness(service, tasks, plans, model, dayStore);
    }

    private static List<ScheduleInput> tasks() {
        return List.of(
                new ScheduleInput(1L, "Redis 缓存重构", "TODO", Instant.parse("2035-06-18T10:00:00Z"), 50,
                        11L, "编写单测", "TODO", null, 20),
                new ScheduleInput(1L, "Redis 缓存重构", "TODO", Instant.parse("2035-06-18T10:00:00Z"), 50,
                        12L, "压测验证", "TODO", null, 30),
                new ScheduleInput(2L, "整理周报", "TODO", Instant.parse("2035-06-16T10:00:00Z"), 20,
                        21L, "汇总本周记录", "TODO", null, 20)
        );
    }

    @Test
    void aiProposalRequiresConfirmationAndInvalidAiOutputFallsBackToRules() {
        var h = harness(tasks(), true);
        View initial = h.service().get(DATE, ZONE);
        assertThat(initial.confirmed()).isNull();
        assertThat(initial.draft()).isNull();

        // 1. Valid AI proposal -> saved ONLY in draft, confirmed remains null
        when(h.model().generate(anyString(), anyString())).thenReturn(new QwenTodayPlanModel.Result(
                "{\"budgetMinutes\":60,\"items\":[{\"taskId\":1,\"stepId\":11},{\"taskId\":2,\"stepId\":21}],\"summary\":\"先做 Redis 单测和周报\"}",
                QwenTodayPlanModel.Status.RESPONSE_RECEIVED,
                true
        ));
        UUID genKey = UUID.randomUUID();
        View drafted = h.service().generate(DATE, new GenerateCommand(initial.version(), initial.basis(), ZONE, 60, "", List.of(), true), genKey);
        assertThat(drafted.confirmed()).isNull();
        assertThat(drafted.draft()).isNotNull();
        assertThat(drafted.draft().source()).isEqualTo(Source.AI);
        assertThat(drafted.draft().flatSteps()).extracting(s -> s.ref().stepId()).containsExactly(11L, 21L);

        // Same key & same payload replays without invoking model again
        View replayed = h.service().generate(DATE, new GenerateCommand(initial.version(), initial.basis(), ZONE, 60, "", List.of(), true), genKey);
        assertThat(replayed.version()).isEqualTo(drafted.version());
        verify(h.model(), times(1)).generate(anyString(), anyString());

        // Same key & different payload throws CONFLICT
        assertThatThrownBy(() -> h.service().generate(DATE, new GenerateCommand(initial.version(), initial.basis(), ZONE, 90, "", List.of(), true), genKey))
                .isInstanceOf(BusinessDataException.class)
                .extracting("reason").isEqualTo(CONFLICT);

        // Confirm promotes draft to confirmed
        View confirmed = h.service().confirm(DATE, new ActionCommand(drafted.version(), drafted.basis(), ZONE), UUID.randomUUID());
        assertThat(confirmed.draft()).isNull();
        assertThat(confirmed.confirmed()).isNotNull();
        assertThat(confirmed.confirmed().flatSteps()).extracting(s -> s.ref().stepId()).containsExactly(11L, 21L);

        // 2. Invalid AI proposal (over budget / out-of-order / unknown id) falls back to RULES in draft, keeping old confirmed intact
        when(h.model().generate(anyString(), anyString())).thenReturn(new QwenTodayPlanModel.Result(
                "{\"budgetMinutes\":40,\"items\":[{\"taskId\":1,\"stepId\":12},{\"taskId\":999,\"stepId\":null}]}",
                QwenTodayPlanModel.Status.RESPONSE_RECEIVED,
                true
        ));
        View fallback = h.service().generate(DATE, new GenerateCommand(confirmed.version(), confirmed.basis(), ZONE, 40, "Redis", List.of(), true), UUID.randomUUID());
        assertThat(fallback.confirmed().flatSteps()).extracting(s -> s.ref().stepId()).containsExactly(11L, 21L);
        assertThat(fallback.draft().source()).isEqualTo(Source.RULES);
        assertThat(fallback.draft().advices()).extracting(Advice::code).contains("AI_FALLBACK");

        // Discard removes draft and keeps confirmed
        View discarded = h.service().discard(DATE, new ActionCommand(fallback.version(), fallback.basis(), ZONE));
        assertThat(discarded.draft()).isNull();
        assertThat(discarded.confirmed()).isNotNull();
    }

    @Test
    void manualReorderAndEstimateUpdateEnforceOptimisticConcurrencyAndLiveState() {
        var h = harness(tasks(), false);
        View base = h.service().get(DATE, ZONE);

        View reordered = h.service().reorder(DATE, new ReorderCommand(
                base.version(), base.basis(), ZONE, 60, List.of(new Ref(1L, 11L), new Ref(2L, 21L))
        ));
        assertThat(reordered.draft().source()).isEqualTo(Source.MANUAL);
        assertThat(reordered.draft().flatSteps()).extracting(s -> s.ref().stepId()).containsExactly(11L, 21L);

        // Stale version fails with CONFLICT
        assertThatThrownBy(() -> h.service().confirm(DATE, new ActionCommand(base.version(), base.basis(), ZONE), null))
                .isInstanceOf(BusinessDataException.class)
                .extracting("reason").isEqualTo(CONFLICT);

        when(h.tasks().setScheduleEstimate(USER_ID, 1L, 11L, 15, 20)).thenReturn(true);
        h.service().estimate(DATE, ZONE, new EstimateCommand(new Ref(1L, 11L), 15, 20));
        verify(h.tasks()).setScheduleEstimate(USER_ID, 1L, 11L, 15, 20);
    }

    @Test
    void concurrentSameIdempotencyKeyRejectsDuplicatePaidAiCall() throws Exception {
        var h = harness(tasks(), true);
        View base = h.service().get(DATE, ZONE);
        var enteredModel = new java.util.concurrent.CountDownLatch(1);
        var releaseModel = new java.util.concurrent.CountDownLatch(1);

        when(h.model().generate(anyString(), anyString())).thenAnswer(inv -> {
            enteredModel.countDown();
            releaseModel.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return new QwenTodayPlanModel.Result(
                    "{\"budgetMinutes\":60,\"items\":[{\"taskId\":1,\"stepId\":11}]}",
                    QwenTodayPlanModel.Status.RESPONSE_RECEIVED,
                    true
            );
        });

        UUID sharedKey = UUID.randomUUID();
        var cmd = new GenerateCommand(base.version(), base.basis(), ZONE, 60, "", List.of(), true);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> h.service().generate(DATE, cmd, sharedKey));
            assertThat(enteredModel.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> h.service().generate(DATE, cmd, sharedKey))
                    .isInstanceOf(BusinessDataException.class)
                    .extracting("reason").isEqualTo(CONFLICT);

            releaseModel.countDown();
            View completed = first.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(completed.draft()).isNotNull();
            verify(h.model(), times(1)).generate(anyString(), anyString());
        } finally {
            releaseModel.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void generatePreservesCompletedStepsFromDraftWhenNoConfirmedPlanExists() {
        var h = harness(tasks(), false);
        View base = h.service().get(DATE, ZONE);
        View drafted = h.service().generate(DATE, new GenerateCommand(base.version(), base.basis(), ZONE, 60, "", List.of(), false), null);
        assertThat(drafted.confirmed()).isNull();

        // Mark step 21L as COMPLETED in live DB while only draft exists
        var updatedInputs = List.of(
                new ScheduleInput(1L, "Redis 缓存重构", "TODO", Instant.parse("2035-06-18T10:00:00Z"), 50,
                        11L, "编写单测", "TODO", null, 20),
                new ScheduleInput(2L, "整理周报", "IN_PROGRESS", Instant.parse("2035-06-16T10:00:00Z"), 20,
                        21L, "汇总本周记录", "COMPLETED", null, 20)
        );
        when(h.tasks().scheduleInputs(eq(USER_ID), anyString(), anyBoolean(), anyString(), anyList())).thenReturn(updatedInputs);

        View afterComplete = h.service().get(DATE, ZONE);
        View regenerated = h.service().generate(DATE, new GenerateCommand(afterComplete.version(), afterComplete.basis(), ZONE, 60, "", List.of(), false), null);
        assertThat(regenerated.draft().completedItems()).extracting(CompletedItemView::ref).containsExactly(new Ref(2L, 21L));
    }
}
