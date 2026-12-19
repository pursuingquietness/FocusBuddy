package com.sharkat.aiagent.focusbuddy.todayplan;

import com.sharkat.aiagent.focusbuddy.repository.TaskRepository.ScheduleInput;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;
import static org.assertj.core.api.Assertions.*;

class TodayPlanPlannerTest {

    private static List<TaskOption> sampleOptions() {
        return TodayPlanPlanner.buildTaskOptions(List.of(
                // Task 1: Big task with 3 steps, total 90 min, later deadline
                new ScheduleInput(1L, "毕业论文初稿", "IN_PROGRESS", Instant.parse("2035-06-20T12:00:00Z"), 90,
                        101L, "梳理目录框架", "TODO", null, 30),
                new ScheduleInput(1L, "毕业论文初稿", "IN_PROGRESS", Instant.parse("2035-06-20T12:00:00Z"), 90,
                        102L, "撰写引言部分", "TODO", null, 30),
                new ScheduleInput(1L, "毕业论文初稿", "IN_PROGRESS", Instant.parse("2035-06-20T12:00:00Z"), 90,
                        103L, "整理参考文献", "TODO", null, 30),
                // Task 2: Urgent task with missing step estimates (default 10m each)
                new ScheduleInput(2L, "整理周报", "TODO", Instant.parse("2035-06-16T09:00:00Z"), null,
                        201L, "汇总本周数据", "TODO", null, null),
                new ScheduleInput(2L, "整理周报", "TODO", Instant.parse("2035-06-16T09:00:00Z"), null,
                        202L, "写出下周计划", "TODO", null, null),
                // Task 3: Preferred task without deadline, total 45 min
                new ScheduleInput(3L, "Redis 缓存重构", "TODO", null, 45,
                        301L, "编写淘汰策略单测", "TODO", null, 20),
                new ScheduleInput(3L, "Redis 缓存重构", "TODO", null, 45,
                        302L, "验证并发刷新逻辑", "TODO", null, 25)
        ));
    }

    @Test
    void durationOnlyGeneratesCloseToBudgetByDeadlineAndSupportsPartialLargeTask() {
        var options = sampleOptions();
        // Budget 70m: Urgent Task 2 (10+10=20m) + Task 1 first step (30m) = 50m; Task 1 step 2 (30m) > remaining 20m -> stops task 1, Task 3 step 1 (20m) fits! Total = 70m!
        var plan = TodayPlanPlanner.generatePlan("b1", 70, "", List.of(), options, List.of(), Set.of(), List.of(), null);

        assertThat(plan.entries()).extracting(e -> e.ref().stepId()).containsExactly(201L, 202L, 101L, 301L);
        assertThat(plan.entries().stream().mapToInt(PlanEntry::minutes).sum()).isEqualTo(70);
        assertThat(plan.advices()).extracting(Advice::code).contains("PARTIAL_TASK", "ESTIMATE_DEFAULTED");

        var snapshot = TodayPlanPlanner.buildSnapshot(plan, options, null);
        assertThat(snapshot.plannedRemainingMinutes()).isEqualTo(70);
        assertThat(snapshot.remainingBudgetGapMinutes()).isZero();
        assertThat(snapshot.groups()).hasSize(3);
        var paperGroup = snapshot.groups().stream().filter(g -> g.taskId() == 1L).findFirst().orElseThrow();
        assertThat(paperGroup.partial()).isTrue();
        assertThat(paperGroup.plannedStepCount()).isEqualTo(1);
        assertThat(paperGroup.taskRemainingStepCount()).isEqualTo(3);
    }

    @Test
    void preferenceTakesPriorityAndWarnsWhenBudgetConflictsWithPreference() {
        var options = sampleOptions();
        // Budget 15m, user wants "Redis" whose first step is 20m -> conflict advice + concrete suggestions
        var tightPlan = TodayPlanPlanner.generatePlan("b1", 15, "今天想把 Redis 缓存重构做完", List.of(), options, List.of(), Set.of(), List.of(), null);
        assertThat(tightPlan.advices()).extracting(Advice::code).contains("PREFERENCE_CONFLICT_BUDGET");
        var conflict = tightPlan.advices().stream().filter(a -> "PREFERENCE_CONFLICT_BUDGET".equals(a.code())).findFirst().orElseThrow();
        assertThat(conflict.message()).contains("Redis 缓存重构");
        assertThat(conflict.suggestions()).isNotEmpty();

        // Budget 30m: Redis step 1 (20m) fits, step 2 (25m) doesn't, plus Task 2 step 1 (10m) -> total 30m, partial preferred advice
        var partialPlan = TodayPlanPlanner.generatePlan("b1", 30, "优先 Redis", List.of(), options, List.of(), Set.of(), List.of(), null);
        assertThat(partialPlan.entries().getFirst().ref()).isEqualTo(new Ref(3L, 301L));
        assertThat(partialPlan.entries()).extracting(e -> e.ref().stepId()).containsExactly(301L, 201L);
        assertThat(partialPlan.advices()).extracting(Advice::code).contains("PREFERENCE_CONFLICT_BUDGET", "PARTIAL_TASK");
    }

    @Test
    void missingEstimatesFallBackToParentAllocationAndDefaults() {
        var options = TodayPlanPlanner.buildTaskOptions(List.of(
                new ScheduleInput(10L, "父估时分摊", "TODO", null, 35, 1001L, "已完成步骤", "COMPLETED", null, 10),
                new ScheduleInput(10L, "父估时分摊", "TODO", null, 35, 1002L, "已知估时", "TODO", null, 15),
                new ScheduleInput(10L, "父估时分摊", "TODO", null, 35, 1003L, "缺估时甲", "TODO", null, null),
                new ScheduleInput(10L, "父估时分摊", "TODO", null, 35, 1004L, "缺估时乙", "TODO", null, null),
                new ScheduleInput(11L, "无步骤任务", "TODO", null, null, null, null, null, null, null)
        ));
        var task10 = options.get(0);
        // remaining parent = 35 - 15 (explicit TODO) = 20 across 2 missing TODO steps => 10m each
        assertThat(task10.steps()).hasSize(4);
        assertThat(task10.steps().get(2).minutes()).isEqualTo(10);
        assertThat(task10.steps().get(2).estimatedDefaulted()).isTrue();
        assertThat(task10.steps().get(3).minutes()).isEqualTo(10);

        var task11 = options.get(1);
        assertThat(task11.minutes()).isEqualTo(25);
        assertThat(task11.estimatedDefaulted()).isTrue();
    }

    @Test
    void naturalLanguageAdjustmentReplansRemainingAndPreservesCompletedProgress() {
        var initialOptions = sampleOptions();
        var initialPlan = TodayPlanPlanner.generatePlan("b1", 90, "", List.of(), initialOptions, List.of(), Set.of(), List.of(), null);
        // Mark step 201L ("汇总本周数据") as completed in DB
        var updatedOptions = TodayPlanPlanner.buildTaskOptions(List.of(
                new ScheduleInput(1L, "毕业论文初稿", "IN_PROGRESS", Instant.parse("2035-06-20T12:00:00Z"), 90,
                        101L, "梳理目录框架", "TODO", null, 30),
                new ScheduleInput(1L, "毕业论文初稿", "IN_PROGRESS", Instant.parse("2035-06-20T12:00:00Z"), 90,
                        102L, "撰写引言部分", "TODO", null, 30),
                new ScheduleInput(2L, "整理周报", "IN_PROGRESS", Instant.parse("2035-06-16T09:00:00Z"), null,
                        201L, "汇总本周数据", "COMPLETED", null, null),
                new ScheduleInput(2L, "整理周报", "IN_PROGRESS", Instant.parse("2035-06-16T09:00:00Z"), null,
                        202L, "写出下周计划", "TODO", null, null),
                new ScheduleInput(3L, "Redis 缓存重构", "TODO", null, 45,
                        301L, "编写淘汰策略单测", "TODO", null, 20),
                new ScheduleInput(3L, "Redis 缓存重构", "TODO", null, 45,
                        302L, "验证并发刷新逻辑", "TODO", null, 25)
        ));

        var preserved = TodayPlanPlanner.collectCompletedRefs(initialPlan, updatedOptions);
        assertThat(preserved).containsExactly(new Ref(2L, 201L));

        var adjusted = TodayPlanAdjuster.adjustByRules(
                "b2",
                initialPlan,
                80,
                "把 Redis 放前面，只剩一小时了，今天不做周报",
                updatedOptions,
                preserved
        );

        assertThat(adjusted.budgetMinutes()).isEqualTo(60);
        assertThat(adjusted.preservedCompleted()).containsExactly(new Ref(2L, 201L));
        assertThat(adjusted.entries()).extracting(e -> e.ref().taskId()).doesNotContain(2L);
        assertThat(adjusted.entries().getFirst().ref()).isEqualTo(new Ref(3L, 301L));
        assertThat(adjusted.entries().stream().mapToInt(PlanEntry::minutes).sum()).isLessThanOrEqualTo(60);

        var snapshot = TodayPlanPlanner.buildSnapshot(adjusted, updatedOptions, null);
        assertThat(snapshot.completedItems()).hasSize(1);
        assertThat(snapshot.completedItems().getFirst().ref()).isEqualTo(new Ref(2L, 201L));
        assertThat(snapshot.completedMinutes()).isEqualTo(10);
    }

    @Test
    void validatorRejectsOutOfOrderDuplicateOverBudgetAndForeignReferences() {
        var options = sampleOptions();
        // Out of order: 102 before 101
        assertThatThrownBy(() -> TodayPlanPlanner.validateCandidateEntries(
                List.of(new Ref(1L, 102L)), options, 120))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("前置步骤");

        // Duplicate ref
        assertThatThrownBy(() -> TodayPlanPlanner.validateCandidateEntries(
                List.of(new Ref(1L, 101L), new Ref(1L, 101L)), options, 120))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("重复");

        // Over budget (30+30 > 50)
        assertThatThrownBy(() -> TodayPlanPlanner.validateCandidateEntries(
                List.of(new Ref(1L, 101L), new Ref(1L, 102L)), options, 50))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("上限");

        // Foreign task
        assertThatThrownBy(() -> TodayPlanPlanner.validateCandidateEntries(
                List.of(new Ref(999L, null)), options, 120))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("本人");
    }

    @Test
    void parentTaskCompletionDoesNotMarkTodoStepsAsCompleted() {
        var options = TodayPlanPlanner.buildTaskOptions(List.of(
                new ScheduleInput(5L, "已手动完成父任务", "COMPLETED", null, 30, 501L, "仍为 TODO 的步骤", "TODO", null, 15),
                new ScheduleInput(5L, "已手动完成父任务", "COMPLETED", null, 30, 502L, "已完成的步骤", "COMPLETED", null, 15)
        ));
        var task = options.getFirst();
        assertThat(task.completed()).isTrue();
        assertThat(task.steps().get(0).completed()).isFalse();
        assertThat(task.steps().get(1).completed()).isTrue();

        var previous = new PlanDocument("b1", Source.RULES, 30, "", null, List.of(),
                List.of(new PlanEntry(new Ref(5L, 501L), 15), new PlanEntry(new Ref(5L, 502L), 15)),
                List.of(), "", List.of());
        var preserved = TodayPlanPlanner.collectCompletedRefs(previous, options);
        assertThat(preserved).containsExactly(new Ref(5L, 502L));
        var snapshot = TodayPlanPlanner.buildSnapshot(previous, options, null);
        assertThat(snapshot.completedItems()).extracting(CompletedItemView::ref).containsExactly(new Ref(5L, 502L));
    }

    @Test
    void unrecognizedAdjustmentUsesLiveStepEstimatesAndPreservesStepOrder() {
        var oldDoc = new PlanDocument("b1", Source.RULES, 30, "", null, List.of(),
                List.of(new PlanEntry(new Ref(1L, 101L), 10), new PlanEntry(new Ref(1L, 102L), 10)),
                List.of(), "", List.of());
        // Live DB now says step 101 takes 60m (exceeds 30m budget) and step 102 takes 10m (cannot be kept without predecessor 101)
        var liveOptions = TodayPlanPlanner.buildTaskOptions(List.of(
                new ScheduleInput(1L, "大任务", "TODO", null, 70, 101L, "步骤一", "TODO", null, 60),
                new ScheduleInput(1L, "大任务", "TODO", null, 70, 102L, "步骤二", "TODO", null, 10)
        ));

        var adjusted = TodayPlanAdjuster.adjustByRules("b2", oldDoc, 30, "随便聊聊心情", liveOptions, List.of());
        assertThat(adjusted.advices()).extracting(Advice::code).contains("ADJUSTMENT_UNRECOGNIZED");
        assertThat(adjusted.entries()).isEmpty();
    }
}
