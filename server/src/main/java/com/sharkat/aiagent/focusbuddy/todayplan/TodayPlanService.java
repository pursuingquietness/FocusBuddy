package com.sharkat.aiagent.focusbuddy.todayplan;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sharkat.aiagent.focusbuddy.agent.QwenTodayPlanModel;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.*;
import static com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanData.*;

@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class TodayPlanService {
    static final int DEFAULT_BUDGET_MINUTES = 120;
    private static final int MAX_PREFERENCE_LENGTH = 200;
    private static final int MAX_INSTRUCTION_LENGTH = 300;
    private static final int MAX_MODEL_OUTPUT_CHARS = 16_384;

    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskRepository tasks;
    private final FocusSessionRepository sessions;
    private final UserPreferenceRepository preferences;
    private final TodayPlanRepository plans;
    private final QwenTodayPlanModel model;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ConcurrentHashMap<InFlightKey, String> inFlightRequests = new ConcurrentHashMap<>();

    public TodayPlanService(
            CurrentUserProvider identity,
            AppUserRepository users,
            TaskRepository tasks,
            FocusSessionRepository sessions,
            UserPreferenceRepository preferences,
            TodayPlanRepository plans,
            QwenTodayPlanModel model,
            ObjectMapper json,
            PlatformTransactionManager transactions
    ) {
        this.identity = identity;
        this.users = users;
        this.tasks = tasks;
        this.sessions = sessions;
        this.preferences = preferences;
        this.plans = plans;
        this.model = model;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
    }

    public View get(LocalDate date, String zone) {
        return tx.execute(status -> toView(snapshot(lockUser(), date, zone)));
    }

    public View generate(LocalDate date, GenerateCommand command, UUID requestId) {
        if (command == null || command.version() == null || command.budgetMinutes() == null) {
            throw TodayPlanPlanner.invalid("缺少今日计划版本或专注时长。");
        }
        TodayPlanPlanner.validateBudget(command.budgetMinutes());
        String preferenceText = normalizeText(command.preferenceText(), MAX_PREFERENCE_LENGTH, "今日目标偏好不能超过 200 字。");
        List<Long> priorityIds = normalizePriorityIds(command.priorityTaskIds());
        boolean useAi = Boolean.TRUE.equals(command.ai());
        String digest = requestId == null ? null : sha256(List.of(
                "today-plan-generate:v1", date, String.valueOf(command.zone()),
                command.version(), String.valueOf(command.basis()),
                command.budgetMinutes(), preferenceText, priorityIds, useAi
        ));

        var initial = tx.execute(status -> {
            long userId = lockUser();
            if (requestId != null) {
                var replayed = checkReplay(userId, requestId, digest, date, command.zone());
                if (replayed != null) return new PreparedGeneration(replayed, null, null, null);
            }
            var current = checked(userId, date, command.zone(), command.version(), command.basis());
            validateOwnedEligibleTaskIds(current, priorityIds);
            var preserved = collectPreservedCompleted(current.day(), current.tasks());
            var fallback = TodayPlanPlanner.generatePlan(
                    current.basis(),
                    command.budgetMinutes(),
                    preferenceText,
                    priorityIds,
                    current.tasks(),
                    preserved,
                    Set.of(),
                    List.of(),
                    null
            );
            if (!useAi || !model.available() || current.tasks().stream().noneMatch(TaskOption::eligible)) {
                saveDraft(current, fallback, command.budgetMinutes(), preferenceText, requestId, digest);
                return new PreparedGeneration(toView(snapshot(userId, date, current.day().zone())), null, null, null);
            }
            InFlightKey inFlightKey = reserveInFlight(userId, requestId, digest);
            return new PreparedGeneration(null, modelInput(command.budgetMinutes(), preferenceText, null, current.tasks(), fallback), requestId, inFlightKey);
        });

        if (initial.replayedView() != null) return initial.replayedView();

        try {
            var modelResult = model.generate(initial.modelInput(), requestId != null ? requestId.toString() : UUID.randomUUID().toString());
            return tx.execute(status -> {
                long userId = lockUser();
                if (requestId != null) {
                    var replayed = checkReplay(userId, requestId, digest, date, command.zone());
                    if (replayed != null) return replayed;
                }
                var current = checked(userId, date, command.zone(), command.version(), command.basis());
                validateOwnedEligibleTaskIds(current, priorityIds);
                var preserved = collectPreservedCompleted(current.day(), current.tasks());
                var fallback = TodayPlanPlanner.generatePlan(
                        current.basis(),
                        command.budgetMinutes(),
                        preferenceText,
                        priorityIds,
                        current.tasks(),
                        preserved,
                        Set.of(),
                        List.of(),
                        null
                );
                var draft = parseModelProposal(modelResult, current.basis(), command.budgetMinutes(), preferenceText, null, priorityIds, current.tasks(), preserved, fallback);
                saveDraft(current, draft, command.budgetMinutes(), preferenceText, requestId, digest);
                return toView(snapshot(userId, date, current.day().zone()));
            });
        } finally {
            releaseInFlight(initial.inFlightKey(), digest);
        }
    }

    public View adjust(LocalDate date, AdjustCommand command, UUID requestId) {
        if (command == null || command.version() == null) {
            throw TodayPlanPlanner.invalid("缺少今日计划版本。");
        }
        String instruction = normalizeText(command.instruction(), MAX_INSTRUCTION_LENGTH, "调整说明不能超过 300 字。");
        if (instruction.isEmpty()) {
            throw TodayPlanPlanner.invalid("请输入调整说明，例如「把 Redis 放前面」或「只剩一小时了」。");
        }
        boolean useAi = Boolean.TRUE.equals(command.ai());
        String digest = requestId == null ? null : sha256(List.of(
                "today-plan-adjust:v1", date, String.valueOf(command.zone()),
                command.version(), String.valueOf(command.basis()), instruction, useAi
        ));

        var initial = tx.execute(status -> {
            long userId = lockUser();
            if (requestId != null) {
                var replayed = checkReplay(userId, requestId, digest, date, command.zone());
                if (replayed != null) return new PreparedGeneration(replayed, null, null, null);
            }
            var current = checked(userId, date, command.zone(), command.version(), command.basis());
            var baseDoc = activeBaseDoc(current.day());
            int remainingBudget = resolveRemainingBudget(baseDoc, current.day(), current.tasks());
            var preserved = TodayPlanPlanner.collectCompletedRefs(baseDoc, current.tasks());
            var fallback = TodayPlanAdjuster.adjustByRules(
                    current.basis(), baseDoc, remainingBudget, instruction, current.tasks(), preserved);
            if (!useAi || !model.available() || current.tasks().stream().noneMatch(TaskOption::eligible)) {
                saveDraft(current, fallback, fallback.budgetMinutes(), fallback.preferenceText(), requestId, digest);
                return new PreparedGeneration(toView(snapshot(userId, date, current.day().zone())), null, null, null);
            }
            InFlightKey inFlightKey = reserveInFlight(userId, requestId, digest);
            return new PreparedGeneration(null, modelInput(fallback.budgetMinutes(), fallback.preferenceText(), instruction, current.tasks(), fallback), requestId, inFlightKey);
        });

        if (initial.replayedView() != null) return initial.replayedView();

        try {
            var modelResult = model.generate(initial.modelInput(), requestId != null ? requestId.toString() : UUID.randomUUID().toString());
            return tx.execute(status -> {
                long userId = lockUser();
                if (requestId != null) {
                    var replayed = checkReplay(userId, requestId, digest, date, command.zone());
                    if (replayed != null) return replayed;
                }
                var current = checked(userId, date, command.zone(), command.version(), command.basis());
                var baseDoc = activeBaseDoc(current.day());
                int remainingBudget = resolveRemainingBudget(baseDoc, current.day(), current.tasks());
                var preserved = TodayPlanPlanner.collectCompletedRefs(baseDoc, current.tasks());
                var fallback = TodayPlanAdjuster.adjustByRules(
                        current.basis(), baseDoc, remainingBudget, instruction, current.tasks(), preserved);
                var draft = parseModelProposal(modelResult, current.basis(), fallback.budgetMinutes(), fallback.preferenceText(),
                        instruction, fallback.priorityTaskIds(), current.tasks(), preserved, fallback);
                saveDraft(current, draft, draft.budgetMinutes(), draft.preferenceText(), requestId, digest);
                return toView(snapshot(userId, date, current.day().zone()));
            });
        } finally {
            releaseInFlight(initial.inFlightKey(), digest);
        }
    }

    public View reorder(LocalDate date, ReorderCommand command) {
        if (command == null || command.version() == null || command.items() == null) {
            throw TodayPlanPlanner.invalid("缺少今日计划版本或排序项。");
        }
        return tx.execute(status -> {
            long userId = lockUser();
            var current = checked(userId, date, command.zone(), command.version(), command.basis());
            var baseDoc = activeBaseDoc(current.day());
            int budget = command.budgetMinutes() != null
                    ? command.budgetMinutes()
                    : resolveRemainingBudget(baseDoc, current.day(), current.tasks());
            TodayPlanPlanner.validateBudget(budget);
            var validated = TodayPlanPlanner.validateCandidateEntries(command.items(), current.tasks(), budget);
            var preserved = TodayPlanPlanner.collectCompletedRefs(baseDoc, current.tasks());
            String pref = baseDoc != null ? baseDoc.preferenceText() : current.day().preferenceText();
            int used = validated.stream().mapToInt(PlanEntry::minutes).sum();
            var priorityIds = new ArrayList<Long>();
            for (var e : validated) {
                if (!priorityIds.contains(e.ref().taskId())) priorityIds.add(e.ref().taskId());
            }
            var draft = new PlanDocument(
                    current.basis(),
                    Source.MANUAL,
                    budget,
                    pref,
                    null,
                    preserved,
                    validated,
                    List.of(),
                    TodayPlanPlanner.buildSummary(validated.size(), used, budget, pref),
                    priorityIds
            );
            saveDraft(current, draft, budget, pref, null, null);
            return toView(snapshot(userId, date, current.day().zone()));
        });
    }

    public View confirm(LocalDate date, ActionCommand command, UUID requestId) {
        if (command == null || command.version() == null) {
            throw TodayPlanPlanner.invalid("缺少今日计划版本。");
        }
        String digest = requestId == null ? null : sha256(List.of(
                "today-plan-confirm:v1", date, String.valueOf(command.zone()),
                command.version(), String.valueOf(command.basis())
        ));
        return tx.execute(status -> {
            long userId = lockUser();
            if (requestId != null) {
                var replayed = checkReplay(userId, requestId, digest, date, command.zone());
                if (replayed != null) return replayed;
            }
            var current = checked(userId, date, command.zone(), command.version(), command.basis());
            var draft = current.day().draft();
            if (draft == null) {
                throw TodayPlanPlanner.invalid("当前没有待确认的计划草案。");
            }
            // Re-validate remaining items against live DB state before committing as formal confirmed plan.
            var taskById = new HashMap<Long, TaskOption>();
            for (var t : current.tasks()) taskById.put(t.taskId(), t);
            var remainingRefs = draft.entries().stream()
                    .map(PlanEntry::ref)
                    .filter(ref -> isStillEligible(ref, taskById))
                    .toList();
            var validated = TodayPlanPlanner.validateCandidateEntries(remainingRefs, current.tasks(), draft.budgetMinutes());
            var preserved = new LinkedHashSet<>(TodayPlanPlanner.collectCompletedRefs(current.day().confirmed(), current.tasks()));
            preserved.addAll(TodayPlanPlanner.collectCompletedRefs(draft, current.tasks()));
            var confirmed = new PlanDocument(
                    current.basis(),
                    draft.source(),
                    draft.budgetMinutes(),
                    draft.preferenceText(),
                    draft.adjustmentText(),
                    List.copyOf(preserved),
                    validated,
                    draft.advices(),
                    TodayPlanPlanner.buildSummary(
                            validated.size(),
                            validated.stream().mapToInt(PlanEntry::minutes).sum(),
                            draft.budgetMinutes(),
                            draft.preferenceText()
                    ),
                    draft.priorityTaskIds()
            );
            var nextDay = new DayRecord(
                    current.day().version() + 1,
                    current.day().zone(),
                    confirmed.budgetMinutes(),
                    confirmed.preferenceText(),
                    confirmed,
                    null
            );
            if (!plans.saveDay(current.userId(), current.date(), nextDay)) {
                throw new BusinessDataException(CONFLICT);
            }
            if (requestId != null) plans.saveRequest(current.userId(), requestId, digest, current.date());
            return toView(snapshot(userId, date, current.day().zone()));
        });
    }

    public View discard(LocalDate date, ActionCommand command) {
        if (command == null || command.version() == null) {
            throw TodayPlanPlanner.invalid("缺少今日计划版本。");
        }
        return tx.execute(status -> {
            long userId = lockUser();
            var current = checked(userId, date, command.zone(), command.version(), command.basis());
            var old = current.day();
            if (old.draft() == null) return toView(current);
            int restoredBudget = old.confirmed() != null ? old.confirmed().budgetMinutes() : old.budgetMinutes();
            String restoredPref = old.confirmed() != null ? old.confirmed().preferenceText() : old.preferenceText();
            var nextDay = new DayRecord(
                    old.version() + 1,
                    old.zone(),
                    restoredBudget,
                    restoredPref,
                    old.confirmed(),
                    null
            );
            if (!plans.saveDay(userId, date, nextDay)) {
                throw new BusinessDataException(CONFLICT);
            }
            return toView(snapshot(userId, date, old.zone()));
        });
    }

    public View estimate(LocalDate date, String zone, EstimateCommand edit) {
        if (edit == null || edit.ref() == null || edit.ref().taskId() <= 0
                || (edit.ref().stepId() != null && edit.ref().stepId() <= 0)
                || (edit.minutes() != null && (edit.minutes() < 1 || edit.minutes() > 720))) {
            throw TodayPlanPlanner.invalid("预计时长须为 1–720 分钟，或清空使用默认估时。");
        }
        return tx.execute(status -> {
            long userId = lockUser();
            if (!tasks.setScheduleEstimate(userId, edit.ref().taskId(), edit.ref().stepId(),
                    edit.minutes(), edit.previousMinutes())) {
                throw new BusinessDataException(CONFLICT);
            }
            return toView(snapshot(userId, date, zone));
        });
    }

    private View checkReplay(long userId, UUID requestId, String digest, LocalDate date, String zone) {
        var existing = plans.findRequest(userId, requestId).orElse(null);
        if (existing == null) return null;
        if (!digest.equals(existing.digest()) || !date.equals(existing.day())) {
            throw new BusinessDataException(CONFLICT);
        }
        return toView(snapshot(userId, date, zone));
    }

    private void saveDraft(Snapshot current, PlanDocument draft, int budgetMinutes, String preferenceText,
                           UUID requestId, String digest) {
        var old = current.day();
        var nextDay = new DayRecord(
                old.version() + 1,
                old.zone(),
                budgetMinutes,
                preferenceText,
                old.confirmed(),
                draft
        );
        if (!plans.saveDay(current.userId(), current.date(), nextDay)) {
            throw new BusinessDataException(CONFLICT);
        }
        if (requestId != null && digest != null) {
            plans.saveRequest(current.userId(), requestId, digest, current.date());
        }
    }

    private Snapshot checked(long userId, LocalDate date, String zone, Long version, String basis) {
        var current = snapshot(userId, date, zone);
        if (!Objects.equals(current.day().version(), version) || !Objects.equals(current.basis(), basis)) {
            throw new BusinessDataException(CONFLICT);
        }
        return current;
    }

    private Snapshot snapshot(long userId, LocalDate date, String requestedZone) {
        if (date == null || date.getYear() < 1900 || date.getYear() > 9998) {
            throw TodayPlanPlanner.invalid("日期超出支持范围。");
        }
        var day = plans.findDay(userId, date).orElseGet(() ->
                new DayRecord(0L, zone(requestedZone).getId(), DEFAULT_BUDGET_MINUTES, "", null, null));
        var historicalIds = Stream.of(day.confirmed(), day.draft())
                .filter(Objects::nonNull)
                .flatMap(doc -> Stream.concat(
                        doc.preservedCompleted().stream(),
                        doc.entries().stream().map(PlanEntry::ref)
                ))
                .map(Ref::taskId)
                .distinct()
                .toList();

        var prefs = new HashMap<String, String>();
        preferences.findAllByUserId(userId).forEach(p -> prefs.put(p.prefKey(), p.prefValue()));
        String taskMode = prefs.getOrDefault("task_order_mode", "deadline");
        String stepMode = prefs.getOrDefault("step_order_mode", "deadline");
        var options = TodayPlanPlanner.buildTaskOptions(tasks.scheduleInputs(
                userId, taskMode, !"desc".equals(prefs.get("task_deadline_order")), stepMode, historicalIds));
        var active = sessions.findActive(userId).orElse(null);
        String basis = sha256(List.of(userId, date, day.zone(), day.version(), taskMode, stepMode, options));
        return new Snapshot(userId, date, day, options, active, basis);
    }

    private View toView(Snapshot s) {
        return new View(
                s.date(),
                s.day().version(),
                s.day().zone(),
                s.day().budgetMinutes(),
                s.day().preferenceText(),
                s.tasks(),
                TodayPlanPlanner.buildSnapshot(s.day().confirmed(), s.tasks(), s.activeSession()),
                TodayPlanPlanner.buildSnapshot(s.day().draft(), s.tasks(), s.activeSession()),
                s.basis(),
                model.available()
        );
    }

    private PlanDocument parseModelProposal(
            QwenTodayPlanModel.Result modelResult,
            String basis,
            int budgetMinutes,
            String preferenceText,
            String adjustmentText,
            List<Long> priorityTaskIds,
            List<TaskOption> tasks,
            List<Ref> preservedCompleted,
            PlanDocument fallback
    ) {
        if (modelResult == null || modelResult.status() != QwenTodayPlanModel.Status.RESPONSE_RECEIVED
                || modelResult.output() == null || modelResult.output().length() > MAX_MODEL_OUTPUT_CHARS) {
            return withAiFallbackAdvice(fallback);
        }
        try {
            JsonNode root = json.reader()
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(modelResult.output());
            if (root == null || !root.isObject() || !root.path("items").isArray()) {
                return withAiFallbackAdvice(fallback);
            }
            var refs = new ArrayList<Ref>();
            for (var item : root.path("items")) {
                if (!item.isObject() || !item.has("taskId") || !item.has("stepId")) {
                    return withAiFallbackAdvice(fallback);
                }
                JsonNode tNode = item.get("taskId");
                if (!tNode.isIntegralNumber() || !tNode.canConvertToLong() || tNode.longValue() <= 0) {
                    return withAiFallbackAdvice(fallback);
                }
                JsonNode sNode = item.get("stepId");
                Long stepId = null;
                if (sNode != null && !sNode.isNull()) {
                    if (!sNode.isIntegralNumber() || !sNode.canConvertToLong() || sNode.longValue() <= 0) {
                        return withAiFallbackAdvice(fallback);
                    }
                    stepId = sNode.longValue();
                }
                refs.add(new Ref(tNode.longValue(), stepId));
            }
            var validated = TodayPlanPlanner.validateCandidateEntries(refs, tasks, budgetMinutes);
            var advices = new ArrayList<Advice>();
            if (root.path("advices").isArray()) {
                for (var adv : root.path("advices")) {
                    if (!adv.isObject()) continue;
                    String code = adv.path("code").asText("AI_NOTE");
                    String level = adv.path("level").asText("info");
                    String message = adv.path("message").asText("").trim();
                    if (message.isEmpty()) continue;
                    var sugs = new ArrayList<String>();
                    if (adv.path("suggestions").isArray()) {
                        for (var s : adv.path("suggestions")) {
                            if (s.isTextual() && !s.asText().isBlank()) sugs.add(s.asText().trim());
                        }
                    }
                    advices.add(new Advice(code, Set.of("info", "warning").contains(level) ? level : "info", message, sugs));
                }
            }
            int used = validated.stream().mapToInt(PlanEntry::minutes).sum();
            String summary = root.path("summary").isTextual() && !root.path("summary").asText().isBlank()
                    ? root.path("summary").asText().trim()
                    : TodayPlanPlanner.buildSummary(validated.size(), used, budgetMinutes, preferenceText);
            return new PlanDocument(
                    basis,
                    Source.AI,
                    budgetMinutes,
                    preferenceText,
                    adjustmentText,
                    preservedCompleted,
                    validated,
                    advices,
                    summary,
                    priorityTaskIds
            );
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            return withAiFallbackAdvice(fallback);
        }
    }

    private static PlanDocument withAiFallbackAdvice(PlanDocument fallback) {
        var advices = new ArrayList<>(fallback.advices());
        advices.add(new Advice(
                "AI_FALLBACK",
                "info",
                "当前使用本地可靠规则为你生成今日计划（未采用或未启用 AI 方案）。",
                List.of("可直接确认计划，或继续通过指令或按钮调整")
        ));
        return new PlanDocument(
                fallback.basis(),
                Source.RULES,
                fallback.budgetMinutes(),
                fallback.preferenceText(),
                fallback.adjustmentText(),
                fallback.preservedCompleted(),
                fallback.entries(),
                advices,
                fallback.summary(),
                fallback.priorityTaskIds()
        );
    }

    private String modelInput(int budgetMinutes, String preferenceText, String instruction,
                              List<TaskOption> tasks, PlanDocument fallback) {
        try {
            var eligibleTasks = tasks.stream().filter(TaskOption::eligible).toList();
            var payload = new LinkedHashMap<String, Object>();
            payload.put("budgetMinutes", budgetMinutes);
            payload.put("preferenceText", preferenceText == null ? "" : preferenceText);
            if (instruction != null) payload.put("instruction", instruction);
            payload.put("tasks", eligibleTasks);
            payload.put("ruleBaseline", fallback.entries());
            return json.writer()
                    .without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(payload);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to serialize today plan model input", failure);
        }
    }

    private static PlanDocument activeBaseDoc(DayRecord day) {
        return day.draft() != null ? day.draft() : day.confirmed();
    }

    private static int resolveRemainingBudget(PlanDocument baseDoc, DayRecord day, List<TaskOption> tasks) {
        if (baseDoc == null) return day.budgetMinutes();
        var newlyCompleted = TodayPlanPlanner.newlyCompletedSince(baseDoc, tasks);
        int newlyCompletedMin = TodayPlanPlanner.sumEntryMinutes(newlyCompleted, baseDoc, tasks);
        return Math.max(TodayPlanPlanner.MIN_BUDGET_MINUTES, baseDoc.budgetMinutes() - newlyCompletedMin);
    }

    private static boolean isStillEligible(Ref ref, Map<Long, TaskOption> taskById) {
        var task = taskById.get(ref.taskId());
        if (task == null || !task.eligible()) return false;
        if (ref.stepId() == null) {
            return task.steps().stream().noneMatch(StepOption::eligible);
        }
        return task.steps().stream().anyMatch(s -> ref.equals(s.ref()) && s.eligible());
    }

    private static void validateOwnedEligibleTaskIds(Snapshot current, List<Long> taskIds) {
        if (taskIds.isEmpty()) return;
        var eligible = new HashSet<Long>();
        for (var task : current.tasks()) {
            if (task.eligible()) eligible.add(task.taskId());
        }
        for (Long id : taskIds) {
            if (!eligible.contains(id)) {
                throw TodayPlanPlanner.invalid("所选任务不存在、无权访问或当前不可安排。");
            }
        }
    }

    private static List<Long> normalizePriorityIds(List<Long> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        var result = new ArrayList<Long>();
        for (Long id : raw) {
            if (id == null || id <= 0) throw TodayPlanPlanner.invalid("任务编号无效。");
            if (!result.contains(id)) result.add(id);
        }
        return List.copyOf(result);
    }

    private static String normalizeText(String raw, int maxLen, String message) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) throw TodayPlanPlanner.invalid(message);
        return trimmed;
    }

    private long lockUser() {
        return users.findActiveByIdForNoKeyUpdate(activeUser())
                .orElseThrow(() -> new BusinessDataException(FORBIDDEN))
                .id();
    }

    private long activeUser() {
        var user = identity.currentUser();
        if (user == null || user.status() != UserStatus.ACTIVE) throw new BusinessDataException(FORBIDDEN);
        return user.id();
    }

    private static ZoneId zone(String value) {
        if (value == null || value.length() > 80 || !ZoneId.getAvailableZoneIds().contains(value)) {
            throw TodayPlanPlanner.invalid("请提供有效的 IANA 时区。");
        }
        return ZoneId.of(value);
    }

    private String sha256(Object value) {
        try {
            byte[] encoded = json.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Unable to fingerprint today plan", failure);
        }
    }

    private record Snapshot(
            long userId,
            LocalDate date,
            DayRecord day,
            List<TaskOption> tasks,
            FocusSession activeSession,
            String basis
    ) { }

    private InFlightKey reserveInFlight(long userId, UUID requestId, String digest) {
        if (requestId == null || digest == null) return null;
        var key = new InFlightKey(userId, requestId);
        if (inFlightRequests.putIfAbsent(key, digest) != null) {
            throw new BusinessDataException(CONFLICT);
        }
        return key;
    }

    private void releaseInFlight(InFlightKey key, String digest) {
        if (key != null && digest != null) {
            inFlightRequests.remove(key, digest);
        }
    }

    private static List<Ref> collectPreservedCompleted(DayRecord day, List<TaskOption> tasks) {
        var preserved = new LinkedHashSet<>(TodayPlanPlanner.collectCompletedRefs(day.confirmed(), tasks));
        preserved.addAll(TodayPlanPlanner.collectCompletedRefs(day.draft(), tasks));
        return List.copyOf(preserved);
    }

    private record InFlightKey(long userId, UUID requestId) { }

    private record PreparedGeneration(View replayedView, String modelInput, UUID requestId, InFlightKey inFlightKey) { }
}
