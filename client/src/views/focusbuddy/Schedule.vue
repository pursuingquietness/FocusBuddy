<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { LOCAL_OPTIONS } from '../../composables/localOptions.js'
import { scheduleItems, checkWindows, suggestWindow, makeTemplate, previewTemplate } from '../../constants/scheduleWindows.js'
import ScheduleIssues from '../../components/focusbuddy/ScheduleIssues.vue'
import DatePicker from '../../components/focusbuddy/DatePicker.vue'
import DateTimePicker from '../../components/focusbuddy/DateTimePicker.vue'
import ScheduleBoard from '../../components/focusbuddy/ScheduleBoard.vue'
import { evaluateScheduleCandidate, resolveScheduleConflict } from '../../constants/scheduleEdit.js'
import ScheduleTimeline from '../../components/focusbuddy/ScheduleTimeline.vue'
import { SCHEDULE_REMINDERS } from '../../composables/useScheduleReminders.js'
import { canApplyScheduleView, createScheduleJobs } from '../../composables/scheduleJobs.js'
import { formatHistoryTime, isBusinessId, scheduleFeedbackSource } from '../../constants/focusbuddy.js'
import { moveFeedbackBlock, scheduleBlockKey, scheduleDiff, scheduleInstant, scheduleLocalTime } from '../../constants/scheduleTime.js'

const route = useRoute()
const router = useRouter()
const local = inject(LOCAL_OPTIONS)
const templatePreview = ref([])
const reminders = inject(SCHEDULE_REMINDERS)
const reminderState = reminders.state
const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
const requestedDate = route.query.date
const date = ref(typeof requestedDate === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(requestedDate)
  ? requestedDate : scheduleLocalTime(new Date(), browserZone).slice(0, 10))
const view = ref(null)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const selectedFeedback = ref(null)
const feedbackError = ref('')
const feedbackLoading = ref(false)
const windows = ref([])
const windowsDirty = ref(false)
const localBlocks = ref(null)
const target = ref('break')
const starts = ref('')
const ends = ref('')
const editing = ref(null)
const estimateTarget = ref('')
const estimateMinutes = ref('')
const estimateDirty = ref(false)
const controller = new AbortController()
const scheduleJobs = import.meta.env?.DEV && import.meta.env.VITE_FOCUSBUDDY_SCHEDULE_JOBS_ENABLED === 'true'
  ? createScheduleJobs(api) : null
const scheduleJobPending = ref(false)
const completedAiDate = ref(null)
let scheduleJobRequest
let refreshTimer
let readToken = 0
let fromRouteApplied = false
let feedbackRequest

const mode = ref('board')
const now = ref(Date.now())
const adjusting = ref(false)
const drafting = computed(() => adjusting.value || !!view.value?.draft || localBlocks.value !== null)
const submissionUncertain = ref(false)
const dragItem = ref(null)
const conflict = ref(null)
const drawer = ref(false)
const toolsButton = ref(null)
const closeButton = ref(null)
const targetChanged = ref(false)
const editingBlock = computed(() => !!(conflict.value || editing.value || starts.value || ends.value || targetChanged.value))
const dirty = computed(() => windowsDirty.value || localBlocks.value !== null || editingBlock.value || estimateDirty.value)
const leaveDialog = ref(null)
let resolveLeave
function finishLeave(leave) {
  leaveDialog.value?.close()
  resolveLeave?.(leave)
  resolveLeave = null
}
function guardLeave(to) {
  if (!dirty.value || ['focusbuddy-login', 'focusbuddy-access'].includes(to.name)) {
    finishLeave(false)
    return true
  }
  finishLeave(false)
  leaveDialog.value.showModal()
  return new Promise(resolve => { resolveLeave = resolve })
}
onBeforeRouteLeave(guardLeave)
onBeforeRouteUpdate(async to => {
  if (!await guardLeave(to)) return false
  if (dirty.value) resetLocal()
  return true
})
function preventClose(event) {
  event.preventDefault()
  event.returnValue = true
}
watch(dirty, value => {
  if (value) window.addEventListener('beforeunload', preventClose)
  else window.removeEventListener('beforeunload', preventClose)
})
const windowsLocked = computed(() => submissionUncertain.value || busy.value || estimateDirty.value || localBlocks.value !== null || editingBlock.value)
const blocksLocked = computed(() => submissionUncertain.value || busy.value || estimateDirty.value || windowsDirty.value || !!staleFeedbackDraft.value || !view.value?.windows.length)
const zone = computed(() => view.value?.zone || browserZone)
const regeneratingAi = computed(() => !!scheduleJobs &&
  (scheduleJobPending.value || completedAiDate.value === date.value || view.value?.draft?.source === 'QWEN'))
const options = computed(() => scheduleItems(view.value?.tasks || []))
const eligible = computed(() => options.value.filter(item => item.eligible))
const locked = computed(() => new Set((view.value?.locked || []).map(scheduleBlockKey)))
const working = computed(() => localBlocks.value ?? view.value?.draft?.blocks ?? view.value?.confirmed ?? [])
const feedbackDraft = computed(() => view.value?.draft?.feedback ? view.value.draft : null)
const draftFeedbackId = computed(() => {
  const id = feedbackDraft.value?.feedback.eventId
  return (typeof id === 'string' || Number.isSafeInteger(id)) && isBusinessId(String(id)) ? String(id) : null
})
const staleFeedbackDraft = computed(() => feedbackDraft.value &&
  (!feedbackDraft.value.feedbackTarget || feedbackDraft.value.basis !== view.value.basis))
const draftLocks = computed(() => {
  const keys = new Set(locked.value)
  if (feedbackDraft.value) {
    for (const block of working.value) {
      if (!feedbackDraft.value.feedbackTarget || refKey(block.ref) !== refKey(feedbackDraft.value.feedbackTarget)) {
        keys.add(scheduleBlockKey(block))
      }
    }
  }
  return keys
})
const movingBlock = computed(() => working.value.find(block => scheduleBlockKey(block) === editing.value))
watch(starts, value => {
  if (!feedbackDraft.value || !movingBlock.value) return
  try {
    ends.value = wall(moveFeedbackBlock(movingBlock.value, feedbackDraft.value.feedbackTarget, scheduleInstant(value, zone.value)).endsAt)
  } catch { ends.value = '' }
})
const preview = computed(() => view.value?.update?.blocks ?? [])
const updateDiff = computed(() => scheduleDiff(view.value?.draft?.blocks ?? view.value?.confirmed ?? [], preview.value))
const diff = computed(() => scheduleDiff(view.value?.confirmed ?? [], working.value))
const groups = computed(() => (view.value?.tasks ?? []).map(({ task }) => ({
  task, items: eligible.value.filter(item => item.ref.taskId === task.ref.taskId)
})).filter(group => group.items.length))
const display = computed(() => ({
  date: date.value, zone: zone.value, now: now.value, items: options.value, labelFor,
  blocks: working.value, confirmed: view.value.confirmed, carryovers: view.value.carryovers,
  locked: draftLocks.value, editable: drafting.value, disabled: blocksLocked.value || editingBlock.value,
  moveOnly: !!feedbackDraft.value, feedbackTarget: feedbackDraft.value?.feedbackTarget
}))
const estimateItem = computed(() => eligible.value.find(item => refKey(item.ref) === estimateTarget.value))
const hasDifferences = computed(() => !!(diff.value.added.length || diff.value.removed.length))
const sourceLabels = { QWEN: 'AI 建议', RULES: '按规则生成', MANUAL: '已保存手动调整' }
const aiDraftMeta = ref(null)
const draftFallback = computed(() => {
  const meta = aiDraftMeta.value
  const current = view.value
  if (!meta || current?.draft?.source !== 'RULES' || meta.date !== current.date || meta.version !== current.version) return null
  return meta.fallback
})

function refKey(ref) {
  return ref ? `${ref.taskId}/${ref.stepId ?? ''}` : 'break'
}
function labelFor(ref) {
  return ref ? options.value.find(item => refKey(item.ref) === refKey(ref))?.label || '关联任务' : '休息'
}
function wall(instant) {
  return scheduleLocalTime(instant, zone.value)
}
function slotPayload(row) {
  return { startsAt: scheduleInstant(row.starts, zone.value), endsAt: scheduleInstant(row.ends, zone.value) }
}
function copyWindows() {
  windows.value = (view.value?.windows || []).map(slot => ({
    starts: wall(slot.startsAt), ends: wall(slot.endsAt), original: slot
  }))
}
function windowPayload(row) {
  if (row.original && row.starts === wall(row.original.startsAt) && row.ends === wall(row.original.endsAt)) return row.original
  return slotPayload(row)
}
function applyView(result, changed = false) {
  const meta = aiDraftMeta.value
  if (changed || !result.draft || meta?.date !== result.date || meta?.version !== result.version) {
    aiDraftMeta.value = null
  }
  view.value = result
  if (!windowsDirty.value) copyWindows()
  const fromTask = eligible.value.find(item => !item.ref.stepId && String(item.ref.taskId) === route.query.taskId)
  if (!fromRouteApplied && fromTask) {
    target.value = refKey(fromTask.ref)
    estimateTarget.value = target.value
    fromRouteApplied = true
  }
  if (!estimateDirty.value) estimateMinutes.value = estimateItem.value?.estimate ?? ''
}
function reportWrite(failure) {
  if (!failure.response || failure.response.status === 409) {
    submissionUncertain.value = true
    error.value = failure.response ? '日程或依据已变化，请刷新核对最新日程。' : '未收到提交结果，请先刷新核对最新日程，避免重复提交。'
    return
  }
  report(failure)
}
function report(failure) {
  if (controller.signal.aborted) return
  if (failure.response?.status === 409 && dirty.value) {
    error.value = '日程或排序已变化。请先放弃本页未保存编辑，再刷新核对。'
    return
  }
  error.value = failure.response?.data?.message || (failure.response ? '暂时无法处理日程，请重试。'
    : failure.code ? '连接失败，请刷新核对后再试。' : failure.message)
}
async function loadSelectedFeedback(id = route.query.feedbackEventId) {
  feedbackRequest?.abort()
  selectedFeedback.value = null
  feedbackError.value = ''
  feedbackLoading.value = false
  if (id === undefined) return
  if (!isBusinessId(id)) {
    feedbackError.value = '此反馈链接无效，请从历史记录重新打开。'
    return
  }
  const request = new AbortController()
  feedbackRequest = request
  feedbackLoading.value = true
  try {
    const { data } = await readCurrentUser(api, options => api.getEvent(id, options), undefined, { signal: request.signal })
    if (!request.signal.aborted) selectedFeedback.value = scheduleFeedbackSource(data, id)
  } catch (failure) {
    if (request.signal.aborted) return
    if (failure.code === 'NOT_STARTED_FEEDBACK_REQUIRED') feedbackError.value = '只有用户自述未启动的反馈可以用于补排。'
    else if (failure.code === 'FEEDBACK_TASK_INACTIVE') feedbackError.value = '关联任务已完成或取消，无法根据这条反馈补排。'
    else if (failure.response?.status === 404) feedbackError.value = '这条反馈不可见或已失效，请从历史记录重新选择。'
    else feedbackError.value = '暂时无法核验反馈，请刷新后重试。'
  } finally {
    if (!request.signal.aborted) feedbackLoading.value = false
  }
}
async function load(quiet = false) {
  if (busy.value || !date.value || (quiet && (dirty.value || submissionUncertain.value))) return
  busy.value = !quiet
  const token = ++readToken
  const selected = date.value
  try {
    const result = await api.getSchedule(selected, zone.value, { signal: controller.signal })
    if (token === readToken && date.value === selected && (!quiet || (!busy.value && !dirty.value))) {
      applyView(result)
      if (!quiet) {
        error.value = ''
        submissionUncertain.value = false
      }
    }
  } catch (failure) {
    if (!quiet || !view.value) report(failure)
  } finally {
    if (!quiet) busy.value = false
  }
}
async function run(action, payload, message) {
  if (submissionUncertain.value || busy.value || !view.value) return
  if (scheduleJobs && action === 'GENERATE' && payload.ai === true) return runAiSchedule(false)
  const rescheduling = action === 'GENERATE' && !!payload.feedbackEventId
  if (rescheduling) feedbackError.value = ''
  error.value = ''
  notice.value = ''
  busy.value = true
  readToken++
  let reload = false
  try {
    const result = await api.changeSchedule(date.value, {
      action, version: view.value.version, basis: view.value.basis, zone: zone.value, ...payload
    }, { signal: controller.signal })
    if (action === 'WINDOWS') {
      windowsDirty.value = false
      templatePreview.value = []
      if (result.windows.length) local.save('template', makeTemplate(result.windows, date.value, result.zone))
    }
    adjusting.value = false
    if (action !== 'WINDOWS' && action !== 'REJECT_UPDATE') {
      localBlocks.value = null
      clearEditor()
    }
    applyView(result, true)
    if (action === 'CONFIRM') void reminders.changed()
    notice.value = message || (result.draft ? '草稿已生成，请核对时间轴。' : '已刷新当前日程。')
  } catch (failure) {
    if (!controller.signal.aborted && rescheduling && failure.response?.status === 400) {
      const blocker = failure.response?.data?.message || '当前安排不满足补排条件。'
      feedbackError.value = blocker
      error.value = blocker
    } else if (!controller.signal.aborted && payload.feedbackEventId && failure.response?.status === 404) {
      selectedFeedback.value = null
      feedbackError.value = '这条反馈已失效或不符合补排条件，请从历史记录重新选择。'
    } else if (!controller.signal.aborted && (payload.feedbackEventId || feedbackDraft.value) && failure.response?.status === 409 && !dirty.value) {
      error.value = '日程或反馈依据已变化。请核对最新日程后重新生成。'
      reload = true
    } else reportWrite(failure)
  } finally {
    busy.value = false
  }
  if (reload) await refreshPage(true)
}
async function runAiSchedule(retry) {
  if (submissionUncertain.value || busy.value || dirty.value || !view.value) return
  const selected = date.value
  const request = new AbortController()
  scheduleJobRequest = request
  const token = ++readToken
  busy.value = true
  error.value = ''
  notice.value = ''
  const current = () => !request.signal.aborted && token === readToken && date.value === selected && !dirty.value
  let reload = false
  try {
    const forceNew = !retry && regeneratingAi.value
    const basis = forceNew ? await api.getSchedule(selected, zone.value, { signal: request.signal }) : view.value
    if (!current() || !canApplyScheduleView(basis, selected, view.value.version)) return
    const result = await scheduleJobs.run(selected, {
      action: 'GENERATE', ai: true, version: basis.version, basis: basis.basis, zone: basis.zone,
      ...(forceNew ? { forceNew: true } : {})
    }, { retry, signal: request.signal })
    if (!current()) return
    if (!result) {
      notice.value = '日程仍在生成，可以稍后查询这次作业。'
      return
    }
    const fresh = await api.getSchedule(selected, basis.zone, { signal: request.signal })
    if (current() && canApplyScheduleView(fresh, selected, view.value.version, result.version)) {
      applyView(fresh, true)
      completedAiDate.value = selected
      if (fresh.draft != null && fresh.date === selected && fresh.version === result.version) {
        aiDraftMeta.value = {
          date: selected, version: result.version, fallbackReason: result.fallbackReason ?? null,
          fallback: result.fallback ?? null, draftSource: result.draftSource ?? null
        }
      }
      notice.value = '已刷新当前日程。'
    }
  } catch (failure) {
    if (!current()) return
    if (failure.response) report(failure)
    else reportWrite(failure)
    reload = [409, 410].includes(failure.response?.status)
  } finally {
    if (scheduleJobRequest === request) {
      scheduleJobRequest = null
      scheduleJobPending.value = scheduleJobs.pending(selected)
      busy.value = false
    }
  }
  if (reload && current()) await refreshPage(true)
}
function generateFeedback() {
  if (!selectedFeedback.value || staleFeedbackDraft.value || dirty.value) return
  return run('GENERATE', { feedbackEventId: selectedFeedback.value.id }, '补排草稿已生成，请核对目标步骤和时间。')
}
async function refreshPage(quiet = false) {
  await Promise.all([load(quiet), loadSelectedFeedback()])
}
const blockedBy = computed(() => windowsDirty.value ? ['windows', '可用时段']
  : editingBlock.value ? ['blocks', '时间块编辑'] : localBlocks.value !== null ? ['blocks', '本地草稿']
    : estimateDirty.value ? ['estimate', '预计时长'] : null)
async function openTools() {
  if (!window.matchMedia('(max-width: 1100px)').matches) return
  drawer.value = true
  await nextTick()
  closeButton.value?.focus()
}
function closeTools() {
  if (!drawer.value) return
  drawer.value = false
  nextTick(() => toolsButton.value?.focus())
}
function escapeTools(event) {
  if (event.key === 'Escape' && !leaveDialog.value?.open) closeTools()
}
async function showWindows() {
  await openTools()
  const panel = document.getElementById('schedule-windows')
  panel.focus({ preventScroll: true })
  panel.scrollIntoView({ block: 'start' })
}
async function locate() {
  if (blockedBy.value[0] !== 'blocks') await openTools()
  else closeTools()
  if (conflict.value || editingBlock.value) return revealEditor()
  const panel = document.getElementById('schedule-' + blockedBy.value[0])
  if (panel.tagName === 'DETAILS') panel.open = true
  panel.scrollIntoView({ block: 'center' })
}
function addWindow(preset = 'next') {
  error.value = ''
  try {
    const slot = suggestWindow(date.value, zone.value, windows.value.map(windowPayload), preset)
    appendWindows([slot])
  } catch (failure) { report(failure) }
}
function appendWindows(rows) {
  try {
    checkWindows([...windows.value, ...rows].map(windowPayload), date.value, zone.value)
    windows.value.push(...rows)
    windowsDirty.value = true
    templatePreview.value = []
    error.value = ''
  } catch (failure) { report(failure) }
}
function saveWindows() {
  try {
    const slots = checkWindows(windows.value.map(windowPayload), date.value, zone.value)
    return run('WINDOWS', { windows: slots }, '可用时段已保存。')
  } catch (failure) { report(failure) }
}
function clearEditor() {
  conflict.value = null
  targetChanged.value = false
  target.value = 'break'
  starts.value = ''
  ends.value = ''
  editing.value = null
}
function editBlock(block) {
  if (blocksLocked.value || draftLocks.value.has(scheduleBlockKey(block))) return
  editing.value = scheduleBlockKey(block)
  target.value = refKey(block.ref)
  starts.value = wall(block.startsAt)
  ends.value = wall(block.endsAt)
  revealEditor()
}
function removeBlock(block) {
  if (blocksLocked.value || feedbackDraft.value || draftLocks.value.has(scheduleBlockKey(block))) return
  localBlocks.value = working.value.filter(row => scheduleBlockKey(row) !== scheduleBlockKey(block))
  if (editing.value === scheduleBlockKey(block)) clearEditor()
}
function context() {
  return { date: date.value, zone: zone.value, windows: view.value.windows, working: working.value,
    carryovers: view.value.carryovers, locked: draftLocks.value, catalog: options.value, tasks: view.value.tasks,
    now: Date.now(), feedbackDraft: feedbackDraft.value, staleFeedbackDraft: staleFeedbackDraft.value }
}
function interval(row) {
  return [row.startsAt, row.endsAt].map(value => {
    const local = wall(value)
    return local.startsWith(date.value) ? local.slice(11, 16) : local.slice(5, 16).replace('T', ' ')
  }).join('–')
}
async function revealEditor() {
  await nextTick()
  const panel = document.querySelector('.schedule-conflict, .schedule-block-form')
  panel?.scrollIntoView({ block: 'center' })
  panel?.querySelector('select:enabled, button:enabled')?.focus({ preventScroll: true })
}
function propose(candidate) {
  if (blocksLocked.value) return
  const ctx = context()
  const check = evaluateScheduleCandidate(candidate, ctx)
  error.value = ''
  notice.value = ''
  if (!check.valid) {
    if (check.conflicts.length) {
      conflict.value = { candidate, ...check, choices: resolveScheduleConflict(candidate, ctx) }
      revealEditor()
    } else {
      error.value = [...check.hardErrors, check.serverNote].join(' ')
      nextTick(() => document.getElementById('schedule-error')?.scrollIntoView({ block: 'center' }))
    }
    return
  }
  const { ref, startsAt, endsAt, editingKey } = candidate
  const next = working.value.filter(row => scheduleBlockKey(row) !== editingKey)
  next.push({ ref, startsAt, endsAt, manual: true })
  localBlocks.value = next.sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt))
  clearEditor()
  notice.value = '已更新本地草稿。' + check.serverNote
}
function startDrag(event, item) {
  dragItem.value = item
  event.dataTransfer.setData('text/plain', refKey(item.ref))
  event.dataTransfer.effectAllowed = 'copy'
}
function prefill(item) {
  if (blocksLocked.value || feedbackDraft.value || editingBlock.value) return
  closeTools()
  adjusting.value = true
  const ctx = context()
  target.value = refKey(item.ref)
  targetChanged.value = true
  const floor = Math.ceil(ctx.now / 60000) * 60000
  const slot = ctx.windows.find(row => Date.parse(row.endsAt) > floor) ?? ctx.windows[0]
  const from = Math.max(Date.parse(slot.startsAt), floor)
  const initial = { ref: item.ref, startsAt: new Date(from).toISOString(), endsAt: new Date(from + item.minutes * 60000).toISOString() }
  const best = evaluateScheduleCandidate(initial, ctx).valid ? initial
    : resolveScheduleConflict(initial, { ...ctx, now: floor }).alternatives.options?.[0] ?? initial
  starts.value = wall(best.startsAt)
  ends.value = wall(best.endsAt)
  revealEditor()
}
function applyBlock() {
  if (blocksLocked.value || (feedbackDraft.value && !movingBlock.value)) return
  error.value = ''
  try {
    const ref = feedbackDraft.value ? movingBlock.value.ref : target.value === 'break' ? null : eligible.value.find(item => refKey(item.ref) === target.value)?.ref
    if (ref === undefined) throw new Error('请选择一项待执行任务、微步骤或休息。')
    const original = working.value.find(block => scheduleBlockKey(block) === editing.value)
    const startsAt = original && starts.value === wall(original.startsAt) ? original.startsAt : scheduleInstant(starts.value, zone.value)
    const endsAt = feedbackDraft.value
      ? moveFeedbackBlock(original, feedbackDraft.value.feedbackTarget, startsAt).endsAt
      : original && ends.value === wall(original.endsAt) ? original.endsAt : scheduleInstant(ends.value, zone.value)
    propose({ ref, startsAt, endsAt, editingKey: editing.value })
  } catch (failure) {
    report(failure)
  }
}
async function saveEstimate() {
  if (submissionUncertain.value || busy.value || !estimateItem.value) return
  error.value = ''
  notice.value = ''
  busy.value = true
  readToken++
  try {
    const result = await api.setScheduleEstimate(date.value, zone.value, {
      ref: estimateItem.value.ref, minutes: estimateMinutes.value === '' ? null : Number(estimateMinutes.value),
      previousMinutes: estimateItem.value.estimate
    }, { signal: controller.signal })
    estimateDirty.value = false
    applyView(result, true)
    notice.value = '预计时长已保存。'
  } catch (failure) {
    reportWrite(failure)
  } finally {
    busy.value = false
  }
}
function resetLocal() {
  adjusting.value = false
  if (!submissionUncertain.value) error.value = ''
  notice.value = ''
  templatePreview.value = []
  localBlocks.value = null
  windowsDirty.value = false
  estimateDirty.value = false
  estimateMinutes.value = estimateItem.value?.estimate ?? ''
  clearEditor()
  copyWindows()
}
function refresh() { now.value = Date.now(); void load(true) }
function changeReminderLead(event) {
  const minutes = Number(event.target.value)
  event.target.value = String(reminderState.leadMinutes)
  void reminders.setLead(minutes)
}
watch(date, () => {
  if (scheduleJobRequest) {
    scheduleJobRequest.abort()
    scheduleJobRequest = null
    busy.value = false
  }
  scheduleJobs?.clear()
  scheduleJobPending.value = false
  completedAiDate.value = null
  aiDraftMeta.value = null
  if (selectedFeedback.value) feedbackError.value = ''
  if (date.value) void router.replace({ query: { ...route.query, date: date.value } })
  view.value = null
  resetLocal()
  error.value = ''
  notice.value = ''
  void load()
})
watch(estimateTarget, () => {
  estimateDirty.value = false
  estimateMinutes.value = estimateItem.value?.estimate ?? ''
})
watch(() => route.query.feedbackEventId, id => void loadSelectedFeedback(id), { immediate: true })
onMounted(() => {
  void load()
  window.addEventListener('keydown', escapeTools)
  window.addEventListener('focus', refresh)
  refreshTimer = window.setInterval(refresh, 15000)
})
onBeforeUnmount(() => {
  finishLeave(false)
  window.removeEventListener('beforeunload', preventClose)
  controller.abort()
  scheduleJobRequest?.abort()
  feedbackRequest?.abort()
  window.removeEventListener('keydown', escapeTools)
  window.removeEventListener('focus', refresh)
  window.clearInterval(refreshTimer)
})
</script>

<template>
  <div class="fp-page schedule-page" :aria-busy="busy">
    <dialog ref="leaveDialog" class="fb-dialog" aria-labelledby="leave-heading" @cancel.prevent="finishLeave(false)">
      <h2 id="leave-heading">日程有未保存的修改</h2>
      <p>离开后，本页未保存的时段、时间块和估时将丢失。</p>
      <div class="fp-actions">
        <button autofocus class="fb-button fb-button-primary" @click="finishLeave(false)">留下继续编辑</button>
        <button class="fb-button fb-button-secondary" @click="finishLeave(true)">放弃并离开</button>
      </div>
    </dialog>
    <PageHeading title="每日日程">
      <RouterLink class="fb-button" :to="{ name: 'focusbuddy-tasks' }">查看任务顺序</RouterLink>
    </PageHeading>
    <div class="fp-actions schedule-controls">
      <span class="fp-caption">日程时区 {{ zone }}</span>
      <button v-for="(title, key) in { board: '时间轴', list: '列表' }" :key="key" class="fb-button"
        :class="mode === key ? 'fb-button-primary' : 'fb-button-secondary'" :aria-pressed="mode === key" @click="mode = key">{{ title }}</button>
      <button v-if="view" ref="toolsButton" class="fb-button fb-button-secondary narrow" :aria-expanded="drawer" aria-controls="schedule-tools" @click="openTools">日程工具</button>
      <DatePicker v-model="date" label="日期" min="1900-01-01" max="9998-12-31" :disabled="busy || dirty || submissionUncertain" />
      <button type="button" class="fb-button fb-button-secondary" :disabled="busy || dirty" @click="refreshPage()">刷新日程</button>
      <button v-if="blockedBy" type="button" class="fb-button fb-button-secondary" @click="locate">定位未保存的{{ blockedBy[1] }}</button>
      <button v-if="dirty" type="button" class="fb-button fb-button-secondary" :disabled="busy" @click="resetLocal">放弃本页未保存编辑</button>
    </div>
    <p v-if="blockedBy" role="status" class="fp-caption">请先保存或放弃{{ blockedBy[1] }}，再切换日期、刷新或生成安排。</p>
    <p v-if="busy" role="status">正在处理日程…</p>
    <p v-if="notice" role="status" class="fp-inline-feedback is-success">{{ notice }}</p>
    <p v-if="error" id="schedule-error" role="alert" class="fp-inline-feedback">{{ error }}</p>

    <p v-if="submissionUncertain" role="status">写入已暂停。{{ dirty ? '请先核对并放弃本页未保存编辑，再刷新日程。' : '请刷新日程后核对保存结果。' }}</p>
    <div class="schedule-layout">
      <div class="schedule-main">
        <section v-if="route.query.feedbackEventId !== undefined" class="fp-panel" :aria-busy="feedbackLoading">
          <h2>按反馈补排</h2>
          <p v-if="feedbackLoading" role="status">正在核验所选反馈…</p>
          <p v-if="feedbackError" role="alert" class="fp-inline-feedback">{{ feedbackError }}</p>
          <template v-if="selectedFeedback">
            <p v-if="feedbackError" class="fp-caption">请尝试延长可用时段，或调整任务顺序、现有安排后重试。已确认的日程和提醒保持不变。</p>
            <p class="fp-caption">用户自述未启动 · {{ formatHistoryTime(selectedFeedback.time) }}</p>
            <p class="schedule-feedback-task">关联任务：<RouterLink class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: selectedFeedback.taskId } }">{{ selectedFeedback.title }}</RouterLink></p>
            <p class="fp-caption">同日不重复安排同一目标。若原步骤已有安排，系统会尝试其他可排步骤，请核对草稿中的实际新增目标。</p>
            <p v-if="view && !view.windows.length" class="fp-caption">请先为所选日期保存可用时段。</p>
          </template>
          <div class="fp-actions">
            <button v-if="selectedFeedback" type="button" class="fb-button fb-button-primary" :disabled="submissionUncertain || busy || dirty || !!staleFeedbackDraft || !view?.windows.length"
              @click="generateFeedback">{{ feedbackDraft ? '重新生成补排草稿' : '生成补排草稿' }}</button>
            <RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-history', query: selectedFeedback ? { taskId: selectedFeedback.taskId, eventId: selectedFeedback.id } : {} }">
              {{ selectedFeedback ? '查看原反馈' : '返回历史记录' }}
            </RouterLink>
          </div>
        </section>

        <template v-if="view">
          <section class="fp-panel" id="schedule-blocks">
            <div class="fp-panel-heading">
              <h2>{{ drafting ? '日程草稿 · 编辑中' : '正式安排 · 只读' }}</h2>
              <button v-if="!drafting" class="fb-button fb-button-secondary" :disabled="blocksLocked" @click="adjusting = true">调整</button>
              <span v-if="view.draft" class="fb-badge">来源：{{ sourceLabels[view.draft.source] }}</span>
            </div>
            <p v-if="draftFallback" class="fp-inline-feedback" role="status">{{ draftFallback }}</p>
            <p v-if="!view.windows.length" class="fp-caption">请先在日程工具中保存可用时段。</p>
            <p v-if="locked.size" class="fp-caption">已到计划开始时间、已完成或关联进行中专注的时间块会保留。</p>
            <p v-if="mode === 'board'" class="fp-caption">浅绿色为可用时段 · 拖动按 5 分钟吸附，精确编辑可选到分钟。</p>
            <ScheduleBoard v-if="mode === 'board'" v-bind="display" :windows="view.windows" :drag-item="dragItem"
              @candidate="propose" @edit="editBlock" @remove="removeBlock" @focus="router.push($event)" />
            <ScheduleTimeline v-else v-bind="display" :blocks="[...working, ...view.carryovers].sort((a,b) => Date.parse(a.startsAt) - Date.parse(b.startsAt))"
              @edit="editBlock" @remove="removeBlock" />
            <section v-if="conflict" class="fp-confirm schedule-conflict" aria-live="polite">
              <h3>冲突处理预览</h3>
              <p>本次候选 · {{ labelFor(conflict.candidate.ref) }} · {{ interval(conflict.candidate) }}</p>
              <p v-for="hit in conflict.conflicts" :key="scheduleBlockKey(hit.block)">
                {{ hit.label }} · {{ interval(hit) }} {{ hit.isCarryover ? '跨日已确认' : hit.isLocked ? '受保护' : hit.isManual ? '手动安排' : '' }}（保持不变）
              </p>
              <p v-for="reason in conflict.hardErrors" :key="reason">{{ reason }}</p>
              <p class="fp-caption">{{ conflict.serverNote }}</p>
              <div v-for="(title, key) in { postpone: '顺延', shorten: '缩短', alternatives: '另找空档' }" :key="key" class="fp-actions">
                <button class="fb-button fb-button-secondary" :disabled="blocksLocked || conflict.choices[key].disabled"
                  @click="key === 'alternatives' ? conflict.showSlots = !conflict.showSlots : propose(conflict.choices[key].candidate)">
                  {{ title }} {{ conflict.choices[key].candidate ? '→ ' + interval(conflict.choices[key].candidate) : '' }}
                </button>
                <span class="fp-caption">{{ conflict.choices[key].reason }}</span>
              </div>
              <div v-if="conflict.showSlots" class="fp-actions">
                <button v-for="slot in conflict.choices.alternatives.options" :key="slot.startsAt" class="fb-button" :disabled="blocksLocked" @click="propose(slot)">{{ interval(slot) }}</button>
              </div>
              <button class="fb-button fb-button-secondary" @click="conflict = null">取消</button>
            </section>
            <template v-if="drafting">
            <template v-if="feedbackDraft">
              <p class="fp-caption">
                本次新增目标来自未启动反馈。
                <RouterLink v-if="draftFeedbackId" class="fb-link" :to="{ name: 'focusbuddy-history', query: { eventId: draftFeedbackId } }">查看原反馈</RouterLink>
                · {{ labelFor(feedbackDraft.feedbackTarget ?? { taskId: feedbackDraft.feedback.taskId }) }}
              </p>
              <p v-if="staleFeedbackDraft" class="fp-caption fp-alert-text" role="status">补排依据已变化，请放弃草稿后重新生成。</p>
              <p v-else class="fp-caption">本次补排只可调整新增时间块的开始时间，时长和其他时间块须保留。</p>
            </template>
            <div class="fp-actions">
              <button v-if="feedbackDraft" type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || dirty"
                @click="run('REJECT_UPDATE', {}, '已保留原安排。')">放弃本次补排</button>
              <button v-else-if="view.draft" type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || dirty" @click="run('DISCARD', {}, '草稿已丢弃。')">丢弃已保存草稿</button>
            </div>
            <form v-if="!conflict && (!feedbackDraft || editing)" class="schedule-block-form" aria-label="编辑时间块" @submit.prevent="applyBlock">
              <fieldset class="schedule-fields" :disabled="blocksLocked">
                <label>安排内容
                  <select id="schedule-block-target" v-model="target" :disabled="!!feedbackDraft" @change="targetChanged = true">
                    <option value="break">休息</option>
                    <option v-for="item in eligible" :key="refKey(item.ref)" :value="refKey(item.ref)">{{ item.label }}</option>
                  </select>
                </label>
                <DateTimePicker v-model="starts" label="时间块开始" :disabled="blocksLocked" :show-presets="false" :clearable="false" :default-date="date" />
                <DateTimePicker v-model="ends" label="时间块结束" :disabled="blocksLocked || !!feedbackDraft" :show-presets="false" :clearable="false" :default-date="date" />
                <button type="submit" class="fb-button fb-button-secondary" :disabled="!starts || !ends">{{ editing ? '应用时间修改' : '添加时间块' }}</button>
                <button v-if="editingBlock" type="button" class="fb-button fb-button-secondary" @click="clearEditor">取消编辑</button>
              </fieldset>
            </form>
            <div class="fp-actions">
              <button type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || estimateDirty || windowsDirty || !!staleFeedbackDraft || editingBlock || localBlocks === null"
                @click="run('EDIT', { blocks: working }, '草稿已保存，刷新后可以继续编辑。')">保存草稿</button>
              <button type="button" class="fb-button fb-button-primary" :disabled="submissionUncertain || busy || estimateDirty || windowsDirty || !!staleFeedbackDraft || editingBlock || (!view.draft && localBlocks === null)"
                @click="run('CONFIRM', { blocks: working }, '日程已确认并保存。')">确认保存当前安排</button>
            </div>
            </template>
          </section>
          <details v-if="drafting && view.confirmed.length" class="fp-panel">
            <summary>正式安排 · 只读</summary>
            <ScheduleTimeline :blocks="view.confirmed" :confirmed="view.confirmed" :now="now" :items="options" :date="date" :zone="zone" :label-for="labelFor" :locked="locked" />
          </details>
          <section v-if="drafting && hasDifferences" class="fp-panel">
            <h2>{{ feedbackDraft ? '补排差异预览' : '与已确认日程的差异' }}</h2>

            <div class="schedule-diff">
              <div><h3>拟移除</h3><ScheduleTimeline :blocks="diff.removed" :date="date" :zone="zone" :label-for="labelFor" /></div>
              <div><h3>拟新增</h3><ScheduleTimeline :blocks="diff.added" :date="date" :zone="zone" :label-for="labelFor" /></div>
            </div>
          </section>
          <section v-if="view.update" class="fp-panel">
            <h2>待采纳重排</h2>
            <p class="fp-caption">日程依据已变化。请核对拟移除和拟新增的时间块。</p>
            <div class="schedule-diff">
              <div><h3>拟移除</h3><ScheduleTimeline :blocks="updateDiff.removed" :date="date" :zone="zone" :label-for="labelFor" /></div>
              <div><h3>拟新增</h3><ScheduleTimeline :blocks="updateDiff.added" :date="date" :zone="zone" :label-for="labelFor" /></div>
            </div>
            <div class="fp-actions">
              <button type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || dirty" @click="run('REJECT_UPDATE', {}, '已保留原安排。')">保留原安排</button>
              <button type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || dirty" @click="run('EDIT', { blocks: preview }, '重排已存为可编辑草稿。')">采用为草稿</button>
              <button type="button" class="fb-button fb-button-primary" :disabled="submissionUncertain || busy || dirty" @click="run('CONFIRM', { blocks: preview }, '重排结果已确认。')">确认更新日程</button>
            </div>
          </section>
        </template>
      </div>

      <div v-if="drawer" class="shade narrow" @click="closeTools" />
      <aside v-if="view" id="schedule-tools" class="fp-panel schedule-side" :class="{ open: drawer }" aria-label="日程工具">
        <button ref="closeButton" class="fb-button narrow" @click="closeTools">关闭工具</button>
        <p v-if="drawer && error" class="narrow fp-inline-feedback" role="alert">{{ error }}</p>
        <section>
          <h2>可安排任务与步骤</h2>
          <p class="fp-caption">{{ groups.length ? '点选预填时间，或拖入时间轴。' : '暂无可安排任务。' }}</p>
          <div v-for="group in groups" :key="group.task.ref.taskId" class="task-group">
            <strong>{{ group.task.label }}</strong>
            <button v-for="item in group.items" :key="refKey(item.ref)" class="fb-button fb-button-secondary"
              :disabled="blocksLocked || editingBlock || !!feedbackDraft"
              :draggable="mode === 'board' && !blocksLocked && !editingBlock && !feedbackDraft"
              @dragstart="startDrag($event, item)" @dragend="dragItem = null" @click="prefill(item)">
              {{ item.ref.stepId == null ? '整项任务' : item.label.slice(group.task.label.length + 3) }} · {{ item.minutes }} 分钟
            </button>
          </div>
        </section>
        <section class="fp-panel">
          <h2>生成日程</h2>
            <div class="fp-actions">
              <button type="button" class="fb-button fb-button-primary" :disabled="submissionUncertain || busy || dirty || !view.windows.length"
                @click="run('GENERATE', { ai: true })">{{ regeneratingAi ? '重新生成 AI 日程草稿' : '生成 AI 日程草稿' }}</button>
              <button v-if="scheduleJobPending" type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || dirty"
                @click="runAiSchedule(true)">查询或重试这次生成</button>
              <button type="button" class="fb-button fb-button-secondary" :disabled="submissionUncertain || busy || dirty || !view.windows.length" @click="run('GENERATE', { ai: false })">按规则生成草稿</button>
            </div>
        </section>
        <section class="fp-panel" id="schedule-windows" tabindex="-1" aria-labelledby="windows-title">
          <h2 id="windows-title">可用时段</h2>
          <p class="fp-caption">时段从所选日期开始。跨午夜时，将结束日期选为次日。</p>
          <p class="fp-caption">日程时区 {{ zone }} · 起点避开已填写的时段，添加后可继续调整。</p>
          <p v-if="local.state.limited" role="status">本机存储受限，常用时段仅本次有效。</p>
          <form @submit.prevent="saveWindows">
            <fieldset :disabled="windowsLocked">
              <div class="fp-actions">
                <button v-for="(label, preset) in { next: '接下来两小时', afternoon: '下午 14–17 点', evening: '今晚 19–21 点' }"
                  :key="preset" type="button" class="fb-button fb-button-secondary" :disabled="windows.length >= 12" @click="addWindow(preset)">{{ label }}</button>
                <button v-if="local.state.template.length" type="button" class="fb-button fb-button-secondary" @click="templatePreview = previewTemplate(local.state.template, date)">预览常用时段</button>
              </div>
              <div v-if="templatePreview.length" class="fp-confirm">
                <p v-for="row in templatePreview" :key="row.starts">{{ row.starts.replace('T',' ') }} – {{ row.ends.replace('T',' ') }}</p>
                <div class="fp-actions">
                  <button class="fb-button fb-button-secondary" type="button" @click="appendWindows(templatePreview)">追加到当前时段</button>
                  <button class="fb-button" type="button" @click="templatePreview = []">取消预览</button>
                </div>
              </div>
              <div v-for="(slot, index) in windows" :key="index" class="schedule-fields schedule-window-row">
                <DateTimePicker v-model="slot.starts" :label="`时段 ${index + 1} 开始`" :disabled="windowsLocked"
                  :show-presets="false" :clearable="false" :default-date="date" @update:model-value="windowsDirty = true" />
                <DateTimePicker v-model="slot.ends" :label="`时段 ${index + 1} 结束`" :disabled="windowsLocked"
                  :show-presets="false" :clearable="false" :default-date="date" @update:model-value="windowsDirty = true" />
                <button type="button" class="fb-button fb-button-secondary" @click="windows.splice(index, 1); windowsDirty = true">移除此时段</button>
              </div>
              <div class="fp-actions">
                <button type="button" class="fb-button fb-button-secondary" :disabled="windows.length >= 12" @click="addWindow()">添加可用时段</button>
                <button type="submit" class="fb-button fb-button-primary" :disabled="!windowsDirty">保存可用时段</button>
              </div>
            </fieldset>
          </form>
        </section>

        <details class="fp-panel" id="schedule-estimate">
          <summary>预计时长</summary>
          <p class="fp-caption">未填写时，整项任务按 25 分钟，微步骤按 10 分钟。填写任务估时后，未单独估时的待执行步骤会分配剩余时长。</p>
          <form class="schedule-estimate-form" @submit.prevent="saveEstimate">
            <fieldset class="schedule-fields" :disabled="submissionUncertain || busy || windowsDirty || localBlocks !== null || editingBlock">
              <label>估时对象
                <select v-model="estimateTarget" :disabled="estimateDirty && !!estimateTarget" required>
                  <option value="">选择任务或微步骤</option>
                  <option v-for="item in eligible" :key="refKey(item.ref)" :value="refKey(item.ref)">{{ item.label }}</option>
                </select>
              </label>
              <label>预计分钟数 <input v-model="estimateMinutes" type="number" min="1" max="720" :placeholder="String(estimateItem?.minutes || '')" @input="estimateDirty = true"></label>
              <button type="submit" class="fb-button fb-button-secondary" :disabled="!estimateItem || !estimateDirty">保存估时</button>
            </fieldset>
          </form>
        </details>
        <details class="fp-panel">
          <summary>站内提醒 · {{ reminderState.leadMinutes == null ? '设置' : reminderState.leadMinutes ? '提前 ' + reminderState.leadMinutes + ' 分钟' : '到点提醒' }}</summary>
          <p class="fp-caption">设置本账号已确认日程的提醒时间。打开 FocusBuddy 网页时会自动检查。</p>
          <label class="schedule-lead">提醒时间
            <select :value="reminderState.leadMinutes ?? ''" :disabled="!reminderState.available || reminderState.busy || reminderState.leadMinutes === null"
              @change="changeReminderLead">
              <option value="" disabled>等待读取设置</option>
              <option :value="0">到点提醒</option>
              <option v-for="minutes in [5, 10, 15]" :key="minutes" :value="minutes">提前 {{ minutes }} 分钟</option>
            </select>
          </label>
          <p v-if="reminderState.error || reminderState.readFailed" class="fp-caption" role="status">{{ reminderState.error || '暂时无法读取提醒设置，稍后自动重试。' }}</p>
        </details>

        <ScheduleIssues :key="date" :view="view" @windows="showWindows" />

      </aside>
    </div>
  </div>
</template>

<style scoped>
summary { cursor: pointer; font-weight: 600; font-size: 14px; }
.schedule-page { display: grid; gap: 16px; }
.schedule-page h2 { margin-block: 0 10px; }
.schedule-subhead { margin-top: 16px; }
.schedule-feedback-task { margin-top: 8px; font-size: 13px; }
.schedule-controls { margin-top: 0; align-items: end; }
.schedule-layout { display: grid; grid-template-columns: minmax(0, 1.35fr) minmax(320px, 0.85fr); gap: 24px; align-items: start; }
.schedule-main, .schedule-side { display: grid; gap: 24px; min-width: 0; }
.schedule-side > .fp-panel { padding: 20px 0 0; border-radius: 0; border: 0; border-top: 1px solid var(--fb-border); box-shadow: none; }
.schedule-side > .fp-panel:first-child { border: none; padding: 0; }
.schedule-fields { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 12px; margin-top: 14px; }
.schedule-window-row { margin-top: 14px; padding-top: 14px; border-top: 1px solid var(--fb-border); }
.schedule-block-form { margin-top: 16px; }
.schedule-estimate-form { margin-top: 12px; }
.schedule-page fieldset { padding: 0; border: 0; min-width: 0; }
.schedule-page label { display: grid; gap: 6px; min-width: 0; font-size: 12px; font-weight: 500; }
.schedule-lead { width: fit-content; margin-top: 12px; }
.schedule-page select { max-width: min(100%, 320px); }
.schedule-page input[type=number] { width: 120px; }
.schedule-diff { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 230px), 1fr)); gap: 16px; margin-top: 12px; }
@media (max-width: 1100px) {
  .schedule-layout { grid-template-columns: minmax(0, 1fr); }
  .schedule-side { display: none; }
  .schedule-side.open { display: grid; position: fixed; inset: 0 0 0 auto; width: min(92vw, 420px); overflow-y: auto; z-index: 1002; overscroll-behavior: contain; }
  .shade { position: fixed; inset: 0; background: #12253766; z-index: 1001; }
}
@media (min-width: 1101px) { .schedule-page .narrow { display: none; } }
.task-group { display: grid; gap: 6px; margin-top: 14px; overflow-wrap: anywhere; }
.task-group button { white-space: normal; text-align: left; justify-content: start; }
.task-group [draggable=true] { cursor: grab; }
.schedule-conflict { overflow-wrap: anywhere; }
.schedule-main > *, .schedule-side > * { min-width: 0; }
</style>
