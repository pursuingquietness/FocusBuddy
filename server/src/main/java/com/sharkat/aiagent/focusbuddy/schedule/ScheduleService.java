package com.sharkat.aiagent.focusbuddy.schedule;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sharkat.aiagent.focusbuddy.agent.QwenScheduleModel;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog;
import com.sharkat.aiagent.focusbuddy.agent.ModelCallLog.ProviderOutcome;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.ErrorCode;
import com.sharkat.aiagent.focusbuddy.dto.TaskSuggestionJobResponse.Status;
import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import com.sharkat.aiagent.focusbuddy.model.FocusSession;
import com.sharkat.aiagent.focusbuddy.model.NotStartedFeedbackEvidence;
import com.sharkat.aiagent.focusbuddy.model.UserStatus;
import com.sharkat.aiagent.focusbuddy.repository.*;
import com.sharkat.aiagent.focusbuddy.service.BusinessDataException;
import com.sharkat.aiagent.focusbuddy.service.AiJobConfiguration;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.NotClaimed;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Registration;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Request;
import com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.Start;
import com.sharkat.aiagent.focusbuddy.service.AiJobUsageService;
import com.sharkat.aiagent.focusbuddy.service.TaskHistoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.sharkat.aiagent.focusbuddy.schedule.ScheduleData.*;
import static com.sharkat.aiagent.focusbuddy.schedule.SchedulePlanner.*;
import static com.sharkat.aiagent.focusbuddy.service.BusinessDataException.Reason.*;
import static com.sharkat.aiagent.focusbuddy.repository.AiJobRepository.Operation.SCHEDULE_GENERATE;
import static com.sharkat.aiagent.focusbuddy.service.AiJobCoordinator.sha256;

@Service
@Profile("focusbuddy | (focusbuddy-dev & !prod)")
public class ScheduleService {
    private static final Logger LOG = LoggerFactory.getLogger(ScheduleService.class);
    private static final String UNAVAILABLE = "unavailable";
    private final CurrentUserProvider identity;
    private final AppUserRepository users;
    private final TaskRepository tasks;
    private final FocusSessionRepository sessions;
    private final UserPreferenceRepository preferences;
    private final ScheduleRepository schedules;
    private final TaskHistoryService history;
    private final QwenScheduleModel model;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate jobTx;
    private final ScheduleJobConfiguration.Settings jobSettings;
    private final AiJobRepository jobs;
    private final AiJobCoordinator coordinator;
    private final AiJobUsageService usage;
    private final Map<String, ConcurrentGeneration> inFlight = new ConcurrentHashMap<>();

    public ScheduleService(CurrentUserProvider identity, AppUserRepository users, TaskRepository tasks,
                           FocusSessionRepository sessions, UserPreferenceRepository preferences,
                           ScheduleRepository schedules, TaskHistoryService history, QwenScheduleModel model,
                           ObjectMapper json, Clock clock,
                           PlatformTransactionManager transactions, ObjectProvider<ScheduleJobConfiguration.Settings> jobSettings,
                           ObjectProvider<AiJobRepository> jobs, ObjectProvider<AiJobCoordinator> coordinator,
                           ObjectProvider<AiJobUsageService> usage) {
        this.identity = identity;
        this.users = users;
        this.tasks = tasks;
        this.sessions = sessions;
        this.preferences = preferences;
        this.schedules = schedules;
        this.history = history;
        this.model = model;
        this.json = json;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.jobTx = AiJobConfiguration.transactions(transactions);
        this.jobSettings = jobSettings.getIfAvailable();
        this.jobs = jobs.getIfAvailable();
        this.coordinator = coordinator.getIfAvailable();
        this.usage = usage.getIfAvailable();
    }

    public View get(LocalDate date, String zone) {
        return tx.execute(status -> view(snapshot(lockUser(), date, zone)));
    }

    public boolean jobsEnabled() {
        return jobSettings != null;
    }

    public ScheduleGenerationJob.Submission submitGeneration(LocalDate date, Change change, UUID requestId, boolean forceNew) {
        if (!jobsEnabled() || change.action() != Action.GENERATE || change.version() == null) {
            throw invalid("缺少日程生成操作或版本。");
        }
        Long feedback = feedbackId(change);
        var rawSelected = parseSelectedTaskIds(change, feedback);
        long userId = activeUser();
        var requestParts = Arrays.asList("schedule-request:v2", date, change.zone(),
                change.version(), change.basis(), feedback, Boolean.TRUE.equals(change.ai()), forceNew,
                change.windows(), change.blocks());
        byte[] requestDigest = sha256(scopedFingerprint(requestParts, rawSelected));
        UUID hint = requestId == null ? null : coordinator.findHint(userId, requestId, null, false);
        StartPlan start;
        try {
            start = jobTx.execute(status -> prepareSubmission(userId, date, change, requestId, feedback,
                    rawSelected, forceNew, requestDigest, hint));
        } catch (AiJobCoordinator.RequestKeyUnavailable unavailable) {
            throw new BusinessDataException(NOT_FOUND);
        }
        if (start == null) {
            // Eligibility checks already ran. The fallback must not enter the legacy paid path.
            var rules = new Change(change.action(), change.version(), change.basis(), change.zone(), change.windows(),
                    change.blocks(), false, change.feedbackEventId(), change.selectedTaskIds());
            return new ScheduleGenerationJob.Submission(null, change(date, rules));
        }
        var registration = start.registration();
        if (registration.start() != Start.REPLAY) executeSchedule(date, change, start);
        return new ScheduleGenerationJob.Submission(readGeneration(userId, requestId), null);
    }

    public ScheduleGenerationJob findGeneration(UUID requestId) {
        if (!jobsEnabled()) throw new BusinessDataException(NOT_FOUND);
        return readGeneration(activeUser(), requestId);
    }

    private StartPlan prepareSubmission(long userId, LocalDate date, Change change, UUID requestId, Long feedback,
                                        List<Long> rawSelected, boolean forceNew, byte[] requestDigest, UUID hint) {
        if (users.findActiveByIdForNoKeyUpdate(userId).isEmpty()) throw new BusinessDataException(FORBIDDEN);
        var existing = requestId == null ? null : jobs.find(userId, requestId).orElse(null);
        if (existing != null) {
            if (existing.operation() != SCHEDULE_GENERATE || !MessageDigest.isEqual(requestDigest, existing.digest())) {
                throw new BusinessDataException(CONFLICT);
            }
            var old = existing.execution();
            if (!old.canTakeOver() || !jobModelAvailable(change)) {
                return new StartPlan(new Registration(old.id(), old.generation(), Start.REPLAY), null, null, null);
            }
        } else if (requestId != null && jobs.foreignScheduleKey(userId, requestId)) {
            throw new BusinessDataException(NOT_FOUND);
        }
        var current = checked(userId, date, change);
        var evidence = feedback == null ? null : history.findNotStartedFeedbackEvidence(feedback)
                .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
        var selectedIds = resolveSelectedTaskIds(current, rawSelected);
        var candidate = generation(current, evidence, selectedIds);
        if (!jobModelAvailable(change) || !"ELIGIBLE".equals(modelEligibility(change, candidate))) {
            return replay(existing);
        }
        if (requestId == null) throw invalid("日程 AI 作业需要请求键。");

        var effective = effectiveInput(candidate, evidence, selectedIds);
        if (effective.windows().isEmpty()) return replay(existing);
        var input = modelInput(effective);
        String basis = executionBasis(current, candidate, evidence, selectedIds);
        var provider = model.inputConfiguration(json).add(jobSettings.endpoint()).add(jobSettings.workspace());
        byte[] inputDigest = sha256(fingerprint(List.of("schedule-input:v1", userId, date, change.version(), basis, input, provider)));
        var request = new Request(userId, requestId, SCHEDULE_GENERATE, requestDigest, inputDigest, forceNew, date, feedback);
        var registration = existing == null ? coordinator.register(request, hint)
                : coordinator.resumeIfSafe(userId, existing.execution(), inputDigest);
        return new StartPlan(registration, request, basis, input);
    }

    private boolean jobModelAvailable(Change change) {
        return Boolean.TRUE.equals(change.ai()) && jobSettings.fixtureProvider() && model.available();
    }

    private static StartPlan replay(AiJobRepository.Job job) {
        if (job == null) return null;
        var execution = job.execution();
        return new StartPlan(new Registration(execution.id(), execution.generation(), Start.REPLAY), null, null, null);
    }

    private Generation effectiveInput(Generation plan, NotStartedFeedbackEvidence feedback, List<Long> selectedIds) {
        var snapshot = plan.current();
        var earliest = snapshot.earliest();
        var minute = earliest.truncatedTo(ChronoUnit.MINUTES);
        var lower = earliest.equals(minute) ? minute : minute.plusSeconds(60);
        var windows = snapshot.day().windows();
        var firstUsable = windows.stream().filter(slot -> slot.endsAt().isAfter(lower)).findFirst();
        if (firstUsable.isEmpty()) return new Generation(snapshot, plan.order(), List.of(), plan.fixed(), plan.fallback());
        var modelEarliest = firstUsable.get().startsAt().isAfter(lower) ? firstUsable.get().startsAt() : lower;
        var adjusted = new Snapshot(snapshot.userId(), snapshot.date(), snapshot.day(), snapshot.choices(), snapshot.catalog(),
                snapshot.order(), snapshot.confirmed(), snapshot.locked(), snapshot.carryovers(), snapshot.basis(),
                modelEarliest, snapshot.feedback());
        return generation(adjusted, feedback, selectedIds);
    }

    private String executionBasis(Snapshot current, Generation candidate, NotStartedFeedbackEvidence evidence,
                                  List<Long> selectedIds) {
        return scopedFingerprint(Arrays.asList(current.basis(), current.day().draft(), current.confirmed(), current.locked(),
                current.carryovers(), candidate.fixed(), candidate.order(), candidate.fallback().feedbackTarget(), evidence), selectedIds);
    }

    private String scopedFingerprint(List<?> parts, List<Long> selectedIds) {
        if (selectedIds == null) return fingerprint(parts);
        var scoped = new ArrayList<Object>(parts);
        scoped.add("selectedTaskIds");
        scoped.add(selectedIds);
        return fingerprint(scoped);
    }

    private void executeSchedule(LocalDate date, Change change, StartPlan plan) {
        var request = plan.request();
        var registration = plan.registration();
        long userId = request.userId();
        UUID jobId = registration.jobId();
        long generation = registration.generation();
        if (!coordinator.admit(request, registration)) return;
        var attempt = coordinator.attempt(request, registration);
        ModelCallLog.CallSummary callUsage = null;
        try {
            var modelResult = model.generate(plan.modelInput(), jobId.toString(),
                    () -> coordinator.prepare(userId, registration, attempt));
            callUsage = modelResult.usage();
            if (modelResult.status() == QwenScheduleModel.Status.MODEL_BUSY) {
                if (registration.start() == Start.NEW) coordinator.reject(userId, jobId, ErrorCode.MODEL_BUSY);
                else jobTx.executeWithoutResult(status -> jobs.rejectScheduleTakeover(userId, jobId, generation));
                return;
            }
            // This transaction records the provider fact even if the business validation or write subsequently rolls back.
            jobTx.executeWithoutResult(status -> jobs.recordScheduleOutcome(userId, jobId, generation, modelResult.providerOutcome()));
            try {
                jobTx.executeWithoutResult(status -> finalizeSchedule(date, change, plan, modelResult));
            } catch (BusinessDataException | IllegalArgumentException invalidated) {
                jobTx.executeWithoutResult(status -> jobs.fail(userId, jobId, generation, ErrorCode.SCHEDULE_CONFLICT));
            }
        } catch (NotClaimed lostExecution) {
            // Lost ownership cannot authorize a draft write.
        } catch (DataAccessException | TransactionException failure) {
            var stored = jobs.find(userId, request.requestId());
            if (stored.isEmpty() || stored.get().execution().status() != Status.SUCCEEDED) throw failure;
        } finally {
            if (callUsage != null && usage != null) {
                usage.observeSafely(userId, jobId, SCHEDULE_GENERATE, callUsage);
            }
            var stored = jobs.find(userId, request.requestId());
            if (stored.isPresent() && stored.get().execution().status() != Status.RUNNING
                    && stored.get().execution().status() != Status.PENDING) coordinator.release(attempt);
        }
    }

    private void finalizeSchedule(LocalDate date, Change change, StartPlan plan, QwenScheduleModel.Result modelResult) {
        long userId = plan.request().userId();
        if (users.findActiveByIdForNoKeyUpdate(userId).isEmpty()) throw new BusinessDataException(FORBIDDEN);
        var current = checked(userId, date, change);
        var feedbackId = plan.request().feedbackEventId();
        var evidence = feedbackId == null ? null : history.findNotStartedFeedbackEvidence(feedbackId)
                .orElseThrow(() -> new BusinessDataException(CONFLICT));
        var selectedIds = resolveSelectedTaskIds(current, parseSelectedTaskIds(change, feedbackId));
        var latest = generation(current, evidence, selectedIds);
        if (!plan.basis().equals(executionBasis(current, latest, evidence, selectedIds))) throw new BusinessDataException(CONFLICT);
        var trace = new GenerationTrace();
        var draft = parseModel(modelResult.output(), latest, trace);
        long version = current.day().version() + 1;
        String fallback = draft.source() == Source.QWEN ? null
                : modelResult.status() == QwenScheduleModel.Status.RESPONSE_RECEIVED ? trace.validation : modelResult.status().name();
        var result = new ScheduleGenerationJob.Result(date, current.day().zone(), version, draft, fallback);
        var old = current.day();
        save(current, new Day(version, old.zone(), old.windows(), draft, old.confirmedBasis(), null));
        var execution = plan.registration();
        if (!jobs.succeedSchedule(userId, execution.jobId(), execution.generation(), encodeJob(result), version, draft.source().name())) {
            throw new NotClaimed();
        }
    }

    private ScheduleGenerationJob readGeneration(long userId, UUID requestId) {
        var job = coordinator.current(userId, requestId, SCHEDULE_GENERATE)
                .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
        if (job.expired()) throw new ScheduleGenerationJob.Unavailable(ScheduleGenerationJob.Unavailable.Reason.EXPIRED);
        var result = decodeJob(job.resultJson());
        if (result != null && !jobTx.execute(status -> {
            if (users.findActiveByIdForShare(userId).isEmpty()) throw new BusinessDataException(FORBIDDEN);
            return draftVisible(userId, result.draft());
        })) throw new ScheduleGenerationJob.Unavailable(ScheduleGenerationJob.Unavailable.Reason.RESULT_UNAVAILABLE);
        return new ScheduleGenerationJob(requestId, job.execution().id(), job.execution().status(), result, job.error());
    }

    private boolean draftVisible(long userId, Draft draft) {
        if (draft.selectedTaskIds() != null && !draft.selectedTaskIds().stream()
                .allMatch(taskId -> tasks.findById(userId, taskId).isPresent())) return false;
        if (draft.feedback() != null && history.findNotStartedFeedbackEvidence(draft.feedback().eventId())
                .filter(draft.feedback()::equals).isEmpty()) return false;
        return Stream.concat(draft.blocks().stream().map(Block::ref), Stream.of(draft.feedbackTarget()))
                .filter(Objects::nonNull).distinct().allMatch(ref -> ref.stepId() == null
                        ? tasks.findById(userId, ref.taskId()).isPresent()
                        : tasks.findStep(userId, ref.taskId(), ref.stepId()).isPresent());
    }

    private String encodeJob(ScheduleGenerationJob.Result result) {
        try {
            return json.writeValueAsString(result);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode schedule job result");
        }
    }

    private ScheduleGenerationJob.Result decodeJob(String result) {
        if (result == null) return null;
        try {
            return json.readValue(result, ScheduleGenerationJob.Result.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot decode schedule job result");
        }
    }

    private record StartPlan(Registration registration, Request request, String basis, String modelInput) {}

    public View change(LocalDate date, Change change) {
        if (change == null || change.action() == null || change.version() == null) throw invalid("缺少日程操作或版本。");
        var feedbackId = feedbackId(change);
        if (change.action() == Action.GENERATE) return generate(date, change, feedbackId);
        parseSelectedTaskIds(change, feedbackId);
        return tx.execute(status -> {
            var current = checked(lockUser(), date, change);
            var old = current.day();
            var feedback = draftFeedback(old);
            if (change.action() == Action.EDIT || change.action() == Action.CONFIRM) requireFreshFeedbackDraft(current);
            long version = old.version() + 1;
            Day next = switch (change.action()) {
                case WINDOWS -> new Day(version, old.zone(), windows(date, zone(old.zone()), change.windows()),
                        old.draft(), old.confirmedBasis(), null);
                case EDIT -> {
                    var selectedScope = feedback != null || old.draft() == null ? null : old.draft().selectedTaskIds();
                    yield new Day(version, old.zone(), old.windows(),
                            new Draft(requestBasis(current), Source.MANUAL, editedBlocks(current, change.blocks()), feedback,
                                    feedback == null ? null : old.draft().feedbackTarget(), selectedScope),
                            old.confirmedBasis(), null);
                }
                case CONFIRM -> {
                    var confirmed = editedBlocks(current, change.blocks());
                    save(current, new Day(version, old.zone(), old.windows(), null, current.basis(), null));
                    schedules.saveBlocks(current.userId(), date, current.confirmed(), confirmed);
                    yield null; // Save the day before inserting blocks with a foreign key to it.
                }
                case DISCARD -> new Day(version, old.zone(), old.windows(), null, old.confirmedBasis(), current.basis());
                case REJECT_UPDATE -> new Day(version, old.zone(), old.windows(), feedback == null ? old.draft() : null,
                        old.confirmedBasis(), current.basis());
                case GENERATE -> throw new IllegalStateException("Generation must run outside a transaction");
            };
            if (next != null) save(current, next);
            return view(snapshot(current.userId(), date, old.zone()));
        });
    }

    public View estimate(LocalDate date, String zone, Estimate edit) {
        if (edit == null || edit.ref() == null || edit.ref().taskId() <= 0
                || (edit.ref().stepId() != null && edit.ref().stepId() <= 0)
                || (edit.minutes() != null && (edit.minutes() < 1 || edit.minutes() > 720))) {
            throw invalid("预计时长须为 1–720 分钟，或清空使用默认估时。");
        }
        return tx.execute(status -> {
            long userId = lockUser();
            if (!tasks.setScheduleEstimate(userId, edit.ref().taskId(), edit.ref().stepId(),
                    edit.minutes(), edit.previousMinutes())) throw new BusinessDataException(CONFLICT);
            return view(snapshot(userId, date, zone));
        });
    }

    private static Long feedbackId(Change change) {
        var id = change.feedbackEventId();
        if (id == null || id.isNull()) return null;
        if (change.action() != Action.GENERATE || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            throw invalid("反馈事件编号须为正整数，且仅用于生成日程草稿。");
        }
        return id.longValue();
    }

    private static List<Long> parseSelectedTaskIds(Change change, Long feedbackId) {
        var node = change.selectedTaskIds();
        if (node == null || node.isNull()) return null;
        if (change.action() != Action.GENERATE) throw invalid("任务选择范围仅用于常规生成日程。");
        if (feedbackId != null) throw invalid("按反馈补排不支持指定多任务选择范围。");
        if (!node.isArray() || node.isEmpty()) throw invalid("请至少选择一项可安排任务。");
        var ids = new TreeSet<Long>();
        for (var el : node) {
            if (!el.isIntegralNumber() || !el.canConvertToLong() || el.longValue() <= 0) {
                throw invalid("所选任务编号无效。");
            }
            ids.add(el.longValue());
        }
        return List.copyOf(ids);
    }

    private static List<Long> resolveSelectedTaskIds(Snapshot current, List<Long> rawSelectedIds) {
        if (rawSelectedIds == null) return null;
        var remaining = new HashSet<>(rawSelectedIds);
        var eligible = new HashSet<Long>();
        for (var item : current.order()) {
            if (item.eligible()) eligible.add(item.ref().taskId());
        }
        var selected = new ArrayList<Long>();
        for (var choice : current.choices()) {
            long id = choice.task().ref().taskId();
            if (choice.task().eligible() && eligible.contains(id) && remaining.remove(id)) selected.add(id);
        }
        if (!remaining.isEmpty()) throw invalid("所选任务不存在、无权访问或当前不可安排。");
        return List.copyOf(selected);
    }

    private static List<Item> scopedOrder(Snapshot current, List<Long> selectedTaskIds) {
        if (selectedTaskIds == null) return current.order();
        var selected = new HashSet<>(selectedTaskIds);
        return current.order().stream().filter(item -> selected.contains(item.ref().taskId())).toList();
    }

    private View generate(LocalDate date, Change change, Long feedbackId) {
        var trace = new GenerationTrace();
        try {
            return generate(date, change, feedbackId, trace);
        } catch (BusinessDataException failure) {
            trace.businessError = failure.reason().name();
            throw failure;
        } catch (RuntimeException failure) {
            trace.businessError = failure.getClass().getSimpleName();
            throw failure;
        } finally {
            int calls = trace.concurrent == null ? 0 : trace.concurrent.started.get();
            boolean conflictAfterModel = trace.modelStarted && "CONFLICT".equals(trace.businessError);
            boolean versionConflictAfterModel = conflictAfterModel
                    && Set.of("VERSION_RECHECK", "DRAFT_SAVE").contains(trace.phase);
            LOG.info("event=focusbuddy_schedule_generation entryPoint=schedule_generate requestId={} generationKey={} "
                            + "status={} phase={} modelStatus={} validation={} elapsedMs={} modelCallStarted={} "
                            + "sameGenerationModelCalls={} conflictAfterModel={} versionConflictAfterModel={} "
                            + "duplicateModelCallBeforeConflict={} businessError={} scheduleKind={}",
                    trace.requestId, trace.generationKey, trace.outcome, trace.phase, trace.modelStatus, trace.validation,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - trace.start), trace.modelStarted, calls,
                    conflictAfterModel, versionConflictAfterModel, versionConflictAfterModel && calls > 1, trace.businessError,
                    feedbackId == null ? "STANDARD" : "FEEDBACK");
            if (trace.concurrent != null) {
                inFlight.computeIfPresent(trace.generationKey, (key, group) -> --group.requests == 0 ? null : group);
            }
        }
    }

    private View generate(LocalDate date, Change change, Long feedbackId, GenerationTrace trace) {
        var rawSelected = parseSelectedTaskIds(change, feedbackId);
        var initial = tx.execute(status -> {
            var current = checked(lockUser(), date, change);
            var feedback = feedbackId == null ? null : history.findNotStartedFeedbackEvidence(feedbackId)
                    .orElseThrow(() -> new BusinessDataException(NOT_FOUND));
            var selectedIds = resolveSelectedTaskIds(current, rawSelected);
            var plan = generation(current, feedback, selectedIds);
            trace.modelStatus = modelEligibility(change, plan);
            if ("ELIGIBLE".equals(trace.modelStatus)) {
                // Requests that pass the same optimistic version check share a group until they finish.
                trace.generationKey = scopedFingerprint(List.of(change.version(), change.basis()), selectedIds);
                trace.concurrent = inFlight.compute(trace.generationKey, (key, group) -> {
                    var active = group == null ? new ConcurrentGeneration() : group;
                    active.requests++;
                    return active;
                });
            }
            return plan;
        });
        String output = null;
        if (trace.concurrent != null) {
            trace.phase = "MODEL_INPUT";
            String input = modelInput(initial);
            trace.phase = "MODEL_REQUEST";
            var result = model.generate(input, trace.requestId);
            trace.modelStatus = result.status().name();
            trace.modelStarted = result.started();
            if (trace.modelStarted) trace.concurrent.started.incrementAndGet();
            output = result.output();
        }
        String proposal = output;
        trace.phase = "VERSION_RECHECK";
        var view = tx.execute(status -> {
            var current = checked(lockUser(), date, change);
            trace.phase = "FEEDBACK_RECHECK";
            var feedback = feedbackId == null ? null : history.findNotStartedFeedbackEvidence(feedbackId)
                    .filter(initial.fallback().feedback()::equals).orElseThrow(() -> new BusinessDataException(CONFLICT));
            if (feedback != null && !initial.fallback().basis().equals(feedbackBasis(current, feedback))) {
                throw new BusinessDataException(CONFLICT);
            }
            trace.phase = "MODEL_VALIDATION";
            var selectedIds = resolveSelectedTaskIds(current, rawSelected);
            Draft draft = parseModel(proposal, generation(current, feedback, selectedIds), trace);
            trace.phase = "DRAFT_SAVE";
            var old = current.day();
            save(current, new Day(old.version() + 1, old.zone(), old.windows(), draft, old.confirmedBasis(), null));
            return view(snapshot(current.userId(), date, old.zone()));
        });
        trace.phase = "COMPLETE";
        trace.outcome = switch (trace.modelStatus) {
            case "AI_NOT_REQUESTED", "NO_WINDOWS", "NO_ITEMS", "ITEM_LIMIT", "AI_DISABLED", "API_KEY_MISSING" -> "MODEL_SKIPPED";
            default -> "ACCEPTED".equals(trace.validation) ? "QWEN_DRAFT" : "RULES_FALLBACK";
        };
        return view;
    }

    private static String modelEligibility(Change change, Generation plan) {
        if (!Boolean.TRUE.equals(change.ai())) return "AI_NOT_REQUESTED";
        if (plan.windows().isEmpty()) return "NO_WINDOWS";
        if (plan.order().isEmpty()) return "NO_ITEMS";
        if (plan.order().size() > 40) return "ITEM_LIMIT";
        return "ELIGIBLE";
    }

    private Generation generation(Snapshot current, NotStartedFeedbackEvidence feedback, List<Long> selectedIds) {
        if (feedback == null) {
            var fixed = fixed(current, current.day().draft());
            return new Generation(current, scopedOrder(current, selectedIds), current.day().windows(), fixed,
                    rules(current, fixed, selectedIds));
        }

        requireFreshFeedbackDraft(current);
        var draft = current.day().draft();
        var baseline = draft == null ? current.confirmed() : draftBaseline(draft);
        return feedbackGeneration(current, feedback, baseline);
    }

    private Generation feedbackGeneration(Snapshot current, NotStartedFeedbackEvidence feedback, List<Block> baseline) {
        var fixed = validateBlocks(current, Stream.concat(current.locked().stream(), baseline.stream()).distinct().toList());
        var occupied = Stream.concat(fixed.stream(), current.carryovers().stream()).toList();
        var scheduled = Stream.concat(occupied.stream(), current.confirmed().stream()
                .filter(block -> issue(block, current) == null)).toList();
        var choice = current.choices().stream().filter(task -> task.task().ref().taskId() == feedback.taskId())
                .findFirst().orElseThrow(() -> new BusinessDataException(CONFLICT));
        var pending = choice.steps().isEmpty() ? List.of(choice.task()) : choice.steps().stream().filter(Item::eligible).toList();
        var candidates = pending.stream().filter(item -> scheduled.stream().noneMatch(block -> duplicates(block.ref(), item.ref()))).toList();
        if (pending.isEmpty()) throw invalid("关联任务没有待执行的微步骤。");
        if (candidates.isEmpty()) throw invalid("关联任务的待执行事项已有日程安排。");

        // An explicitly linked step can lead only when its pending predecessors are already placed.
        var preferred = new Ref(feedback.taskId(), feedback.stepId());
        var target = candidates.stream().filter(item -> item.ref().equals(preferred))
                .filter(item -> pending.stream().takeWhile(prior -> !prior.equals(item))
                        .allMatch(prior -> occupied.stream().anyMatch(block -> duplicates(block.ref(), prior.ref()))))
                .findFirst().orElse(candidates.getFirst());
        if (current.day().windows().isEmpty()) throw invalid("尚未设置可用时段，无法补排。");
        if (fixed.size() == MAX_BLOCKS) throw invalid("日程时间块已达上限，无法补排。");
        var available = insertionWindows(current.order(), target, current.day().windows(), occupied, current.earliest());
        var blocks = place(List.of(target), available, occupied, current.earliest(), 1).stream()
                .filter(block -> !current.carryovers().contains(block)).toList();
        if (blocks.size() == fixed.size()) {
            throw invalid(explainFeedbackInsertionFailure(current.order(), target, current.day().windows(),
                    occupied, current.earliest()));
        }
        var fallback = new Draft(feedbackBasis(current, feedback), Source.RULES, validateBlocks(current, blocks), feedback, target.ref());
        return new Generation(current, List.of(target), available, fixed, fallback);
    }

    private static List<Block> draftBaseline(Draft draft) {
        var target = draft.feedbackTarget();
        return target == null ? draft.blocks() : draft.blocks().stream().filter(block -> !target.equals(block.ref())).toList();
    }

    private Snapshot checked(long userId, LocalDate date, Change change) {
        var current = snapshot(userId, date, change.zone());
        if (current.day().version() != change.version() || !Objects.equals(requestBasis(current), change.basis())) {
            throw new BusinessDataException(CONFLICT);
        }
        return current;
    }

    private void save(Snapshot current, Day day) {
        if (!schedules.saveDay(current.userId(), current.date(), day)) throw new BusinessDataException(CONFLICT);
    }

    private long lockUser() {
        // Existing task, step and timer writes lock this same account before changing their inputs.
        return users.findActiveByIdForNoKeyUpdate(activeUser())
                .orElseThrow(() -> new BusinessDataException(FORBIDDEN)).id();
    }

    private long activeUser() {
        var user = identity.currentUser();
        if (user == null || user.status() != UserStatus.ACTIVE) throw new BusinessDataException(FORBIDDEN);
        return user.id();
    }

    private Snapshot snapshot(long userId, LocalDate date, String requestedZone) {
        if (date == null || date.getYear() < 1900 || date.getYear() > 9998) throw invalid("日期超出支持范围。");
        var day = schedules.findDay(userId, date).orElseGet(() -> new Day(0, zone(requestedZone).getId(),
                List.of(), null, null, null));
        var zone = zone(day.zone());
        var confirmed = schedules.confirmed(userId, date);
        var from = date.atStartOfDay(zone).toInstant();
        var midnight = date.plusDays(1).atStartOfDay(zone).toInstant();
        var to = day.windows().stream().map(Slot::endsAt).filter(end -> end.isAfter(midnight))
                .max(Instant::compareTo).orElse(midnight);
        var carryovers = schedules.otherDays(userId, date, from, to);
        var historicalIds = Stream.of(confirmed, carryovers, day.draft() == null ? List.<Block>of() : day.draft().blocks())
                .flatMap(List::stream)
                .map(Block::ref).filter(Objects::nonNull).map(Ref::taskId).distinct().toList();
        var prefs = new HashMap<String, String>();
        preferences.findAllByUserId(userId).forEach(pref -> prefs.put(pref.prefKey(), pref.prefValue()));
        String taskMode = prefs.getOrDefault("task_order_mode", "deadline");
        String stepMode = prefs.getOrDefault("step_order_mode", "deadline");
        var choices = choices(tasks.scheduleInputs(userId, taskMode,
                !"desc".equals(prefs.get("task_deadline_order")), stepMode, historicalIds));
        var catalog = choices.stream().flatMap(choice -> Stream.concat(Stream.of(choice.task()), choice.steps().stream())).toList();
        var order = choices.stream().filter(choice -> choice.task().eligible()).flatMap(choice -> {
            var pending = choice.steps().stream().filter(Item::eligible).toList();
            return pending.isEmpty() ? Stream.of(choice.task()) : pending.stream();
        }).toList();
        var now = clock.instant();
        var active = sessions.findActive(userId).orElse(null);
        Instant due = active == null || active.dueAt() == null ? now : active.dueAt().toInstant();
        Instant earliest = due.isAfter(now) ? due : now;
        var completed = catalog.stream().filter(Item::completed).map(Item::ref).toList();
        var locked = confirmed.stream().filter(block -> !block.startsAt().isAfter(now)
                || completed.contains(block.ref()) || inSession(block, active, now)).toList();
        String basis = fingerprint(List.of(userId, date, day.zone(), day.windows(), taskMode, stepMode,
                choices.stream().filter(choice -> choice.task().eligible()).toList(), carryovers));
        var savedFeedback = draftFeedback(day);
        var feedback = savedFeedback == null ? null
                : history.findNotStartedFeedbackEvidence(savedFeedback.eventId()).orElse(null);
        return new Snapshot(userId, date, day, choices, catalog, order, confirmed, locked, carryovers, basis, earliest, feedback);
    }

    private static NotStartedFeedbackEvidence draftFeedback(Day day) {
        return day.draft() == null ? null : day.draft().feedback();
    }

    private String requestBasis(Snapshot current) {
        var savedFeedback = draftFeedback(current.day());
        if (savedFeedback == null) return current.basis();
        return current.feedback() == null
                ? fingerprint(List.of(current.basis(), "feedback-unavailable", savedFeedback.eventId()))
                : feedbackBasis(current, current.feedback());
    }

    private String feedbackBasis(Snapshot current, NotStartedFeedbackEvidence feedback) {
        return fingerprint(List.of(current.basis(), feedback, current.confirmed()));
    }

    private void requireFreshFeedbackDraft(Snapshot current) {
        if (draftFeedback(current.day()) != null && (current.feedback() == null || current.day().draft().feedbackTarget() == null
                || !current.day().draft().basis().equals(requestBasis(current)))) {
            throw new BusinessDataException(CONFLICT);
        }
    }

    private static List<TaskChoice> choices(List<TaskRepository.ScheduleInput> rows) {
        var groups = new LinkedHashMap<Long, List<TaskRepository.ScheduleInput>>();
        for (var row : rows) groups.computeIfAbsent(row.taskId(), id -> new ArrayList<>()).add(row);
        return groups.values().stream().map(group -> {
            var row = group.getFirst();
            boolean active = "TODO".equals(row.taskStatus()) || "IN_PROGRESS".equals(row.taskStatus());
            boolean completed = "COMPLETED".equals(row.taskStatus());
            var parent = new Item(new Ref(row.taskId(), null), row.title(),
                    row.taskEstimate() == null ? 25 : row.taskEstimate(), row.taskDeadline(), active, completed, row.taskEstimate());
            var pending = group.stream().filter(step -> "TODO".equals(step.stepStatus())).toList();
            var missing = pending.stream().filter(step -> step.stepEstimate() == null).count();
            int explicit = pending.stream().map(TaskRepository.ScheduleInput::stepEstimate).filter(Objects::nonNull)
                    .mapToInt(Integer::intValue).sum();
            int remaining = row.taskEstimate() == null ? 0 : Math.max(0, row.taskEstimate() - explicit);
            var steps = new ArrayList<Item>();
            for (var step : group) {
                if (step.stepId() == null) continue;
                boolean todo = "TODO".equals(step.stepStatus());
                int minutes = step.stepEstimate() == null ? 10 : step.stepEstimate();
                if (todo && step.stepEstimate() == null && row.taskEstimate() != null) {
                    minutes = Math.max(1, (int) ((remaining + missing - 1) / missing));
                    remaining = Math.max(0, remaining - minutes);
                    missing--;
                }
                steps.add(new Item(new Ref(row.taskId(), step.stepId()), step.description(), minutes,
                        earlier(row.taskDeadline(), step.stepDeadline()), active && todo, completed || !todo, step.stepEstimate()));
            }
            return new TaskChoice(parent, List.copyOf(steps));
        }).toList();
    }

    private static boolean inSession(Block block, FocusSession active, Instant now) {
        if (active == null || active.startAt() == null || !duplicates(block.ref(), new Ref(active.taskId(), active.stepId()))) return false;
        Instant until = active.dueAt() == null ? now : active.dueAt().toInstant();
        return overlaps(block.slot(), new Slot(active.startAt().toInstant(), until));
    }

    private static Instant earlier(Instant first, Instant second) {
        if (first == null) return second;
        return second == null || first.isBefore(second) ? first : second;
    }

    private static ZoneId zone(String value) {
        if (value == null || value.length() > 80 || !ZoneId.getAvailableZoneIds().contains(value)) {
            throw invalid("请提供有效的 IANA 时区。");
        }
        return ZoneId.of(value);
    }

    private View view(Snapshot current) {
        var day = current.day();
        Draft draft = day.draft();
        if (draft != null && jobsEnabled() && jobs.isScheduleJobVersion(current.userId(), current.date(), day.version())
                && !draftVisible(current.userId(), draft)) draft = null;
        Draft update = null;
        // A feedback draft must be explicitly regenerated or discarded when its inputs change.
        if (draftFeedback(day) == null && !current.basis().equals(day.dismissedBasis())) {
            if (draft != null && !current.basis().equals(draft.basis())) {
                var computed = rules(current, fixed(current, draft), draft.selectedTaskIds());
                if (draft.source() == Source.MANUAL) update = computed;
                else draft = computed;
            } else if (draft == null && day.confirmedBasis() != null && !day.confirmedBasis().equals(current.basis())) {
                update = rules(current, fixed(current, null), null);
            }
        }
        var proposed = update != null ? update.blocks() : draft != null ? draft.blocks() : current.confirmed();
        var placed = Stream.concat(proposed.stream(), current.carryovers().stream()).toList();
        var activeScope = update != null ? update.selectedTaskIds() : draft != null ? draft.selectedTaskIds() : null;
        var unplanned = scopedOrder(current, activeScope).stream()
                .filter(item -> placed.stream().noneMatch(block -> duplicates(item.ref(), block.ref())))
                .map(item -> new Unplanned(item.ref(), reason(item, current))).toList();
        var conflicts = Stream.concat(current.confirmed().stream(), draft == null ? Stream.empty() : draft.blocks().stream())
                .distinct().filter(block -> !current.locked().contains(block))
                .map(block -> new Unplanned(block.ref(), issue(block, current))).filter(item -> item.reason() != null).toList();
        return new View(current.date(), day.version(), day.zone(), day.windows(), current.choices(), current.confirmed(),
                current.locked(), current.carryovers(), draft, update, unplanned, conflicts, requestBasis(current));
    }

    private static String reason(Item item, Snapshot current) {
        if (current.day().windows().isEmpty()) return "NO_WINDOW";
        if (item.deadline() != null && current.day().windows().stream().noneMatch(window -> {
            Instant start = window.startsAt().isAfter(current.earliest()) ? window.startsAt() : current.earliest();
            return !start.plusSeconds(item.minutes() * 60L).isAfter(earlier(item.deadline(), window.endsAt()));
        })) return "DEADLINE_OR_TIME";
        return "NO_TIME_OR_ORDER";
    }

    private static String issue(Block block, Snapshot current) {
        if (block.startsAt().isBefore(current.earliest())) return "ELAPSED_OR_FOCUS";
        if (current.carryovers().stream().anyMatch(other -> overlaps(other.slot(), block.slot()))) return "OVERLAP";
        if (current.carryovers().stream().anyMatch(other -> duplicates(other.ref(), block.ref()))) return "DUPLICATE";
        if (current.day().windows().stream().noneMatch(w -> !block.startsAt().isBefore(w.startsAt())
                && !block.endsAt().isAfter(w.endsAt()))) return "OUTSIDE_WINDOWS";
        if (block.ref() == null) return null;
        for (var item : current.catalog()) {
            if (!item.ref().equals(block.ref()) || !item.eligible()) continue;
            return item.deadline() != null && block.endsAt().isAfter(item.deadline()) ? "DEADLINE" : null;
        }
        return "INELIGIBLE";
    }

    private static List<Block> fixed(Snapshot current, Draft draft) {
        var fixed = new ArrayList<>(current.locked());
        var candidates = draft != null && draft.source() == Source.MANUAL ? draft.blocks() : current.confirmed();
        for (var block : candidates) {
            if (fixed.size() == MAX_BLOCKS) break;
            if (block.manual() && !fixed.contains(block) && issue(block, current) == null && fixed.stream().noneMatch(existing ->
                    overlaps(existing.slot(), block.slot()) || duplicates(existing.ref(), block.ref()))) fixed.add(block);
        }
        return fixed;
    }

    private static Draft rules(Snapshot current, List<Block> fixed, List<Long> selectedTaskIds) {
        var occupied = Stream.concat(fixed.stream(), current.carryovers().stream()).toList();
        var blocks = place(scopedOrder(current, selectedTaskIds), current.day().windows(), occupied, current.earliest(),
                MAX_BLOCKS - fixed.size()).stream().filter(block -> !current.carryovers().contains(block)).toList();
        return new Draft(current.basis(), Source.RULES, blocks, null, null, selectedTaskIds);
    }

    private static List<Block> validateBlocks(Snapshot current, List<Block> blocks) {
        var validated = validate(blocks, current.catalog(), current.day().windows(), current.locked(), current.earliest());
        if (!validated.containsAll(current.locked())) throw invalid("已经开始或完成的日程不能移动或删除。");
        for (var block : validated) {
            if (current.locked().contains(block)) continue;
            for (var other : current.carryovers()) {
                if (overlaps(other.slot(), block.slot())) throw invalid("时间块与其他日期的已确认日程重叠。");
                if (duplicates(other.ref(), block.ref())) throw invalid("该任务或微步骤已在跨日日程中安排。");
            }
        }
        return validated;
    }

    private List<Block> editedBlocks(Snapshot current, List<Block> blocks) {
        if (blocks == null) throw invalid("缺少时间块列表。");
        var view = view(current);
        var known = new HashSet<>(current.confirmed());
        if (view.draft() != null) known.addAll(view.draft().blocks());
        if (view.update() != null) known.addAll(view.update().blocks());
        var edited = blocks.stream().map(block -> block == null || known.contains(block) ? block
                : new Block(block.ref(), block.startsAt(), block.endsAt(), true)).toList();
        var validated = validateBlocks(current, edited);
        if (draftFeedback(current.day()) != null) validateFeedbackEdit(current, validated);
        return validated;
    }

    private void validateFeedbackEdit(Snapshot current, List<Block> blocks) {
        var draft = current.day().draft();
        var plan = feedbackGeneration(current, current.feedback(), draftBaseline(draft));
        if (!draft.feedbackTarget().equals(plan.fallback().feedbackTarget())) throw new BusinessDataException(CONFLICT);
        if (blocks.size() != plan.fixed().size() + 1 || !blocks.containsAll(plan.fixed())
                || blocks.stream().filter(block -> !plan.fixed().contains(block)).noneMatch(block -> validFeedbackPlacement(block, plan))) {
            throw invalid("补排草稿只允许在符合顺序和预计时长的空档内移动本次补排的时间块。");
        }
    }

    private static boolean validFeedbackPlacement(Block block, Generation plan) {
        var target = plan.order().getFirst();
        return target.ref().equals(block.ref()) && block.endsAt().equals(block.startsAt().plusSeconds(target.minutes() * 60L))
                && plan.windows().stream().anyMatch(window -> !block.startsAt().isBefore(window.startsAt())
                        && !block.endsAt().isAfter(window.endsAt()));
    }

    private String modelInput(Generation generation) {
        var current = generation.current();
        try {
            return json.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(Map.of("zone", current.day().zone(), "windows", generation.windows(),
                            "order", generation.order(), "fixed", Stream.concat(generation.fixed().stream(), current.carryovers().stream()).toList(),
                            "existing", current.confirmed(), "earliest", current.earliest()));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unable to prepare schedule model input", failure);
        }
    }

    private Draft parseModel(String output, Generation generation, GenerationTrace trace) {
        var current = generation.current();
        var fixed = generation.fixed();
        var fallback = generation.fallback();
        if (output == null) return fallback;
        if (output.length() > 32_768) {
            trace.validation = "OUTPUT_LIMIT";
            return fallback;
        }
        trace.validation = "JSON_PARSE_FAILED";
        try {
            JsonNode root = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(output);
            trace.validation = "FIELD_VALIDATION_FAILED";
            if (root == null || !root.isObject() || root.size() != 1 || !root.path("blocks").isArray()) return fallback;
            trace.validation = "SCHEDULE_CONSTRAINT_REJECTED";
            if (root.path("blocks").size() > MAX_BLOCKS - fixed.size()) return fallback;
            if (fallback.feedback() != null && root.path("blocks").size() != 1) return fallback;
            var blocks = new ArrayList<>(fixed);
            int previous = -1;
            for (var node : root.path("blocks")) {
                trace.validation = "FIELD_VALIDATION_FAILED";
                if (!node.isObject() || node.size() != 4 || !node.has("taskId") || !node.has("stepId")
                        || !node.path("startsAt").isTextual() || !node.path("endsAt").isTextual()) return fallback;
                Long task = modelId(node.get("taskId"));
                Long step = modelId(node.get("stepId"));
                if (task == null && step != null) return fallback;
                Ref ref = task == null ? null : new Ref(task, step);
                var block = new Block(ref, Instant.parse(node.get("startsAt").asText()),
                        Instant.parse(node.get("endsAt").asText()), false);
                trace.validation = "SCHEDULE_CONSTRAINT_REJECTED";
                if (fallback.feedback() != null && !validFeedbackPlacement(block, generation)) return fallback;
                if (ref != null) {
                    int index = indexOf(generation.order(), ref);
                    if (index <= previous || !block.endsAt().equals(block.startsAt()
                            .plusSeconds(generation.order().get(index).minutes() * 60L))) return fallback;
                    previous = index;
                }
                if (blocks.contains(block)) return fallback;
                blocks.add(block);
            }
            var validated = validateBlocks(current, blocks);
            if (!inOrder(current, validated, fixed)) return fallback;
            var offered = validated.stream().map(Block::ref).filter(Objects::nonNull).toList();
            if (fallback.blocks().stream().map(Block::ref).filter(Objects::nonNull)
                    .anyMatch(ref -> !offered.contains(ref))) return fallback;
            trace.validation = "ACCEPTED";
            return new Draft(fallback.basis(), Source.QWEN, validated, fallback.feedback(), fallback.feedbackTarget(),
                    fallback.selectedTaskIds());
        } catch (JsonProcessingException | IllegalArgumentException | DateTimeException failure) {
            return fallback;
        }
    }

    private static final class GenerationTrace {
        final String requestId = UUID.randomUUID().toString();
        final long start = System.nanoTime();
        String generationKey = UNAVAILABLE;
        String outcome = "FAILED";
        String phase = "INITIAL_SNAPSHOT";
        String modelStatus = "NOT_RUN";
        String validation = "NOT_RUN";
        String businessError = UNAVAILABLE;
        boolean modelStarted;
        ConcurrentGeneration concurrent;
    }

    private static final class ConcurrentGeneration {
        int requests; // Updated only inside ConcurrentHashMap.compute.
        final AtomicInteger started = new AtomicInteger();
    }

    private static boolean inOrder(Snapshot current, List<Block> blocks, List<Block> fixed) {
        int previous = -1;
        for (var block : blocks) {
            if (block.ref() == null || fixed.contains(block)) continue;
            int index = indexOf(current.order(), block.ref());
            if (index <= previous) return false;
            previous = index;
            for (var item : current.order().subList(0, index)) {
                if (item.ref().taskId() != block.ref().taskId()) continue;
                if (Stream.concat(blocks.stream(), current.carryovers().stream()).noneMatch(earlier ->
                        duplicates(item.ref(), earlier.ref()) && !earlier.endsAt().isAfter(block.startsAt()))) return false;
            }
            for (var later : fixed) {
                if (later.ref() != null && later.ref().taskId() == block.ref().taskId()
                        && indexOf(current.order(), later.ref()) > index && later.startsAt().isBefore(block.endsAt())) return false;
            }
        }
        return true;
    }

    private static int indexOf(List<Item> items, Ref ref) {
        for (int i = 0; i < items.size(); i++) if (items.get(i).ref().equals(ref)) return i;
        return -1;
    }

    private static Long modelId(JsonNode value) {
        if (value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) throw invalid("Invalid model ID");
        return value.longValue();
    }

    private String fingerprint(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
        } catch (JsonProcessingException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Unable to fingerprint schedule inputs", failure);
        }
    }

    private record Snapshot(long userId, LocalDate date, Day day, List<TaskChoice> choices, List<Item> catalog,
                            List<Item> order, List<Block> confirmed, List<Block> locked, List<Block> carryovers,
                            String basis, Instant earliest, NotStartedFeedbackEvidence feedback) { }

    private record Generation(Snapshot current, List<Item> order, List<Slot> windows, List<Block> fixed, Draft fallback) { }
}
