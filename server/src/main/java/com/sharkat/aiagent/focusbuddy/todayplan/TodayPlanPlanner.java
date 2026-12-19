package com.sharkat.aiagent.focusbuddy.todayplan;

import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.repository.TaskRepository;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;

final class TodayPlanPlanner {
    static final int MIN_BUDGET_MINUTES = 5;
    static final int MAX_BUDGET_MINUTES = 720;
    static final int DEFAULT_TASK_MINUTES = 25;
    static final int DEFAULT_STEP_MINUTES = 10;

    private static final Pattern SPLIT_PATTERN = Pattern.compile("[\\s,，。.;；、/|+!！?？:：\"'“”‘’()（）\\[\\]{}]+");
    private static final Set<String> STOP_WORDS = Set.of(
            "今天", "今日", "特别", "想", "想要", "想先", "完成", "做", "做完", "优先", "先", "把",
            "和", "与", "以及", "还有", "一下", "一个", "的", "了", "吧", "尽量", "安排", "计划", "任务", "步骤",
            "the", "and", "or", "to", "for", "with", "today", "finish", "do"
    );

    private TodayPlanPlanner() { }

    static List<TaskOption> buildTaskOptions(List<TaskRepository.ScheduleInput> rows) {
        var groups = new LinkedHashMap<Long, List<TaskRepository.ScheduleInput>>();
        for (var row : rows) {
            groups.computeIfAbsent(row.taskId(), id -> new ArrayList<>()).add(row);
        }
        var options = new ArrayList<TaskOption>();
        for (var group : groups.values()) {
            var head = group.getFirst();
            boolean active = "TODO".equals(head.taskStatus()) || "IN_PROGRESS".equals(head.taskStatus());
            boolean completed = "COMPLETED".equals(head.taskStatus());
            int taskMinutes = head.taskEstimate() == null ? DEFAULT_TASK_MINUTES : head.taskEstimate();
            boolean taskDefaulted = head.taskEstimate() == null;

            var pendingRows = group.stream()
                    .filter(step -> step.stepId() != null && "TODO".equals(step.stepStatus()))
                    .toList();
            long missingCount = pendingRows.stream().filter(step -> step.stepEstimate() == null).count();
            int explicitSum = pendingRows.stream()
                    .map(TaskRepository.ScheduleInput::stepEstimate)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .sum();
            int remainingParent = head.taskEstimate() == null ? 0 : Math.max(0, head.taskEstimate() - explicitSum);

            var steps = new ArrayList<StepOption>();
            int stepPos = 0;
            int completedStepCount = 0;
            int totalStepCount = 0;
            int remainingMinutes = 0;
            for (var row : group) {
                if (row.stepId() == null) continue;
                stepPos++;
                totalStepCount++;
                boolean todo = "TODO".equals(row.stepStatus());
                boolean stepCompleted = "COMPLETED".equals(row.stepStatus());
                if (stepCompleted) completedStepCount++;
                boolean defaulted = row.stepEstimate() == null;
                int minutes = defaulted ? DEFAULT_STEP_MINUTES : row.stepEstimate();
                if (todo && defaulted && head.taskEstimate() != null && missingCount > 0) {
                    minutes = Math.max(1, (int) ((remainingParent + missingCount - 1) / missingCount));
                    remainingParent = Math.max(0, remainingParent - minutes);
                    missingCount--;
                }
                boolean eligible = active && todo;
                if (eligible) remainingMinutes += minutes;
                steps.add(new StepOption(
                        new Ref(row.taskId(), row.stepId()),
                        row.description(),
                        stepPos,
                        minutes,
                        row.stepEstimate(),
                        defaulted,
                        earlier(head.taskDeadline(), row.stepDeadline()),
                        eligible,
                        stepCompleted
                ));
            }
            if (steps.isEmpty() && active) {
                remainingMinutes = taskMinutes;
            } else if (active && steps.stream().noneMatch(StepOption::eligible)) {
                remainingMinutes = taskMinutes;
            }
            options.add(new TaskOption(
                    head.taskId(),
                    head.title(),
                    taskMinutes,
                    head.taskEstimate(),
                    taskDefaulted,
                    head.taskDeadline(),
                    active,
                    completed,
                    completedStepCount,
                    totalStepCount,
                    remainingMinutes,
                    List.copyOf(steps)
            ));
        }
        return List.copyOf(options);
    }

    static List<String> extractKeywords(String text) {
        if (text == null || text.isBlank()) return List.of();
        String trimmed = text.trim();
        var tokens = new LinkedHashSet<String>();
        for (String raw : SPLIT_PATTERN.split(trimmed)) {
            String cleaned = stripFillerWords(raw);
            if (cleaned.isEmpty()) continue;
            if (cleaned.length() >= 2 || isSingleCjk(cleaned)) {
                tokens.add(cleaned.toLowerCase(Locale.ROOT));
            }
        }
        if (tokens.isEmpty() && trimmed.length() >= 1) {
            String fallback = stripFillerWords(trimmed);
            if (!fallback.isEmpty()) tokens.add(fallback.toLowerCase(Locale.ROOT));
        }
        return List.copyOf(tokens);
    }

    private static String stripFillerWords(String input) {
        if (input == null) return "";
        String value = input.trim();
        if (value.isEmpty()) return "";
        if (STOP_WORDS.contains(value.toLowerCase(Locale.ROOT))) return "";
        for (String stop : STOP_WORDS) {
            if (stop.length() >= 2 && value.startsWith(stop) && value.length() > stop.length()) {
                value = value.substring(stop.length()).trim();
            }
            if (stop.length() >= 2 && value.endsWith(stop) && value.length() > stop.length()) {
                value = value.substring(0, value.length() - stop.length()).trim();
            }
        }
        return STOP_WORDS.contains(value.toLowerCase(Locale.ROOT)) ? "" : value;
    }

    private static boolean isSingleCjk(String value) {
        if (value.codePointCount(0, value.length()) != 1) return false;
        int cp = value.codePointAt(0);
        return Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN;
    }

    static int matchScore(TaskOption task, List<String> keywords) {
        if (keywords.isEmpty()) return 0;
        String title = task.title() == null ? "" : task.title().toLowerCase(Locale.ROOT);
        int score = 0;
        for (String kw : keywords) {
            if (title.contains(kw)) {
                score += 10;
            } else if (task.steps().stream()
                    .anyMatch(s -> s.eligible() && s.label() != null && s.label().toLowerCase(Locale.ROOT).contains(kw))) {
                score += 4;
            }
        }
        return score;
    }

    static List<StepOption> schedulableItems(TaskOption task) {
        if (!task.eligible()) return List.of();
        var pending = task.steps().stream().filter(StepOption::eligible).toList();
        if (!pending.isEmpty()) return pending;
        if (task.steps().isEmpty()) {
            return List.of(new StepOption(
                    new Ref(task.taskId(), null),
                    task.title(),
                    1,
                    task.minutes(),
                    task.estimate(),
                    task.estimatedDefaulted(),
                    task.deadlineAt(),
                    true,
                    false
            ));
        }
        // All steps are completed while parent task is still active.
        return List.of(new StepOption(
                new Ref(task.taskId(), null),
                task.title(),
                1,
                task.minutes(),
                task.estimate(),
                task.estimatedDefaulted(),
                task.deadlineAt(),
                true,
                false
        ));
    }

    static PlanDocument generatePlan(
            String basis,
            int budgetMinutes,
            String preferenceText,
            List<Long> priorityTaskIds,
            List<TaskOption> tasks,
            List<Ref> preservedCompleted,
            Set<Long> excludedTaskIds,
            List<Long> demotedTaskIds,
            String adjustmentText
    ) {
        validateBudget(budgetMinutes);
        String pref = preferenceText == null ? "" : preferenceText.trim();
        List<Long> safePriority = priorityTaskIds == null ? List.of() : priorityTaskIds;
        Set<Long> excluded = excludedTaskIds == null ? Set.of() : excludedTaskIds;
        List<Long> demoted = demotedTaskIds == null ? List.of() : demotedTaskIds;
        List<String> keywords = extractKeywords(pref);

        var eligibleTasks = new ArrayList<TaskOption>();
        var baseOrderIndex = new HashMap<Long, Integer>();
        for (int i = 0; i < tasks.size(); i++) {
            var task = tasks.get(i);
            if (task.eligible() && !excluded.contains(task.taskId())) {
                eligibleTasks.add(task);
                baseOrderIndex.put(task.taskId(), i);
            }
        }

        var matchScores = new HashMap<Long, Integer>();
        for (var task : eligibleTasks) {
            matchScores.put(task.taskId(), matchScore(task, keywords));
        }
        var priorityPos = new HashMap<Long, Integer>();
        for (int i = 0; i < safePriority.size(); i++) {
            priorityPos.putIfAbsent(safePriority.get(i), i);
        }
        var demotedSet = new HashSet<>(demoted);

        eligibleTasks.sort((a, b) -> {
            int demoteCmp = Boolean.compare(demotedSet.contains(a.taskId()), demotedSet.contains(b.taskId()));
            if (demoteCmp != 0) return demoteCmp;
            int prefCmp = Integer.compare(matchScores.getOrDefault(b.taskId(), 0), matchScores.getOrDefault(a.taskId(), 0));
            if (prefCmp != 0) return prefCmp;
            int priA = priorityPos.getOrDefault(a.taskId(), Integer.MAX_VALUE);
            int priB = priorityPos.getOrDefault(b.taskId(), Integer.MAX_VALUE);
            int priCmp = Integer.compare(priA, priB);
            if (priCmp != 0) return priCmp;
            Instant ddlA = effectiveTaskDeadline(a);
            Instant ddlB = effectiveTaskDeadline(b);
            if (ddlA != null && ddlB != null) {
                int ddlCmp = ddlA.compareTo(ddlB);
                if (ddlCmp != 0) return ddlCmp;
            } else if (ddlA != null || ddlB != null) {
                return ddlA != null ? -1 : 1;
            }
            int effCmp = Integer.compare(a.remainingMinutes(), b.remainingMinutes());
            if (effCmp != 0) return effCmp;
            return Integer.compare(baseOrderIndex.getOrDefault(a.taskId(), 0), baseOrderIndex.getOrDefault(b.taskId(), 0));
        });

        var entries = new ArrayList<PlanEntry>();
        int used = 0;
        boolean anyDefaulted = false;
        var partialTasks = new ArrayList<String>();
        var preferredUnfitTasks = new ArrayList<TaskOption>();
        var preferredPartialTasks = new ArrayList<String>();

        for (var task : eligibleTasks) {
            var items = schedulableItems(task);
            int takenForTask = 0;
            for (var item : items) {
                if (used + item.minutes() <= budgetMinutes) {
                    entries.add(new PlanEntry(item.ref(), item.minutes()));
                    used += item.minutes();
                    takenForTask++;
                    if (item.estimatedDefaulted()) anyDefaulted = true;
                } else {
                    // Preserve step order within a task: cannot skip an earlier step to take a later one.
                    break;
                }
            }
            boolean isPreferred = matchScores.getOrDefault(task.taskId(), 0) > 0;
            if (takenForTask > 0 && takenForTask < items.size()) {
                partialTasks.add(task.title());
                if (isPreferred) preferredPartialTasks.add(task.title());
            } else if (takenForTask == 0 && isPreferred && !items.isEmpty()) {
                preferredUnfitTasks.add(task);
            }
        }

        var advices = new ArrayList<Advice>();
        if (!keywords.isEmpty() && matchScores.values().stream().allMatch(s -> s == 0)) {
            advices.add(new Advice(
                    "PREFERENCE_NOT_FOUND",
                    "info",
                    "未在当前待办中找到与「" + pref + "」直接匹配的任务，已按截止时间与工作量安排计划。",
                    List.of("尝试使用任务标题中的关键词重新描述偏好", "或直接从下方待选任务中手动加入计划")
            ));
        }
        if (!preferredUnfitTasks.isEmpty() || !preferredPartialTasks.isEmpty()) {
            int preferredNeeded = eligibleTasks.stream()
                    .filter(t -> matchScores.getOrDefault(t.taskId(), 0) > 0)
                    .mapToInt(TaskOption::remainingMinutes)
                    .sum();
            var suggestions = new ArrayList<String>();
            if (preferredNeeded > budgetMinutes && preferredNeeded <= MAX_BUDGET_MINUTES) {
                suggestions.add("将今日可专注时长提高至约 " + preferredNeeded + " 分钟，可完整容纳偏好任务");
            }
            if (!preferredPartialTasks.isEmpty()) {
                suggestions.add("保持当前时长，今天先推进「" + String.join("、", preferredPartialTasks) + "」的前半部分步骤");
            } else if (!preferredUnfitTasks.isEmpty()) {
                var first = preferredUnfitTasks.getFirst();
                var firstStep = schedulableItems(first).getFirst();
                suggestions.add("「" + first.title() + "」第一步预计 " + firstStep.minutes()
                        + " 分钟，可下调步骤估时或增加时长后再优先安排");
            }
            suggestions.add("暂缓其他非紧急任务，把全部预算留给当前最想完成的任务");
            String msg = !preferredUnfitTasks.isEmpty()
                    ? "当前 " + budgetMinutes + " 分钟预算不足以启动偏好任务「" + preferredUnfitTasks.getFirst().title() + "」的首个待办步骤。"
                    : "当前 " + budgetMinutes + " 分钟预算无法一次做完偏好任务「" + String.join("、", preferredPartialTasks) + "」，已优先安排前面步骤。";
            advices.add(new Advice("PREFERENCE_CONFLICT_BUDGET", "warning", msg, suggestions));
        }
        if (!partialTasks.isEmpty()) {
            advices.add(new Advice(
                    "PARTIAL_TASK",
                    "info",
                    "大任务已按步骤顺序拆段安排今天能完成的部分：" + String.join("、", partialTasks) + "。",
                    List.of("完成今日步骤后可在下次计划继续推进剩余步骤")
            ));
        }
        if (anyDefaulted) {
            advices.add(new Advice(
                    "ESTIMATE_DEFAULTED",
                    "info",
                    "部分未设置估时的任务或步骤已按默认时长估算（任务 25 分钟 / 步骤 10 分钟），你可直接在列表中修改。",
                    List.of("点击步骤旁的时长即可就地调整，不影响历史进度")
            ));
        }

        String summary = buildSummary(entries.size(), used, budgetMinutes, pref);
        return new PlanDocument(
                basis,
                Source.RULES,
                budgetMinutes,
                pref,
                adjustmentText,
                preservedCompleted,
                entries,
                advices,
                summary,
                safePriority
        );
    }

    static List<PlanEntry> validateCandidateEntries(List<Ref> refs, List<TaskOption> tasks, int budgetMinutes) {
        validateBudget(budgetMinutes);
        if (refs == null) throw invalid("缺少计划步骤列表。");
        var taskById = new HashMap<Long, TaskOption>();
        for (var task : tasks) taskById.put(task.taskId(), task);

        var seen = new HashSet<Ref>();
        var parentUsed = new HashSet<Long>();
        var stepsUsed = new HashSet<Long>();
        var seenStepsByTask = new HashMap<Long, Set<Long>>();
        var result = new ArrayList<PlanEntry>();
        int totalMinutes = 0;

        for (var ref : refs) {
            if (ref == null || ref.taskId() <= 0 || (ref.stepId() != null && ref.stepId() <= 0)) {
                throw invalid("计划项引用无效。");
            }
            if (!seen.add(ref)) throw invalid("同一任务或步骤不能重复加入今日计划。");
            var task = taskById.get(ref.taskId());
            if (task == null || !task.eligible()) throw invalid("只能安排本人尚未完成或取消的任务。");

            if (ref.stepId() == null) {
                if (stepsUsed.contains(ref.taskId())) throw invalid("不能同时安排整项任务及其步骤。");
                if (task.steps().stream().anyMatch(StepOption::eligible)) {
                    throw invalid("存在待执行步骤的任务请按具体步骤安排。");
                }
                parentUsed.add(ref.taskId());
                totalMinutes += task.minutes();
                if (totalMinutes > budgetMinutes) throw invalid("计划总耗时超过今日可用时长上限。");
                result.add(new PlanEntry(ref, task.minutes()));
            } else {
                if (parentUsed.contains(ref.taskId())) throw invalid("不能同时安排整项任务及其步骤。");
                stepsUsed.add(ref.taskId());
                var step = task.steps().stream().filter(s -> ref.equals(s.ref())).findFirst()
                        .orElseThrow(() -> invalid("只能安排当前任务的待执行微步骤。"));
                if (!step.eligible()) throw invalid("已完成的步骤无需重复排入剩余计划。");

                var priorScheduled = seenStepsByTask.computeIfAbsent(ref.taskId(), k -> new HashSet<>());
                for (var candidate : task.steps()) {
                    if (candidate.ref().equals(ref)) break;
                    if (candidate.eligible() && !priorScheduled.contains(candidate.ref().stepId())) {
                        throw invalid("步骤「" + step.label() + "」必须排在其前置步骤之后。");
                    }
                }
                priorScheduled.add(ref.stepId());
                totalMinutes += step.minutes();
                if (totalMinutes > budgetMinutes) throw invalid("计划总耗时超过今日可用时长上限。");
                result.add(new PlanEntry(ref, step.minutes()));
            }
        }
        return List.copyOf(result);
    }

    static List<Ref> collectCompletedRefs(PlanDocument previous, List<TaskOption> tasks) {
        var existingTasks = new HashMap<Long, TaskOption>();
        for (var t : tasks) existingTasks.put(t.taskId(), t);

        var collected = new LinkedHashSet<Ref>();
        if (previous != null) {
            for (var ref : previous.preservedCompleted()) {
                if (refExists(ref, existingTasks)) collected.add(ref);
            }
            for (var entry : previous.entries()) {
                if (isEntryCompleted(entry.ref(), existingTasks)) collected.add(entry.ref());
            }
        }
        return List.copyOf(collected);
    }

    static List<Ref> newlyCompletedSince(PlanDocument previous, List<TaskOption> tasks) {
        if (previous == null) return List.of();
        var alreadyPreserved = new HashSet<>(previous.preservedCompleted());
        var existingTasks = new HashMap<Long, TaskOption>();
        for (var t : tasks) existingTasks.put(t.taskId(), t);

        var newly = new ArrayList<Ref>();
        for (var entry : previous.entries()) {
            if (!alreadyPreserved.contains(entry.ref()) && isEntryCompleted(entry.ref(), existingTasks)) {
                newly.add(entry.ref());
            }
        }
        return List.copyOf(newly);
    }

    static int sumEntryMinutes(List<Ref> refs, PlanDocument doc, List<TaskOption> tasks) {
        var storedMinutes = new HashMap<Ref, Integer>();
        if (doc != null) {
            for (var e : doc.entries()) storedMinutes.put(e.ref(), e.minutes());
        }
        var taskById = new HashMap<Long, TaskOption>();
        for (var t : tasks) taskById.put(t.taskId(), t);
        int sum = 0;
        for (var ref : refs) {
            sum += resolveItemMinutes(ref, storedMinutes.get(ref), taskById);
        }
        return sum;
    }

    static PlanSnapshot buildSnapshot(PlanDocument doc, List<TaskOption> tasks, FocusSession activeSession) {
        if (doc == null) return null;
        var taskById = new HashMap<Long, TaskOption>();
        for (var t : tasks) taskById.put(t.taskId(), t);

        var completedItems = new ArrayList<CompletedItemView>();
        var seenCompleted = new HashSet<Ref>();
        int completedMinutes = 0;

        for (var ref : doc.preservedCompleted()) {
            if (seenCompleted.add(ref) && refExists(ref, taskById)) {
                var view = buildCompletedItem(ref, null, taskById);
                if (view != null) {
                    completedItems.add(view);
                    completedMinutes += view.minutes();
                }
            }
        }
        for (var entry : doc.entries()) {
            if (isEntryCompleted(entry.ref(), taskById) && seenCompleted.add(entry.ref())) {
                var view = buildCompletedItem(entry.ref(), entry.minutes(), taskById);
                if (view != null) {
                    completedItems.add(view);
                    completedMinutes += view.minutes();
                }
            }
        }

        List<String> keywords = extractKeywords(doc.preferenceText());
        var groupedEntries = new LinkedHashMap<Long, List<PlanEntry>>();
        for (var entry : doc.entries()) {
            if (isEntryCompleted(entry.ref(), taskById)) continue;
            var task = taskById.get(entry.ref().taskId());
            if (task == null || !task.eligible()) continue;
            if (entry.ref().stepId() != null) {
                boolean stepEligible = task.steps().stream()
                        .anyMatch(s -> entry.ref().equals(s.ref()) && s.eligible());
                if (!stepEligible) continue;
            }
            groupedEntries.computeIfAbsent(entry.ref().taskId(), id -> new ArrayList<>()).add(entry);
        }

        var groups = new ArrayList<TaskGroupView>();
        var flatSteps = new ArrayList<PlannedStepView>();
        int orderIndex = 0;
        int plannedRemainingMinutes = 0;
        var plannedRefs = new HashSet<Ref>();

        for (var mapEntry : groupedEntries.entrySet()) {
            var task = taskById.get(mapEntry.getKey());
            var groupSteps = new ArrayList<PlannedStepView>();
            int groupMinutes = 0;
            for (var entry : mapEntry.getValue()) {
                orderIndex++;
                plannedRefs.add(entry.ref());
                StepOption step = findStepOption(task, entry.ref());
                int minutes = step != null ? step.minutes() : task.minutes();
                boolean inProgress = activeSession != null
                        && activeSession.taskId() == entry.ref().taskId()
                        && Objects.equals(activeSession.stepId(), entry.ref().stepId());
                var stepView = new PlannedStepView(
                        orderIndex,
                        entry.ref(),
                        step != null ? step.label() : task.title(),
                        step != null ? step.stepOrder() : 1,
                        minutes,
                        step != null ? step.estimate() : task.estimate(),
                        step != null ? step.estimatedDefaulted() : task.estimatedDefaulted(),
                        step != null ? step.deadlineAt() : task.deadlineAt(),
                        inProgress
                );
                groupSteps.add(stepView);
                flatSteps.add(stepView);
                groupMinutes += minutes;
                plannedRemainingMinutes += minutes;
            }
            int taskRemainingStepCount = (int) task.steps().stream().filter(StepOption::eligible).count();
            if (taskRemainingStepCount == 0 && task.eligible()) taskRemainingStepCount = 1;
            boolean partial = groupSteps.size() < taskRemainingStepCount;
            boolean preferredMatched = matchScore(task, keywords) > 0;
            groups.add(new TaskGroupView(
                    task.taskId(),
                    task.title(),
                    task.deadlineAt(),
                    groupMinutes,
                    task.remainingMinutes(),
                    groupSteps.size(),
                    taskRemainingStepCount,
                    task.completedStepCount(),
                    task.totalStepCount(),
                    partial,
                    preferredMatched,
                    List.copyOf(groupSteps)
            ));
        }

        var unplanned = new ArrayList<UnplannedTaskView>();
        for (var task : tasks) {
            if (!task.eligible()) continue;
            var remainingUnplanned = schedulableItems(task).stream()
                    .filter(item -> !plannedRefs.contains(item.ref()))
                    .toList();
            if (remainingUnplanned.isEmpty()) continue;
            int remainingMin = remainingUnplanned.stream().mapToInt(StepOption::minutes).sum();
            String reason = groupedEntries.containsKey(task.taskId()) ? "剩余步骤超出今日预算" : "暂未排入今日计划";
            unplanned.add(new UnplannedTaskView(
                    task.taskId(),
                    task.title(),
                    task.deadlineAt(),
                    remainingMin,
                    remainingUnplanned.size(),
                    reason,
                    remainingUnplanned
            ));
        }

        int totalPlannedMinutes = completedMinutes + plannedRemainingMinutes;
        int gapMinutes = Math.max(0, doc.budgetMinutes() - plannedRemainingMinutes);
        return new PlanSnapshot(
                doc.basis(),
                doc.source(),
                doc.budgetMinutes(),
                doc.preferenceText(),
                doc.adjustmentText(),
                completedMinutes,
                plannedRemainingMinutes,
                totalPlannedMinutes,
                gapMinutes,
                List.copyOf(completedItems),
                List.copyOf(groups),
                List.copyOf(flatSteps),
                List.copyOf(unplanned),
                doc.advices(),
                doc.summary()
        );
    }

    static void validateBudget(int budgetMinutes) {
        if (budgetMinutes < MIN_BUDGET_MINUTES || budgetMinutes > MAX_BUDGET_MINUTES) {
            throw invalid("今日可专注时长须在 " + MIN_BUDGET_MINUTES + "–" + MAX_BUDGET_MINUTES + " 分钟之间。");
        }
    }

    static String buildSummary(int stepCount, int usedMinutes, int budgetMinutes, String preferenceText) {
        if (stepCount == 0) {
            return "当前待办暂未匹配到可放入 " + budgetMinutes + " 分钟预算内的步骤，请调整时长或任务估时。";
        }
        String base = "已安排 " + stepCount + " 个步骤，预计 " + usedMinutes + " 分钟（预算 " + budgetMinutes + " 分钟）。";
        if (preferenceText != null && !preferenceText.isBlank()) {
            return base + " 已结合「" + preferenceText.trim() + "」优先排序。";
        }
        return base;
    }

    static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    private static Instant effectiveTaskDeadline(TaskOption task) {
        Instant best = task.deadlineAt();
        for (var step : task.steps()) {
            if (step.eligible() && step.deadlineAt() != null) {
                best = earlier(best, step.deadlineAt());
            }
        }
        return best;
    }

    private static Instant earlier(Instant first, Instant second) {
        if (first == null) return second;
        return second == null || first.isBefore(second) ? first : second;
    }

    private static boolean refExists(Ref ref, Map<Long, TaskOption> taskById) {
        var task = taskById.get(ref.taskId());
        if (task == null) return false;
        if (ref.stepId() == null) return true;
        return task.steps().stream().anyMatch(s -> ref.equals(s.ref()));
    }

    private static boolean isEntryCompleted(Ref ref, Map<Long, TaskOption> taskById) {
        var task = taskById.get(ref.taskId());
        if (task == null) return false;
        if (ref.stepId() == null) return task.completed();
        return task.steps().stream().anyMatch(s -> ref.equals(s.ref()) && s.completed());
    }

    private static int resolveItemMinutes(Ref ref, Integer fallbackMinutes, Map<Long, TaskOption> taskById) {
        var task = taskById.get(ref.taskId());
        if (task == null) return fallbackMinutes == null ? DEFAULT_STEP_MINUTES : fallbackMinutes;
        if (ref.stepId() == null) return task.minutes();
        return task.steps().stream()
                .filter(s -> ref.equals(s.ref()))
                .mapToInt(StepOption::minutes)
                .findFirst()
                .orElse(fallbackMinutes == null ? DEFAULT_STEP_MINUTES : fallbackMinutes);
    }

    private static StepOption findStepOption(TaskOption task, Ref ref) {
        if (ref.stepId() == null) return null;
        return task.steps().stream().filter(s -> ref.equals(s.ref())).findFirst().orElse(null);
    }

    private static CompletedItemView buildCompletedItem(Ref ref, Integer storedMinutes, Map<Long, TaskOption> taskById) {
        var task = taskById.get(ref.taskId());
        if (task == null) return null;
        if (ref.stepId() == null) {
            return new CompletedItemView(ref, task.taskId(), task.title(), task.title(),
                    storedMinutes != null ? storedMinutes : task.minutes());
        }
        var step = findStepOption(task, ref);
        String label = step != null ? step.label() : task.title();
        int minutes = storedMinutes != null ? storedMinutes : (step != null ? step.minutes() : DEFAULT_STEP_MINUTES);
        return new CompletedItemView(ref, task.taskId(), task.title(), label, minutes);
    }
}
