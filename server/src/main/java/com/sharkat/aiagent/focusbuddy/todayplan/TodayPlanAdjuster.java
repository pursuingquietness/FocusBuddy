package com.sharkat.aiagent.focusbuddy.todayplan;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;

final class TodayPlanAdjuster {
    private static final Pattern HOURS_DECIMAL = Pattern.compile("(?:只剩|还剩|只有|改成|改为|调整到|调整为|压缩到|缩到|留出)?\\s*(\\d+(?:\\.\\d+)?)\\s*(?:个?小时|h|hr|hrs)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MINUTES_EXPLICIT = Pattern.compile("(?:只剩|还剩|只有|改成|改为|调整到|调整为|压缩到|缩到|留出)?\\s*(\\d+)\\s*(?:分钟|min|mins|m\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HALF_HOUR = Pattern.compile("半个?小时");
    private static final Pattern CN_HOUR = Pattern.compile("(?:只剩|还剩|只有|改成|改为|调整到|调整为|压缩到|缩到)?\\s*([一二两三四五六七八九十])\\s*个?小时(半)?");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[,，。.;；\\n]+");

    private static final Pattern FRONT_PATTERN = Pattern.compile("(?:把|将)?\\s*(.+?)\\s*(?:放到?最?前面?|提前|调到?前面?|优先安排|放前头)");
    private static final Pattern LEAD_FRONT_PATTERN = Pattern.compile("(?:先做|先安排|优先做|优先处理|优先)\\s*(.+)");
    private static final Pattern EXCLUDE_PATTERN = Pattern.compile("(?:今天不做|先不做|暂时不做|暂缓|去掉|移除|取消安排|跳过|延后)\\s*(.+)");
    private static final Pattern DEMOTE_PATTERN = Pattern.compile("(?:把|将)?\\s*(.+?)\\s*(?:放到?最后|放到?后面?|往后放|排在最后|延后)");

    private TodayPlanAdjuster() { }

    record ParsedAdjustment(
            Integer newBudgetMinutes,
            List<String> promoteQueries,
            List<String> excludeQueries,
            List<String> demoteQueries,
            boolean recognized
    ) { }

    static ParsedAdjustment parse(String instruction) {
        if (instruction == null || instruction.isBlank()) {
            throw TodayPlanPlanner.invalid("请输入调整说明，例如「把 Redis 放前面」或「只剩一小时了」。");
        }
        String text = instruction.trim();
        Integer budget = extractBudget(text);
        var promotes = new ArrayList<String>();
        var excludes = new ArrayList<String>();
        var demotes = new ArrayList<String>();

        for (String rawClause : CLAUSE_SPLIT.split(text)) {
            String clause = rawClause.trim();
            if (clause.isEmpty()) continue;

            Matcher demote = DEMOTE_PATTERN.matcher(clause);
            if (demote.find()) {
                String target = cleanTarget(demote.group(1));
                if (!target.isEmpty()) demotes.add(target);
                continue;
            }
            Matcher exclude = EXCLUDE_PATTERN.matcher(clause);
            if (exclude.find()) {
                String target = cleanTarget(exclude.group(1));
                if (!target.isEmpty()) excludes.add(target);
                continue;
            }
            Matcher front = FRONT_PATTERN.matcher(clause);
            if (front.find()) {
                String target = cleanTarget(front.group(1));
                if (!target.isEmpty()) promotes.add(target);
                continue;
            }
            Matcher leadFront = LEAD_FRONT_PATTERN.matcher(clause);
            if (leadFront.find()) {
                String target = cleanTarget(leadFront.group(1));
                if (!target.isEmpty()) promotes.add(target);
            }
        }

        boolean recognized = budget != null || !promotes.isEmpty() || !excludes.isEmpty() || !demotes.isEmpty();
        return new ParsedAdjustment(budget, List.copyOf(promotes), List.copyOf(excludes), List.copyOf(demotes), recognized);
    }

    static PlanDocument adjustByRules(
            String basis,
            PlanDocument baseDoc,
            int currentRemainingBudget,
            String instruction,
            List<TaskOption> tasks,
            List<Ref> preservedCompleted
    ) {
        ParsedAdjustment parsed = parse(instruction);
        int targetBudget = parsed.newBudgetMinutes() != null ? parsed.newBudgetMinutes() : currentRemainingBudget;
        TodayPlanPlanner.validateBudget(targetBudget);

        if (!parsed.recognized()) {
            var keptEntries = trimToBudget(baseDoc == null ? List.of() : baseDoc.entries(), tasks, targetBudget);
            var advices = new ArrayList<Advice>();
            advices.add(new Advice(
                    "ADJUSTMENT_UNRECOGNIZED",
                    "warning",
                    "暂未识别到明确的调整指令，已保留当前剩余计划。",
                    List.of("试试「把 Redis 放前面」", "试试「只剩一小时了」", "试试「今天不做周报」")
            ));
            return new PlanDocument(
                    basis,
                    Source.RULES,
                    targetBudget,
                    baseDoc == null ? "" : baseDoc.preferenceText(),
                    instruction.trim(),
                    preservedCompleted,
                    keptEntries,
                    advices,
                    TodayPlanPlanner.buildSummary(keptEntries.size(),
                            keptEntries.stream().mapToInt(PlanEntry::minutes).sum(), targetBudget,
                            baseDoc == null ? "" : baseDoc.preferenceText()),
                    baseDoc == null ? List.of() : baseDoc.priorityTaskIds()
            );
        }

        var promotedIds = matchTaskIds(parsed.promoteQueries(), tasks);
        var excludedIds = new HashSet<>(matchTaskIds(parsed.excludeQueries(), tasks));
        var demotedIds = matchTaskIds(parsed.demoteQueries(), tasks);

        var priorityIds = new ArrayList<Long>();
        for (Long id : promotedIds) {
            if (!excludedIds.contains(id) && !priorityIds.contains(id)) priorityIds.add(id);
        }
        if (baseDoc != null) {
            for (Long id : baseDoc.priorityTaskIds()) {
                if (!excludedIds.contains(id) && !demotedIds.contains(id) && !priorityIds.contains(id)) {
                    priorityIds.add(id);
                }
            }
        }
        // Keep existing planned tasks ahead of completely unmentioned tasks when only shrinking time or excluding.
        if (baseDoc != null) {
            for (var entry : baseDoc.entries()) {
                long tid = entry.ref().taskId();
                if (!excludedIds.contains(tid) && !demotedIds.contains(tid) && !priorityIds.contains(tid)) {
                    priorityIds.add(tid);
                }
            }
        }

        String prefText = baseDoc == null ? "" : baseDoc.preferenceText();
        // If user explicitly promoted another task, check conflicts against that promoted target.
        String effectivePref = promotedIds.isEmpty() ? prefText : String.join(" ", parsed.promoteQueries());
        var doc = TodayPlanPlanner.generatePlan(
                basis,
                targetBudget,
                effectivePref,
                priorityIds,
                tasks,
                preservedCompleted,
                excludedIds,
                demotedIds,
                instruction.trim()
        );

        var advices = new ArrayList<>(doc.advices());
        if (!parsed.promoteQueries().isEmpty() && promotedIds.isEmpty()) {
            advices.add(new Advice("PREFERENCE_NOT_FOUND", "info",
                    "未找到需要提前的任务「" + String.join("、", parsed.promoteQueries()) + "」。",
                    List.of("可使用任务标题关键词，或在列表中使用上移按钮")));
        }
        if (!parsed.excludeQueries().isEmpty() && excludedIds.isEmpty()) {
            advices.add(new Advice("PREFERENCE_NOT_FOUND", "info",
                    "未找到需要暂缓的任务「" + String.join("、", parsed.excludeQueries()) + "」。",
                    List.of("可使用任务标题关键词，或在列表点击移出")));
        }

        return new PlanDocument(
                doc.basis(),
                Source.RULES,
                doc.budgetMinutes(),
                prefText,
                doc.adjustmentText(),
                doc.preservedCompleted(),
                doc.entries(),
                advices,
                doc.summary(),
                priorityIds
        );
    }

    private static List<PlanEntry> trimToBudget(List<PlanEntry> existing, List<TaskOption> tasks, int budget) {
        var taskById = new HashMap<Long, TaskOption>();
        for (var t : tasks) taskById.put(t.taskId(), t);
        var keptRefs = new ArrayList<Ref>();
        var seen = new HashSet<Ref>();
        var parentUsed = new HashSet<Long>();
        var stepsUsed = new HashSet<Long>();
        var seenStepsByTask = new HashMap<Long, Set<Long>>();
        int sum = 0;

        for (var entry : existing) {
            if (entry == null || entry.ref() == null) continue;
            var ref = entry.ref();
            if (!seen.add(ref)) continue;
            var task = taskById.get(ref.taskId());
            if (task == null || !task.eligible()) continue;

            int liveMinutes;
            if (ref.stepId() == null) {
                if (stepsUsed.contains(ref.taskId()) || task.steps().stream().anyMatch(StepOption::eligible)) {
                    continue;
                }
                liveMinutes = task.minutes();
                if (sum + liveMinutes > budget) continue;
                parentUsed.add(ref.taskId());
            } else {
                if (parentUsed.contains(ref.taskId())) continue;
                var step = task.steps().stream().filter(s -> ref.equals(s.ref()) && s.eligible()).findFirst().orElse(null);
                if (step == null) continue;
                var prior = seenStepsByTask.computeIfAbsent(ref.taskId(), k -> new HashSet<>());
                boolean missingPredecessor = false;
                for (var candidate : task.steps()) {
                    if (candidate.ref().equals(ref)) break;
                    if (candidate.eligible() && !prior.contains(candidate.ref().stepId())) {
                        missingPredecessor = true;
                        break;
                    }
                }
                if (missingPredecessor) continue;
                liveMinutes = step.minutes();
                if (sum + liveMinutes > budget) continue;
                stepsUsed.add(ref.taskId());
                prior.add(ref.stepId());
            }
            keptRefs.add(ref);
            sum += liveMinutes;
        }
        return TodayPlanPlanner.validateCandidateEntries(keptRefs, tasks, budget);
    }

    private static List<Long> matchTaskIds(List<String> queries, List<TaskOption> tasks) {
        var matched = new ArrayList<Long>();
        for (String q : queries) {
            var keywords = TodayPlanPlanner.extractKeywords(q);
            if (keywords.isEmpty()) keywords = List.of(q.toLowerCase(Locale.ROOT));
            for (var task : tasks) {
                if (task.eligible() && TodayPlanPlanner.matchScore(task, keywords) > 0 && !matched.contains(task.taskId())) {
                    matched.add(task.taskId());
                }
            }
        }
        return matched;
    }

    private static Integer extractBudget(String text) {
        Matcher minMatcher = MINUTES_EXPLICIT.matcher(text);
        if (minMatcher.find()) {
            int mins = Integer.parseInt(minMatcher.group(1));
            TodayPlanPlanner.validateBudget(mins);
            return mins;
        }
        Matcher hourMatcher = HOURS_DECIMAL.matcher(text);
        if (hourMatcher.find()) {
            double hours = Double.parseDouble(hourMatcher.group(1));
            int mins = (int) Math.round(hours * 60.0);
            TodayPlanPlanner.validateBudget(mins);
            return mins;
        }
        Matcher cnHour = CN_HOUR.matcher(text);
        if (cnHour.find()) {
            int base = cnDigit(cnHour.group(1));
            int mins = base * 60 + (cnHour.group(2) != null ? 30 : 0);
            TodayPlanPlanner.validateBudget(mins);
            return mins;
        }
        if (HALF_HOUR.matcher(text).find()) {
            return 30;
        }
        return null;
    }

    private static int cnDigit(String ch) {
        return switch (ch) {
            case "一" -> 1;
            case "二", "两" -> 2;
            case "三" -> 3;
            case "四" -> 4;
            case "五" -> 5;
            case "六" -> 6;
            case "七" -> 7;
            case "八" -> 8;
            case "九" -> 9;
            case "十" -> 10;
            default -> 1;
        };
    }

    private static String cleanTarget(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim()
                .replaceAll("^(?:这个|那个|任务|步骤|先把|把|将)+", "")
                .replaceAll("(?:这个|那个|任务|步骤|吧|了|啊|呀)+$", "")
                .trim();
        return cleaned;
    }
}
