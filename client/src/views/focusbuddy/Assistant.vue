<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { DRAFT_SHELF } from '../../composables/draftShelf.js'
import { LOCAL_OPTIONS } from '../../composables/localOptions.js'
import Workspace from './Workspace.vue'
import CompanionOrb from '../../components/focusbuddy/CompanionOrb.vue'
import { PanelRight, MessageCirclePlus, NotebookPen } from 'lucide-vue-next'
import { computed, nextTick, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { statusLabels, formatTaskDate } from '../../constants/focusbuddy.js'
import HistoryReference from '../../components/focusbuddy/HistoryReference.vue'
import ManualTask from '../../components/focusbuddy/ManualTask.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineInput from '../../components/focusbuddy/DeadlineInput.vue'
import { afterDeadline } from '../../constants/taskDeadlines.js'
import { claimWorkspaceAutoSend } from '../../composables/taskWorkspace.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { useFocusSession } from '../../composables/useFocusSession.js'
import { analyzeCandidateTime, summarizeStepEstimates } from '../../constants/candidateGuidance.js'
import { isActiveSession } from '../../constants/focusbuddy.js'
import { helpLabel, helpTarget } from '../../composables/taskHelp.js'
import api from '../../api/focusbuddy.js'

const shelf = inject(DRAFT_SHELF)
const local = inject(LOCAL_OPTIONS)
const route = useRoute()
const router = useRouter()
const debugMode = computed(() => route.query.debug === '1')
const workspace = useTaskWorkspace({ streamChat: true, assistantSession: true })
const state = workspace.state
const focusSession = useFocusSession()
const focus = focusSession.state
const activeSession = computed(() => isActiveSession(focus.session) && focus.synchronized && !focus.atDeadline ? focus.session : null)
const helping = computed(() => route.query.helpTask !== undefined)
const target = computed(() => helpTarget(route.query))
const helpTitle = ref('')
const helpError = ref('')
const helpPrompts = ['不知道从哪里开始', '这一步太大了，帮我拆小一点', '时间不够，我该先做什么？']
watch([target, () => state.user?.id], async ([value, owner], _, cleanup) => {
  helpTitle.value = ''
  helpError.value = ''
  if (!helping.value || !owner) return
  const controller = new AbortController()
  cleanup(() => controller.abort())
  try {
    if (value) {
      const task = await api.getTask(value.taskId, { signal: controller.signal })
      if (controller.signal.aborted) return
      helpTitle.value = helpLabel(task, value)
    }
    if (!helpTitle.value) helpError.value = '这项任务或步骤已不可用，请重新选择。'
  } catch {
    if (!controller.signal.aborted) helpError.value = '未能读取任务，请返回任务页重新选择。'
  }
}, { immediate: true })

function exitHelp() {
  const { helpTask, helpStep, helpSession, ...query } = route.query
  return router.replace({ query })
}

function sendMessage() {
  if (canSend.value) void workspace.sendChat({ context: helping.value ? target.value : undefined })
}
const canRecoverChat = import.meta.env?.DEV && import.meta.env.VITE_FOCUSBUDDY_AGENT_JOBS_ENABLED === 'true'
const canRegenerateSuggestion = computed(() => !!state.suggestionRequest || state.suggestionSettled)
const isPending = item => item?.status === 'pending' || item?.status === 'error'
const pendingItems = computed(() => state.candidateQueue.filter(isPending))
const activeItem = computed(() => state.candidateQueue.find(item => item.id === state.activeQueueId))
const replaceTargetItem = computed(() => state.replaceTargetId && !state.candidateDecision
  ? state.candidateQueue.find(item => item.id === state.replaceTargetId && isPending(item)) : null)
const independentCandidate = ref(false)
const activePath = computed(() => activeItem.value?.paths[activeItem.value.selectedPathIndex])
const checkedItems = computed(() => pendingItems.value.filter(item => item.checked))
const checkedCount = computed(() => checkedItems.value.length)
const guidance = computed(() => analyzeCandidateTime(state.draft, {
  userPrompt: activeItem.value?.userPrompt ?? '',
  suggestedTimeboxSeconds: activeItem.value?.suggestionMeta?.suggestedTimeboxSeconds
}))
const launchBusy = ref(false)
const activeConflictPrompt = ref(false)
const savedLaunchNotice = ref(null)
const editingTitle = ref(false)
const titleDraft = ref('')
const titleInput = ref(null)
const editingStepIndex = ref(null)
const stepDraft = ref('')
const editingEstimateIndex = ref(null)
const estimateDraft = ref('')
const estimateError = ref('')
const estimateInput = ref(null)
const stepMenuIndex = ref(null)
const stepDeadlineIndex = ref(null)
const bottomMenuOpen = ref(false)
const taskDeadlineOpen = ref(false)
const savedMoreOpen = ref(false)
const estimatePresets = [2, 5, 10, 15]

function closeAllMenus() {
  stepMenuIndex.value = null
  bottomMenuOpen.value = false
  savedMoreOpen.value = false
}

function resetInlineEditors() {
  editingTitle.value = false
  editingStepIndex.value = null
  editingEstimateIndex.value = null
  estimateError.value = ''
  stepDeadlineIndex.value = null
  taskDeadlineOpen.value = false
  closeAllMenus()
}

watch(() => [state.activeQueueId, activeItem.value?.selectedPathIndex], () => {
  activeConflictPrompt.value = false
  resetInlineEditors()
})
watch(() => state.user?.id, () => {
  savedLaunchNotice.value = null
  resetInlineEditors()
})
function onGlobalKeydown(event) {
  if (event.key === 'Escape' && (stepMenuIndex.value !== null || bottomMenuOpen.value || savedMoreOpen.value)) {
    closeAllMenus()
  }
}

onMounted(() => {
  window.addEventListener('click', closeAllMenus)
  window.addEventListener('keydown', onGlobalKeydown)
})
onBeforeUnmount(() => {
  window.removeEventListener('click', closeAllMenus)
  window.removeEventListener('keydown', onGlobalKeydown)
})

const stepEstimate = index => {
  const value = state.draft.stepEstimatedMinutes?.[index]
  return Number.isSafeInteger(value) && value >= 1 && value <= 720 ? value : null
}

async function startTitleEdit() {
  if (locked.value) return
  closeAllMenus()
  titleDraft.value = state.draft.title
  editingTitle.value = true
  await nextTick()
  titleInput.value?.focus()
  titleInput.value?.select()
}

function commitTitleEdit() {
  if (!editingTitle.value) return
  state.draft.title = titleDraft.value
  editingTitle.value = false
  workspace.persistAssistantSession()
}

function cancelTitleEdit() {
  editingTitle.value = false
  titleDraft.value = state.draft.title
}

function onTitleKeydown(event) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Enter') {
    event.preventDefault()
    commitTitleEdit()
  } else if (event.key === 'Escape') {
    event.preventDefault()
    cancelTitleEdit()
  }
}

async function startStepEdit(index) {
  if (locked.value) return
  closeAllMenus()
  stepDraft.value = state.draft.steps[index] ?? ''
  editingStepIndex.value = index
  await nextTick()
  const el = document.getElementById('task-step-' + index)
  el?.focus()
  if (el) sizeStep(el)
}

function commitStepEdit(index) {
  if (editingStepIndex.value !== index) return
  state.draft.steps[index] = stepDraft.value
  editingStepIndex.value = null
  workspace.persistAssistantSession()
}

function cancelStepEdit() {
  editingStepIndex.value = null
}

function onStepKeydown(event, index) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault()
    commitStepEdit(index)
  } else if (event.key === 'Escape') {
    event.preventDefault()
    cancelStepEdit()
  }
}

async function startEstimateEdit(index) {
  if (locked.value) return
  closeAllMenus()
  const current = stepEstimate(index)
  estimateDraft.value = current == null ? '' : String(current)
  estimateError.value = ''
  editingEstimateIndex.value = index
  await nextTick()
  const inputEl = Array.isArray(estimateInput.value) ? estimateInput.value[0] : estimateInput.value
  inputEl?.focus()
  inputEl?.select()
}

function commitEstimateEdit(index, explicitValue = undefined) {
  if (editingEstimateIndex.value !== index) return true
  const raw = explicitValue === undefined ? String(estimateDraft.value ?? '').trim() : explicitValue
  if (raw === '' || raw === null) {
    workspace.setDraftStepEstimate(index, null)
    estimateError.value = ''
    editingEstimateIndex.value = null
    return true
  }
  const num = Number(raw)
  if (!Number.isInteger(num) || num < 1 || num > 720) {
    estimateError.value = '请输入 1–720 的整数分钟'
    return false
  }
  workspace.setDraftStepEstimate(index, num)
  estimateError.value = ''
  editingEstimateIndex.value = null
  return true
}

function cancelEstimateEdit() {
  estimateError.value = ''
  editingEstimateIndex.value = null
}

function onEstimateKeydown(event, index) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Enter') {
    event.preventDefault()
    commitEstimateEdit(index)
  } else if (event.key === 'Escape') {
    event.preventDefault()
    cancelEstimateEdit()
  }
}

function toggleStepMenu(index) {
  bottomMenuOpen.value = false
  savedMoreOpen.value = false
  stepMenuIndex.value = stepMenuIndex.value === index ? null : index
}

function openStepDeadline(index) {
  stepMenuIndex.value = null
  stepDeadlineIndex.value = stepDeadlineIndex.value === index ? null : index
}

function clearStepDeadline(index) {
  stepMenuIndex.value = null
  workspace.setDraftStepDeadline(index, null)
  if (stepDeadlineIndex.value === index) stepDeadlineIndex.value = null
}

function removeStepFromMenu(index) {
  stepMenuIndex.value = null
  if (editingStepIndex.value === index) editingStepIndex.value = null
  if (editingEstimateIndex.value === index) editingEstimateIndex.value = null
  if (stepDeadlineIndex.value === index) stepDeadlineIndex.value = null
  workspace.removeStep(index)
}

async function onAddStep() {
  if (locked.value || state.draft.steps.length >= 5) return
  flushInlineEditors()
  workspace.addStep()
  const newIndex = state.draft.steps.length - 1
  await startStepEdit(newIndex)
}

function flushInlineEditors() {
  if (editingTitle.value) commitTitleEdit()
  if (editingStepIndex.value !== null) commitStepEdit(editingStepIndex.value)
  if (editingEstimateIndex.value !== null) {
    if (!commitEstimateEdit(editingEstimateIndex.value)) return false
  }
  return true
}

async function confirmTaskAction() {
  if (!flushInlineEditors()) return
  closeAllMenus()
  if (checkedCount.value > 1) {
    if (maySaveChecked.value) await workspace.confirmSelected()
  } else if (maySave.value) {
    await workspace.confirm()
  }
}

const savedCardTitle = computed(() => activeItem.value?.savedTask?.title || state.draft.title.trim() || '未命名任务')
const savedCardStepCount = computed(() => activeItem.value?.savedTask?.steps?.length ?? state.draft.steps.length)
const savedCardTotalMinutes = computed(() => {
  const savedSteps = activeItem.value?.savedTask?.steps
  if (Array.isArray(savedSteps) && savedSteps.length) {
    const summary = summarizeStepEstimates(savedSteps.map(step => step.estimatedMinutes ?? null), savedSteps.length)
    return summary.totalMinutes
  }
  return summarizeStepEstimates(state.draft.stepEstimatedMinutes, state.draft.steps.length).totalMinutes
})
const savedQueueCount = computed(() => state.candidateQueue.filter(item => item.status === 'saved').length)
const locked = computed(() => launchBusy.value || !state.user || !!state.busy || !!state.pending || state.recoveryError)
const maySave = computed(() => !launchBusy.value && !!state.user && !state.busy && state.online && !state.recoveryError && isPending(activeItem.value))
const maySaveChecked = computed(() => maySave.value && checkedCount.value > 0 && (!state.pending || activeItem.value.checked))
const confirmNewConversation = ref(false)
const empty = computed(() => !state.messages.length && !state.chatPreview)
// Keep the user's overview choice while the editor temporarily occupies the rail.
const overviewChoice = ref(null)
const panelOpen = ref(false)
const suggestion = ref(null)
const orbState = computed(() => helping.value ? 'helping' : (!activeSession.value && suggestion.value?.isBreak ? 'resting' : 'ready'))
const currentPlan = computed(() => suggestion.value?.scheduled === true)
const overview = computed(() => {
  if (!state.user || panelOpen.value) return false
  if (overviewChoice.value !== null) return overviewChoice.value
  return !!focus.pendingStart || (empty.value && !helping.value && !!(activeSession.value || currentPlan.value))
})
const compactOverview = computed(() => overviewChoice.value === null)
const showSuggestion = computed(() => empty.value && !helping.value && !panelOpen.value && !overview.value
  && !focus.pendingStart && !isActiveSession(focus.session) && focus.synchronized && suggestion.value)
watch(() => state.user?.id, () => {
  suggestion.value = null
  overviewChoice.value = null
})
async function toggleOverview() {
  overviewChoice.value = !overview.value
  panelOpen.value = false
  await nextTick()
  if (overview.value && window.matchMedia('(max-width: 1100px)').matches) {
    const rail = document.getElementById('today-overview')
    rail?.focus({ preventScroll: true })
    rail?.scrollIntoView({ block: 'start' })
  }
}
const editor = ref(null)
watch(panelOpen, async open => {
  if (!open) return
  await nextTick()
  if (window.matchMedia('(max-width: 1100px)').matches) editor.value?.focus()
})
const panelToggle = ref(null)
const descriptionInput = ref(null)
const canSend = computed(() => !locked.value && state.online && !!state.description.trim() && !(canRecoverChat && state.chatRetry)
  && (!helping.value || !!helpTitle.value))
const prompts = [
  '我只有两分钟', '这件事有点难开始', '帮我理理今天的事'
]
watch(() => state.candidateQueue.length, (length, previous = 0) => {
  independentCandidate.value = false
  if (length > previous) panelOpen.value = true
}, { immediate: true })
watch(() => state.pending, pending => {
  if (pending) panelOpen.value = true
}, { immediate: true })

function onToggleChatCandidate(requestId, pathIndex) {
  if (workspace.toggleChatCandidate(requestId, pathIndex)) panelOpen.value = true
}

const manual = ref(false)
const followUpError = ref('')
function followUp() {
  const { title, category, steps, deadlineAt, stepDeadlines } = state.draft
  const lines = [title, category, deadlineAt, ...steps.map((step, i) =>
    [i + 1 + '. ' + step, stepDeadlines?.[i]].filter(Boolean).join(' · '))]
  const prompt = [state.description, '请基于这版任务继续调整：', ...lines].filter(Boolean).join('\n')
  if (prompt.length > 2000) {
    followUpError.value = '原消息和当前方案合计超过 2000 字，请精简后再试。'
    return
  }
  followUpError.value = ''
  independentCandidate.value = false
  workspace.setReplaceTarget(activeItem.value?.id ?? null)
  panelOpen.value = false
  choosePrompt(prompt)
}

async function generateSuggestion(options) {
  if (!options.retry && !independentCandidate.value && !replaceTargetItem.value
      && (options.forceNew || activeItem.value?.source === 'suggestion'
      && activeItem.value.userPrompt === state.description.trim())) {
    workspace.setReplaceTarget(activeItem.value?.id ?? null)
  }
  await workspace.generate(options)
  panelOpen.value = !state.error
}

function makeIndependentCandidate() {
  independentCandidate.value = true
  workspace.clearCandidateDecision()
}

function choosePrompt(prompt) {
  state.description = prompt
  descriptionInput.value?.focus()
}

function sendWithShortcut(event) {
  if (event.isComposing || event.keyCode === 229 || event.shiftKey || event.altKey || !canSend.value) return
  if (!local.state.enter && !event.ctrlKey && !event.metaKey) return
  event.preventDefault()
  sendMessage()
}

function sizeStep(input) {
  input.style.height = 'auto'
  input.style.height = Math.min(input.scrollHeight + input.offsetHeight - input.clientHeight, 96) + 'px'
}
const vSizeStep = {
  mounted: sizeStep,
  updated(input, { value, oldValue }) { if (value !== oldValue) sizeStep(input) }
}
const queueStatus = {
  pending: '待确认', saving: '保存中', saved: '已保存', discarded: '已放弃', error: '保存失败'
}
const detailRoute = taskId => ({ name: 'focusbuddy-task', params: { taskId } })

let leftPage = false
onBeforeUnmount(() => { leftPage = true })

function launchDuration(item, firstStep = null) {
  const est = firstStep?.estimatedMinutes
  if (Number.isSafeInteger(est) && est >= 1) {
    if (est > 120) return { overLimitMinutes: est, durationSeconds: null }
    return { overLimitMinutes: null, durationSeconds: est * 60 }
  }
  const draftFirst = item?.paths?.[item.selectedPathIndex]?.draft?.stepEstimatedMinutes?.[0]
  if (Number.isSafeInteger(draftFirst) && draftFirst >= 1) {
    if (draftFirst > 120) return { overLimitMinutes: draftFirst, durationSeconds: null }
    return { overLimitMinutes: null, durationSeconds: draftFirst * 60 }
  }
  const seconds = item?.suggestionMeta?.suggestedTimeboxSeconds
  if (Number.isFinite(seconds)) {
    return { overLimitMinutes: null, durationSeconds: Math.max(60, Math.min(7200, Math.round(seconds))) }
  }
  return { overLimitMinutes: null, durationSeconds: (local?.state?.minutes || 15) * 60 }
}

async function startFocusFromSaved(item) {
  if (locked.value || !item?.savedTaskId) return
  closeAllMenus()
  const taskId = String(item.savedTaskId)
  if (focus.pendingStart) {
    if (String(focus.pendingStart.taskId) === taskId) {
      return retryLaunch({ savedId: taskId, task: item.savedTask, title: savedCardTitle.value }, false)
    }
    activeConflictPrompt.value = true
    return
  }
  if (isActiveSession(focus.session)) {
    if (String(focus.session.taskId) === taskId) {
      await router.push('/focusbuddy/focus')
      return
    }
    activeConflictPrompt.value = true
    return
  }
  activeConflictPrompt.value = false
  launchBusy.value = true
  try {
    const task = item.savedTask ?? await api.getTask(item.savedTaskId)
    if (leftPage || !state.user || !state.candidateQueue.some(entry => entry.savedTaskId === taskId)) return
    if (String(task?.id) !== taskId || !Array.isArray(task.steps)) {
      savedLaunchNotice.value = { savedId: taskId, title: savedCardTitle.value, reason: '任务详情暂不可用，请稍后重试。', direct: false }
      return
    }
    item.savedTask = task
    const firstStep = task.steps.filter(step => step.status === 'TODO').sort((a, b) => a.stepOrder - b.stepOrder)[0]
    const resolved = launchDuration(item, firstStep)
    if (resolved.overLimitMinutes != null) {
      await router.push({
        path: '/focusbuddy/focus',
        query: {
          taskId,
          ...(firstStep ? { stepId: String(firstStep.id) } : {}),
          minutes: String(resolved.overLimitMinutes)
        }
      })
      return
    }
    await launchSaved({ savedId: taskId, task, durationSeconds: resolved.durationSeconds, title: task.title }, false)
  } catch {
    if (!leftPage && state.user) {
      savedLaunchNotice.value = { savedId: taskId, title: savedCardTitle.value, reason: '暂时无法读取任务详情，请稍后重试。', direct: false }
    }
  } finally {
    launchBusy.value = false
  }
}

async function retryLaunch(saved, direct = false) {
  if (locked.value) return
  launchBusy.value = true
  try {
    await launchSaved(saved, direct)
  } finally {
    launchBusy.value = false
  }
}

async function launchSaved(saved, direct) {
  const taskId = String(saved.savedId)
  const current = () => !leftPage && state.user && state.candidateQueue.some(item => item.savedTaskId === taskId)
  const showNotice = reason => {
    if (!current()) return
    savedLaunchNotice.value = { ...saved, reason, direct }
    panelOpen.value = true
  }
  try {
    const pending = focus.pendingStart
    if (!direct && pending && String(pending.taskId) === taskId) {
      await focusSession.start()
    } else {
      const task = saved.task ?? await api.getTask(saved.savedId)
      if (!current()) return
      if (String(task?.id) !== taskId || !Array.isArray(task.steps)) {
        return showNotice('任务详情暂不可用，请稍后重试。')
      }
      const firstStep = task.steps.find(step => step.status === 'TODO')
      if (direct) {
        await router.push({ name: 'focusbuddy-task', params: { taskId },
          query: { mode: 'direct', ...(firstStep ? { stepId: String(firstStep.id) } : {}) } })
        return
      }
      if (!focus.pendingStart && !isActiveSession(focus.session)) {
        await focusSession.start({ taskId: Number(saved.savedId),
          ...(firstStep ? { stepId: firstStep.id } : {}), durationSeconds: saved.durationSeconds })
      }
    }
    if (!current()) return
    if (!focus.pendingStart && isActiveSession(focus.session) && String(focus.session.taskId) === taskId) {
      await router.push('/focusbuddy/focus')
      return
    }
    showNotice(focus.error || (focus.pendingStart ? '上次启动结果待确认。' :
      isActiveSession(focus.session) ? '已有其他专注进行中。' : '暂未确认启动结果，请稍后重试。'))
  } catch {
    showNotice((!direct && focus.error) || '暂时无法打开任务或确认启动结果，请重试。')
  }
}

// A history snapshot can predate edits in another entry of this tab.
// Re-enter through the identity guard without persisting the stale Vue state.
function restoreHistoryPage(event) {
  if (event.persisted && !state.storageWarning) window.location.reload()
}
window.addEventListener('pageshow', restoreHistoryPage)
onBeforeUnmount(() => window.removeEventListener('pageshow', restoreHistoryPage))

// Claim the entry before waiting for identity and session recovery.
const inboxOpen = ref(true)
const entry = globalThis.history?.state
let marker = claimWorkspaceAutoSend(entry) ? entry.workspaceEntryId : null
onBeforeUnmount(router.options.history.listen(() => { marker = null }))
watch([() => state.user, () => state.busy], ([user, busy]) => {
  if (busy) return
  const current = state.online && !state.error ? marker : null
  marker = null
  if (user && !state.recoveryError) void workspace.receiveWorkspaceMessages(current)
}, { immediate: true })

function startNewConversation() {
  if (workspace.resetConversation()) {
    if (helping.value) void exitHelp()
    savedLaunchNotice.value = null
    confirmNewConversation.value = false
    panelOpen.value = false
    followTail = true
  }
}

function requestNewConversation() {
  if (pendingItems.value.length || state.description.trim() || state.messages.length) confirmNewConversation.value = true
  else startNewConversation()
}

const conversation = ref(null)
const thinkingBody = ref(null)
let followTail = true
function trackScroll() {
  const log = conversation.value
  if (log) followTail = log.scrollHeight - log.scrollTop - log.clientHeight < 48
}
watch([
  () => state.chatPreview?.text, () => state.chatPreview?.stage?.stage,
  () => state.chatPreview?.thinkingSteps?.length, () => state.chatPreview?.thinkingSteps?.at(-1)?.text?.length
], () => {
  if (followTail && conversation.value) conversation.value.scrollTop = conversation.value.scrollHeight
}, { flush: 'post' })
watch([
  () => state.chatPreview?.thinkingOpen, () => state.chatPreview?.thinkingSteps?.length,
  () => state.chatPreview?.thinkingSteps?.at(-1)?.text?.length
], () => {
  if (state.chatPreview?.thinkingOpen && thinkingBody.value) thinkingBody.value.scrollTop = thinkingBody.value.scrollHeight
}, { flush: 'post' })
watch(() => state.messages.length, () => {
  const log = conversation.value
  if (!followTail || !log) return
  const last = state.messages.at(-1)
  const lastArticle = log.querySelector('[role="log"] > article:last-of-type')
  if (last?.role === 'assistant' && lastArticle && lastArticle.offsetHeight > log.clientHeight - 24) {
    log.scrollTop = Math.max(0, lastArticle.offsetTop - 12)
  } else {
    log.scrollTop = log.scrollHeight
  }
}, { flush: 'post' })

const stageLabels = {
  THINKING: '正在思考…',
  TOOL_CALLING: '正在查看你的任务信息…',
  OUTPUT_VALIDATING: '正在整理回复…',
  OUTPUT_REPAIRING: '正在整理回复…',
  FINALIZING: '正在整理回复…'
}
const dispositionLabels = {
  PASSED: '正常通过',
  CLEANED_PASSED: '格式清洗后通过',
  REPAIRED_PASSED: '纠偏后通过',
  PARTIALLY_SUCCEEDED: '部分成功',
  REJECTED: '已拒绝'
}

function previewStageLabel(stage) {
  if (!stage || !Object.hasOwn(stageLabels, stage.stage)) return ''
  const base = stage.stage === 'TOOL_CALLING' && state.chatPreview?.tools?.some(tool => tool.name === '任务候选')
    ? '正在构思拆分方案…' : stageLabels[stage.stage]
  return debugMode.value && stage.round > 1 ? `第 ${stage.round} 轮 · ${base}` : base
}

function formatDurationMs(ms) {
  return ms >= 1000 ? `${(ms / 1000).toFixed(2)}s` : `${ms}ms`
}

function formatTokenUsage(trace) {
  if (trace.totalTokens == null) return '未上报'
  if (trace.promptTokens != null && trace.completionTokens != null) {
    return `${trace.totalTokens}（输入 ${trace.promptTokens} / 输出 ${trace.completionTokens}）`
  }
  return String(trace.totalTokens)
}
</script>

<template>
  <div class="fp-page fp-assistant-page">
    <ManualTask v-if="manual && state.user" :owner="state.user.id" :description="state.description"
      @close="manual = false" @saved="router.push(detailRoute($event))" />
    <PageHeading>
      <div class="home-tools">
        <button class="fb-button" aria-label="新建对话" title="新建对话" :disabled="locked"
          :aria-expanded="confirmNewConversation" @click="requestNewConversation">
          <MessageCirclePlus :size="18" /><span>新建对话</span>
        </button>
        <button ref="panelToggle" class="fb-button" :aria-expanded="panelOpen"
          :title="panelOpen ? '收起草案' : '任务草案'" :aria-label="(panelOpen ? '收起草案' : '任务草案') + ' · ' + state.candidateQueue.length"
          @click="panelOpen = !panelOpen">
          <NotebookPen :size="18" /><span>{{ panelOpen ? '收起草案' : '任务草案' }}</span>
          <b v-if="state.candidateQueue.length">{{ state.candidateQueue.length }}</b>
        </button>
        <button class="fb-button" :aria-expanded="overview" :disabled="!state.user"
          :title="overview ? '收起概览' : '今日概览'" :aria-label="overview ? '收起概览' : '今日概览'" @click="toggleOverview">
          <PanelRight :size="18" /><span>{{ overview ? '收起概览' : '今日概览' }}</span>
        </button>
      </div>
    </PageHeading>
    <p v-if="focus.pendingStart && !overview" class="fp-inline-feedback" role="status">
      上次启动结果待确认。<RouterLink class="fb-link" to="/focusbuddy/focus">核对上次启动</RouterLink>
    </p>
    <div v-if="confirmNewConversation" class="fp-inline-feedback fp-new-conversation" role="group" aria-label="确认新建对话">
      <span>新建对话将清除本页的聊天记录和未保存草稿。</span>
      <div class="fp-header-actions">
        <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="startNewConversation">确认新建</button>
        <button class="fb-button" type="button" @click="confirmNewConversation = false">取消</button>
      </div>
    </div>
    <div class="fp-live-feedback" aria-live="polite">
      <p v-if="shelf.state.error" class="fp-inline-feedback is-error" role="alert">{{ shelf.state.error }}</p>
      <details v-if="shelf.state.enabled && shelf.state.rows.length && state.user?.id === shelf.owner" class="local-preview">
        <summary>预览本机草稿（{{ shelf.state.rows.length }}）</summary>
        <article v-for="row in shelf.state.rows" :key="row.version">
          <strong>{{ row.item.paths[row.item.selectedPathIndex].draft.title || '未命名任务' }}</strong>
          <p>{{ new Date(row.time).toLocaleString() }}</p>
          <ol><li v-for="(step, i) in row.item.paths[row.item.selectedPathIndex].draft.steps" :key="i">{{ step }}</li></ol>
          <div class="fp-actions">
            <button class="fb-button fb-button-secondary" :disabled="locked" @click="workspace.recoverDraft(row); panelOpen = true">使用本机版本</button>
            <button v-if="activeItem?.id === row.item.id && isPending(activeItem)" class="fb-button fb-button-secondary" :disabled="locked"
              @click="shelf.write(activeItem, row.version)">用当前编辑版替换本机版本</button>
          </div>
        </article>
      </details>
      <p v-if="!state.online" role="status">网络已断开。恢复连接后请手动重试。</p>
      <div v-if="state.error" id="assistant-error" class="fp-inline-feedback" role="alert">
        <span>{{ state.error }}</span>
        <button v-if="!state.busy && (!state.user || state.recoveryError)" class="fb-button fb-button-secondary" @click="workspace.open()">重新读取</button>
      </div>
      <p v-if="state.notice" role="status">{{ state.notice }}</p>
      <p v-if="state.batchSaveProgress" role="status">正在保存第 {{ state.batchSaveProgress.current }} / {{ state.batchSaveProgress.total }} 项任务…</p>
      <p v-else-if="state.busy" role="status">{{ state.busy === 'chatting' ? '正在生成 AI 回复…' : state.busy === 'generating' ? '正在生成候选步骤…' : state.busy === 'saving' ? '正在确认保存结果…' : '正在加载…' }}</p>
    </div>

    <div class="fp-assistant-grid" :class="{ 'has-panel': panelOpen, 'has-overview': overview }" :aria-busy="!!state.busy">
      <section class="fp-chat-pane" :class="{ 'is-empty': empty }" aria-label="助手对话">
        <div ref="conversation" class="fp-conversation" @scroll="trackScroll">
          <div v-if="empty" class="fp-chat-empty">
            <CompanionOrb :state="orbState" />
            <h1>{{ helping ? '哪一步让你停下来了？' : activeSession ? '要继续刚才的专注吗？' : '今天，想从哪里开始？' }}</h1>
            <RouterLink v-if="activeSession && !helping" class="fb-link" to="/focusbuddy/focus">{{ focus.task?.title || '返回专注' }} <WorkspaceIcon name="arrow" /></RouterLink>
            <p v-else>{{ helping ? '说说你试过什么，或是哪里不太确定。' : '不用想好整个计划，先说一句就好。' }}</p>
          </div>
          <div aria-label="对话记录" role="log" aria-live="polite" aria-relevant="additions">
            <article v-for="(entry, messageIndex) in state.messages" :key="messageIndex" class="fp-message" :class="{ 'fp-message-user': entry.role === 'user' }">
              <div class="fp-message-label"><WorkspaceIcon v-if="entry.role === 'user'" name="user" /><CompanionOrb v-else />{{ entry.role === 'user' ? '你' : 'AI 助手' }}<span v-if="entry.status === 'pending'"> · 等待答复</span><span v-if="entry.status === 'failed'"> · 未获得有效答复</span><span v-if="entry.status === 'cancelled'"> · 已取消</span></div>
              <details v-if="entry.role === 'assistant' && entry.thinking?.length" class="fp-thinking-details">
                <summary>查看思考过程</summary>
                <div class="fp-thinking-body">
                  <template v-for="(step, stepIndex) in entry.thinking" :key="stepIndex">
                    <div v-if="step.kind === 'thought'" class="fp-thinking-step"><span class="fp-thinking-step-label">{{ step.label }}</span><p class="fp-thinking-text">{{ step.text }}</p></div>
                    <p v-else class="fp-thinking-tool">{{ step.name }} · 已完成</p>
                  </template>
                </div>
              </details>
              <p v-if="!entry.evidence?.length" class="fp-message-text">{{ entry.text }}</p>
              <div v-for="(tool, toolIndex) in entry.tools" :key="tool.requestId ?? toolIndex" class="fp-quiet-note fp-tool-result" :class="{ 'fp-tool-error': tool.kind === 'error' }">
                <h3>{{ tool.savedTaskId || tool.kind === 'saved' ? '任务已保存' : tool.kind === 'candidate' ? '任务建议' : tool.kind === 'error' ? '未能完成此操作' : tool.name }}</h3><p v-if="!tool.savedTaskId">{{ tool.summary }}</p>
                <template v-if="tool.kind === 'saved'"><p>{{ statusLabels[tool.task.status] }} · {{ tool.task.stepCount }} 个步骤</p><RouterLink class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(tool.task.id) } }">查看已保存任务</RouterLink></template>
                <template v-else-if="tool.task"><p>{{ statusLabels[tool.task.status] }} · 步骤 {{ tool.task.completedStepCount }} / {{ tool.task.stepCount }}</p><p v-if="tool.session">专注 · {{ ({ RUNNING: '运行中', PAUSED: '已暂停', ENDED: '已结束', CANCELLED: '已取消' })[tool.session.status] }} · 读取时剩余 {{ tool.session.remainingSeconds }} 秒</p><p v-else>此任务暂无进行中的专注。</p><RouterLink class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(tool.task.id) } }">查看任务详情</RouterLink></template>
                <p v-for="(preference, index) in tool.preferences" :key="index">回复风格：{{ preference.value }}</p>
                <template v-if="tool.candidate">
                  <template v-if="tool.paths?.length > 1">
                    <strong>{{ tool.candidate.title }}</strong>
                    <p>先试试 {{ tool.paths[0].steps[0] }}</p>
                    <details><summary>比较并选择方案（{{ tool.paths.length }}）</summary>
                    <ul class="fp-chat-paths">
                      <li v-for="(path, pathIndex) in tool.paths" :key="pathIndex" class="fp-chat-path-row">
                        <label class="fp-chat-choice">
                          <input type="checkbox" :checked="!!path.savedTaskId || workspace.isChatCandidateSelected(tool.requestId, pathIndex)"
                            :disabled="locked || !state.online || !!path.savedTaskId || !!state.pending"
                            @change="onToggleChatCandidate(tool.requestId, pathIndex)" />
                          <span class="fp-chat-path-copy">
                            <span class="fb-badge">{{ path.label }}</span>
                            <span class="fp-path-approach">{{ path.approach }}</span>
                            <span class="fp-path-preview">{{ path.steps.join(' → ') }}</span>
                          </span>
                        </label>
                        <div v-if="path.savedTaskId" class="fp-chat-path-actions">
                          <span class="fb-badge fb-badge-success">已保存</span>
                          <RouterLink class="fb-link" :to="detailRoute(path.savedTaskId)">查看任务详情</RouterLink>
                        </div>
                      </li>
                    </ul>
                    </details>
                  </template>
                  <div v-else class="fp-chat-single">
                    <label class="fp-chat-choice">
                      <input type="checkbox" :checked="!!tool.savedTaskId || workspace.isChatCandidateSelected(tool.requestId)"
                        :disabled="locked || !state.online || !!tool.savedTaskId || !!state.pending"
                        @change="onToggleChatCandidate(tool.requestId)" />
                      <strong>{{ tool.paths?.[0]?.title || tool.candidate.title }}</strong>
                      <span v-if="!tool.savedTaskId">勾选编辑</span>
                    </label>
                    <p>第一步 · {{ (tool.paths?.[0]?.steps || tool.candidate.steps)[0] }}</p>
                    <details><summary>查看全部步骤</summary>
                      <ol class="fp-candidate-steps"><li v-for="(step, index) in tool.paths?.[0]?.steps || tool.candidate.steps" :key="index">{{ step }}</li></ol>
                    </details>
                    <div v-if="tool.savedTaskId" class="fp-chat-path-actions">
                      <span class="fb-badge fb-badge-success">已保存</span>
                      <RouterLink class="fb-link" :to="detailRoute(tool.savedTaskId)">查看任务详情</RouterLink>
                    </div>
                  </div>
                  <p v-if="tool.candidate.category">类别：{{ tool.candidate.category }}</p>
                </template>
              </div>
              <p v-if="entry.summaryFailure" class="fp-caption">总结未完成 · {{ entry.summaryFailure }}</p>
              <section v-if="entry.evidence?.length" class="fp-quiet-note" aria-label="相关历史记录">
                <h3>相关历史记录</h3>
                <p>来自你的行动自述，仅代表当次反馈。核对当前任务状态后可重试，未启动记录还可补排。</p>
                <HistoryReference v-for="record in entry.evidence" :key="record.eventId" :record="record" :owner="state.user?.id" />
              </section>
              <details v-if="debugMode && entry.role === 'assistant' && entry.trace" class="fp-trace-summary">
                <summary class="fp-caption">
                  执行摘要 · 耗时 {{ formatDurationMs(entry.trace.totalMs) }}
                  <template v-if="entry.trace.firstRoundModelTtftMs != null"> · 首轮 TTFT {{ formatDurationMs(entry.trace.firstRoundModelTtftMs) }}</template>
                  · 处置状态 {{ dispositionLabels[entry.trace.disposition] }}
                </summary>
                <p class="fp-caption fp-trace-details">
                  耗时 {{ formatDurationMs(entry.trace.totalMs) }}
                  <template v-if="entry.trace.firstRoundModelTtftMs != null"> · 首轮模型 TTFT {{ formatDurationMs(entry.trace.firstRoundModelTtftMs) }}</template>
                  · 模型轮次 {{ entry.trace.modelRounds }} · 工具调用 {{ entry.trace.toolCalls }}
                  <template v-if="entry.trace.repairAttempts > 0"> · 纠偏次数 {{ entry.trace.repairAttempts }}</template>
                  <template v-if="entry.trace.formatCleaned"> · 已清洗围栏</template>
                  · Token {{ formatTokenUsage(entry.trace) }} · 处置状态 {{ dispositionLabels[entry.trace.disposition] }}
                </p>
              </details>
            </article>
          </div>
          <article v-if="state.chatPreview" class="fp-message" aria-label="生成预览" aria-live="off">
            <div class="fp-message-label"><CompanionOrb />AI 助手 · 正在生成</div>
            <div v-if="state.chatPreview.stage || state.chatPreview.thinkingSteps.length" class="fp-thinking-panel">
              <button type="button" class="fp-thinking-toggle" :aria-expanded="state.chatPreview.thinkingOpen" @click="workspace.togglePreviewThinking()">
                <span>{{ state.chatPreview.text ? '已思考 · 查看思考过程' : (previewStageLabel(state.chatPreview.stage) || '正在思考…') }}</span>
                <span>{{ state.chatPreview.thinkingOpen ? '收起' : '展开' }}</span>
              </button>
              <div v-show="state.chatPreview.thinkingOpen && state.chatPreview.thinkingSteps.length" ref="thinkingBody" class="fp-thinking-body">
                <template v-for="(step, idx) in state.chatPreview.thinkingSteps" :key="idx">
                  <div v-if="step.kind === 'thought'" class="fp-thinking-step"><span class="fp-thinking-step-label">{{ step.label }}</span><p class="fp-thinking-text">{{ step.text }}</p></div>
                  <p v-else class="fp-thinking-tool">{{ step.name }} · {{ step.phase === 'running' ? '进行中…' : '已完成' }}</p>
                </template>
              </div>
            </div>
            <p v-if="state.chatPreview.text" class="fp-message-text">{{ state.chatPreview.text }}</p>
          </article>
        </div>
        <p v-if="state.storageWarning" class="fp-inline-feedback is-error" role="alert">{{ state.storageWarning }}</p>
        <section v-if="state.inbox.length" class="fp-quiet-note fp-inbox-panel" aria-label="暂存消息">
          <button type="button" class="fb-button fb-button-secondary" :aria-expanded="inboxOpen" @click="inboxOpen = !inboxOpen">
            {{ inboxOpen ? '保留输入框原稿，收起暂存消息' : '查看暂存消息' }}（{{ state.inbox.length }}）
          </button>
          <div v-for="(entry, index) in state.inbox" v-show="inboxOpen" :key="entry.id" class="fp-inbox-item">
            <p class="fp-inbox-copy">{{ entry.message }}</p>
            <div class="fp-actions">
              <button class="fb-button fb-button-secondary" :disabled="locked" @click="workspace.useInboxMessage(index, false)">换入输入框并暂存原稿</button>
              <button class="fb-button fb-button-secondary" :disabled="locked || !state.online || !!state.chatRetry"
                @click="workspace.useInboxMessage(index, true)">发送这段并保留原稿</button>
            </div>
          </div>
        </section>
        <form id="composer" class="fp-chat-form" @submit.prevent="sendMessage">
          <div v-if="helping" class="fp-quiet-note" role="status">
            <strong>{{ helpTitle || helpError || '正在读取任务…' }}</strong>
            <div class="fp-actions">
              <RouterLink v-if="target?.sessionId" class="fb-link" to="/focusbuddy/focus">返回专注</RouterLink>
              <RouterLink v-else-if="target" class="fb-link" :to="detailRoute(target.taskId)">返回任务</RouterLink>
              <button type="button" class="fb-link" :disabled="!!state.busy" @click="exitHelp">退出求助</button>
            </div>
          </div>
          <div v-if="replaceTargetItem" class="fp-quiet-note follow-up-target" role="status">
            <span>正在基于「{{ replaceTargetItem.paths[replaceTargetItem.selectedPathIndex].draft.title || '当前候选' }}」继续调整 · 生成新版后可选择替换或并存</span>
            <button type="button" class="fb-link" :disabled="locked" @click="makeIndependentCandidate">改为独立新候选</button>
          </div>
          <label class="fb-sr-only" for="task-description">{{ helping ? '说说具体卡在哪里' : '消息或任务描述' }}</label>
          <textarea id="task-description" ref="descriptionInput" v-model="state.description" maxlength="2000" rows="2" :disabled="locked"
            :placeholder="helping ? '例如：我看懂了数据，但不知道怎么解释差异' : '比如，明天要做分享，但我还没开始准备…'" aria-describedby="description-help assistant-error"
            @keydown.enter="sendWithShortcut" />
          <div class="fp-actions">
            <button class="fb-button fb-button-primary" :disabled="!canSend" type="submit">{{ state.busy === 'chatting' ? '正在生成…' : '发送消息' }}<WorkspaceIcon name="arrow" /></button>
            <button v-if="state.busy === 'chatting'" class="fb-button fb-button-secondary" type="button" @click="workspace.cancelChat()">取消生成</button>
            <button v-if="!helping" class="fb-button fb-button-secondary" :disabled="locked || !state.online || !state.description.trim()" type="button" @click="generateSuggestion({ forceNew: canRegenerateSuggestion })">快速拆步骤</button>
            <button type="button" class="fb-button" :disabled="locked" @click="manual = true"><WorkspaceIcon name="plus" />手动创建</button>
            <button v-if="state.suggestionRequest && !state.busy" class="fb-button fb-button-secondary" :disabled="locked || !state.online" type="button" @click="generateSuggestion({ retry: true })">查询或重试这次生成</button>
            <button v-if="state.chatRetry && !state.busy" class="fb-button fb-button-secondary" :disabled="locked || !state.online" type="button" @click="workspace.sendChat({ retry: true })">{{ canRecoverChat ? '查询或重试这次对话' : '重试上条消息' }}</button>
          </div>
          <p v-if="state.chatRetry && !state.busy" class="fp-live-help">可手动重试上条消息，候选任务仍需确认保存。</p>
        </form>
        <div class="home-hints">
          <p id="description-help" class="fp-live-help">{{ local.state.enter ? 'Enter 发送，Shift + Enter 换行' : 'Ctrl / ⌘ + Enter 发送' }} · {{ helping ? '发送时会结合任务和步骤内容，仅提供建议，不改动进度或计时' : '任务草案需确认后保存' }}</p>
          <template v-if="!helping">
          <RouterLink v-if="activeSession" class="fb-link"
            :to="{ query: { helpTask: String(activeSession.taskId), helpSession: String(activeSession.id),
              ...(activeSession.stepId ? { helpStep: String(activeSession.stepId) } : {}) } }">我卡在当前专注任务了</RouterLink>
          <RouterLink v-else class="fb-link" to="/focusbuddy/tasks">选择已有任务求助</RouterLink>
          </template>
        </div>
        <RouterLink v-if="showSuggestion" class="home-suggestion" :to="suggestion.to" :title="suggestion.title">
          <WorkspaceIcon name="spark" />
          <span>{{ currentPlan ? '当前安排' : '下一步建议' }}</span>
          <strong>{{ suggestion.title }}</strong>
          <WorkspaceIcon name="arrow" />
        </RouterLink>
        <div v-else-if="empty && !state.description.trim() && !activeSession && !currentPlan" class="fp-prompt-chips">
          <button v-for="prompt in (helping ? helpPrompts : prompts)" :key="prompt" type="button" :disabled="locked"
            @click="choosePrompt(prompt)">{{ prompt }}</button>
        </div>
      </section>

      <Workspace v-if="state.user" v-show="overview" :key="state.user.id" :owner="state.user.id"
        :compact="compactOverview" :visible="overview" :saved-count="savedQueueCount" @suggestion="suggestion = $event" @expand="overviewChoice = true" />
      <div v-if="panelOpen" ref="editor" tabindex="-1" class="fp-assistant-tasks">
        <section class="fp-panel fp-candidate-queue" aria-labelledby="queue-heading">
          <div class="fp-panel-heading fp-queue-heading">
            <div>
              <h2 id="queue-heading">待确认任务</h2>
              <p class="fp-muted" role="status">已勾选 {{ checkedCount }} / 待确认 {{ pendingItems.length }}</p>
            </div>
            <div class="fp-header-actions">
              <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="workspace.addManualQueueItem()">新增草案</button>
              <button class="fb-button fb-button-secondary" type="button" @click="panelOpen = false; panelToggle?.focus()">收起</button>
              <RouterLink v-if="savedQueueCount" class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-tasks' }">前往我的任务</RouterLink>
            </div>
          </div>
          <ul v-if="state.candidateQueue.length" class="fp-queue-list">
            <li v-for="item in state.candidateQueue" :key="item.id" class="fp-queue-item"
              :class="{ 'is-selected': item.id === state.activeQueueId }">
              <label v-if="isPending(item)" class="fp-queue-check">
                <input type="checkbox" :checked="item.checked" :disabled="locked" @change="workspace.toggleQueueChecked(item.id)" />
                <span class="fb-sr-only">勾选 {{ item.paths[item.selectedPathIndex].draft.title.trim() || '未命名任务' }}</span>
              </label>
              <button class="fp-queue-select" type="button" :disabled="locked" :aria-pressed="item.id === state.activeQueueId"
                aria-controls="focused-task-editor" @click="workspace.selectQueueItem(item.id)">
                <strong>{{ item.paths[item.selectedPathIndex].draft.title.trim() || '未命名任务' }}</strong>
                <span class="fp-queue-meta">
                  <span v-if="item.paths[item.selectedPathIndex].label" class="fb-badge">{{ item.paths[item.selectedPathIndex].label }}</span>
                  <span>{{ item.paths[item.selectedPathIndex].draft.steps.length }} 步</span>
                </span>
              </button>
              <div class="fp-queue-state">
                <span class="fb-badge" :class="'fp-queue-status-' + item.status">{{ queueStatus[item.status] }}</span>
                <RouterLink v-if="item.savedTaskId" class="fb-link" :to="detailRoute(item.savedTaskId)" aria-label="查看已保存任务详情">查看</RouterLink>
              </div>
            </li>
          </ul>
          <p v-else class="fp-caption">发送消息生成候选，或手动新增任务。</p>
        </section>

        <section id="focused-task-editor" class="fp-panel fp-draft" aria-labelledby="candidate-heading">
          <div class="fp-panel-heading"><h2 id="candidate-heading">任务确认</h2><span v-if="state.pending" class="fb-badge">保存结果待确认</span></div>
          <div v-if="state.candidateDecision" class="home-guidance" role="status">
            <strong>新版「{{ state.candidateDecision.incomingTitle }}」要替换「{{ state.candidateDecision.targetTitle }}」吗？</strong>
            <p>替换只会取消勾选旧稿，手动编辑仍会保留。</p>
            <div class="fp-actions">
              <button type="button" class="fb-button fb-button-secondary" :disabled="locked"
                @click="workspace.applyReplaceCandidate(state.candidateDecision.incomingId, state.candidateDecision.targetId)">替换原候选（保留旧稿编辑）</button>
              <button type="button" class="fb-button" :disabled="locked" @click="workspace.keepBothCandidates()">保留两版并存</button>
            </div>
          </div>
          <div v-if="savedLaunchNotice" class="home-guidance" role="status">
            <strong>{{ savedLaunchNotice.direct ? '任务已保存，暂未打开' : '任务已保存，专注尚未启动' }}</strong>
            <p>{{ savedLaunchNotice.title }} · {{ savedLaunchNotice.reason }}</p>
            <div class="fp-actions">
              <button v-if="!savedLaunchNotice.direct" type="button" class="fb-button fb-button-primary"
                :disabled="locked || !!focus.busy || (!!focus.pendingStart && String(focus.pendingStart.taskId) !== String(savedLaunchNotice.savedId))"
                @click="retryLaunch(savedLaunchNotice)">继续启动专注</button>
              <RouterLink v-if="isActiveSession(focus.session)" class="fb-link" to="/focusbuddy/focus">返回当前专注</RouterLink>
              <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="retryLaunch(savedLaunchNotice, true)">直接做（不计时）</button>
              <RouterLink class="fb-link" :to="detailRoute(savedLaunchNotice.savedId)">查看任务详情</RouterLink>
            </div>
          </div>
          <div v-if="state.batchSavedResult && state.batchSavedResult.items?.length > 1" class="fp-result-card">
            <div class="fp-result-status">
              <WorkspaceIcon name="checkCircle" />
              <span>已保存 {{ state.batchSavedResult.items.length }} 个任务</span>
            </div>
            <ul class="fp-batch-saved-list">
              <li v-for="savedItem in state.batchSavedResult.items" :key="savedItem.id">
                <strong>{{ savedItem.title }}</strong>
                <span class="fp-result-meta">
                  {{ savedItem.stepCount }} 个步骤<template v-if="savedItem.totalMinutes != null"> · 预计 {{ savedItem.totalMinutes }} 分钟</template>
                </span>
              </li>
            </ul>
            <RouterLink class="fb-button fb-button-primary fp-result-cta" :to="{
              name: 'focusbuddy-schedule',
              query: {
                taskId: state.batchSavedResult.items[0].id,
                taskIds: state.batchSavedResult.items.map(entry => entry.id).join(',')
              }
            }">
              <WorkspaceIcon name="calendar" />
              <span>加入今日计划</span>
            </RouterLink>
            <div class="fp-result-footer">
              <RouterLink class="fp-result-schedule-link" :to="{ name: 'focusbuddy-tasks' }">前往我的任务</RouterLink>
              <button v-if="pendingItems.length" type="button" class="fp-result-next-link" :disabled="locked"
                @click="workspace.selectQueueItem(pendingItems[0].id)">继续处理剩余待确认（{{ pendingItems.length }}）</button>
            </div>
          </div>
          <p v-else-if="!activeItem" class="fp-caption">从队列选择一项任务开始编辑。</p>
          <div v-else-if="activeItem.status === 'saved'" class="fp-result-card">
            <div class="fp-result-status">
              <WorkspaceIcon name="checkCircle" />
              <span>任务已保存</span>
            </div>
            <h3 class="fp-result-title">{{ savedCardTitle }}</h3>
            <p class="fp-result-meta">
              {{ savedCardStepCount }} 个步骤<template v-if="savedCardTotalMinutes != null"> · 预计 {{ savedCardTotalMinutes }} 分钟</template>
            </p>
            <div v-if="activeConflictPrompt" class="home-guidance" role="status">
              <strong>{{ focus.pendingStart ? '上次启动结果待确认，暂未开始新专注。' : '已有其他专注进行中，当前任务已保存。' }}</strong>
              <div class="fp-actions">
                <RouterLink class="fb-link" to="/focusbuddy/focus">返回当前专注</RouterLink>
              </div>
            </div>
            <button type="button" class="fb-button fb-button-primary fp-result-cta" :disabled="locked"
              @click="startFocusFromSaved(activeItem)">
              <WorkspaceIcon name="play" />
              <span>开始专注</span>
            </button>
            <div class="fp-result-footer">
              <RouterLink class="fp-result-schedule-link" :to="{ name: 'focusbuddy-schedule', query: { taskId: activeItem.savedTaskId } }">
                <WorkspaceIcon name="calendar" />
                <span>加入今日计划</span>
              </RouterLink>
              <div class="fp-menu-anchor">
                <button type="button" class="fp-result-more-btn" :disabled="locked" aria-haspopup="menu"
                  :aria-expanded="savedMoreOpen" @click.stop="savedMoreOpen = !savedMoreOpen">
                  <span>更多</span>
                  <WorkspaceIcon name="more" />
                </button>
                <div v-if="savedMoreOpen" class="fp-popover-menu" role="menu" @click.stop>
                  <button type="button" role="menuitem" :disabled="locked"
                    @click="savedMoreOpen = false; retryLaunch({ savedId: activeItem.savedTaskId, task: activeItem.savedTask, title: savedCardTitle }, true)">直接做（不计时）</button>
                  <RouterLink role="menuitem" :to="detailRoute(activeItem.savedTaskId)" @click="savedMoreOpen = false">查看任务详情</RouterLink>
                </div>
              </div>
            </div>
            <button v-if="pendingItems.length" type="button" class="fp-result-next-btn" :disabled="locked"
              @click="workspace.selectQueueItem(pendingItems[0].id)">还有 {{ pendingItems.length }} 个待确认任务 · 继续处理下一项</button>
          </div>
          <template v-else-if="activeItem.status === 'discarded'">
            <h3 class="fp-detail-title">{{ state.draft.title.trim() || '未命名任务' }}</h3>
            <div class="fp-actions">
              <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="workspace.restoreQueueItem(activeItem.id)">恢复编辑</button>
            </div>
          </template>
          <form v-else class="fp-confirm-form" @submit.prevent="confirmTaskAction">
            <p v-if="followUpError" class="fp-inline-feedback is-error" role="alert">{{ followUpError }}</p>
            <div v-if="activeItem.paths.length > 1" class="fp-path-switcher" role="radiogroup"
              aria-labelledby="path-switcher-label" aria-describedby="assistant-path-approach">
              <h3 id="path-switcher-label">完成路径</h3>
              <div class="fp-path-options">
                <label v-for="(path, index) in activeItem.paths" :key="index" class="fp-path-option"
                  :class="{ 'is-selected': index === activeItem.selectedPathIndex }">
                  <input type="radio" name="assistant-completion-path" :checked="index === activeItem.selectedPathIndex"
                    :disabled="locked" @change="workspace.selectQueuePath(activeItem.id, index)" />
                  <span>{{ path.label }}</span>
                </label>
              </div>
              <p id="assistant-path-approach" class="fp-path-approach" aria-live="polite">{{ activePath.approach }}</p>
            </div>
            <div v-else-if="activePath.label || activePath.approach" class="fp-path-banner">
              <span v-if="activePath.label" class="fb-badge">{{ activePath.label }}</span>
              <p v-if="activePath.approach" class="fp-path-approach">{{ activePath.approach }}</p>
            </div>
            <fieldset :disabled="locked">
              <div class="fp-confirm-header">
                <span v-if="state.draft.category" class="fb-badge fp-category-pill">{{ state.draft.category }}</span>
                <div v-if="editingTitle" class="fp-title-edit">
                  <input id="task-title" ref="titleInput" v-model="titleDraft" maxlength="200" aria-label="任务名称"
                    aria-describedby="assistant-error" @keydown="onTitleKeydown" @blur="commitTitleEdit" />
                </div>
                <button v-else type="button" class="fp-title-trigger" :disabled="locked"
                  :aria-label="'编辑任务名称：' + (state.draft.title.trim() || '未命名任务')" @click="startTitleEdit">
                  <span class="fp-title-text">{{ state.draft.title.trim() || '未命名任务' }}</span>
                  <WorkspaceIcon name="edit" />
                </button>
                <div v-if="state.draft.deadlineAt && !taskDeadlineOpen" class="fp-deadline-summary">
                  <button type="button" class="fp-step-deadline-tag" :disabled="locked" @click="taskDeadlineOpen = true">
                    任务截止：{{ formatTaskDate(state.draft.deadlineAt) }}
                  </button>
                </div>
                <div v-if="taskDeadlineOpen" class="fp-inline-deadline">
                  <DeadlineInput compact v-model="state.draft.deadlineAt" :disabled="locked" label="任务截止时间（可选）" />
                  <button type="button" class="fb-button fb-button-secondary fp-small-button" @click="taskDeadlineOpen = false">完成</button>
                </div>
              </div>

              <div class="fp-panel-heading fp-steps-heading">
                <span>微步骤 {{ state.draft.steps.length }}/5</span>
                <button class="fb-button fp-small-button" :disabled="locked || state.draft.steps.length >= 5" type="button" @click="onAddStep">
                  <WorkspaceIcon name="plus" />添加
                </button>
              </div>
              <ol class="fp-step-rows">
                <li v-for="(step, index) in state.draft.steps" :key="index" class="fp-step-item">
                  <div class="fp-step-line">
                    <span class="fp-step-num" aria-hidden="true">{{ index + 1 }}</span>
                    <div class="fp-step-body">
                      <textarea v-if="editingStepIndex === index" :id="'task-step-' + index" v-model="stepDraft"
                        v-size-step="stepDraft" maxlength="500" rows="1" class="fp-step-inline-input"
                        :aria-label="'编辑第 ' + (index + 1) + ' 步'" aria-describedby="assistant-error"
                        @focus="sizeStep($event.target)" @keydown="onStepKeydown($event, index)" @blur="commitStepEdit(index)" />
                      <button v-else type="button" class="fp-step-text-btn" :disabled="locked"
                        :aria-label="'第 ' + (index + 1) + ' 步：' + (step || '待填写') + '，点击编辑'"
                        @click="startStepEdit(index)">
                        <span class="fp-step-text" :class="{ 'is-placeholder': !step.trim() }">{{ step || '点击输入微步骤…' }}</span>
                      </button>
                      <button v-if="state.draft.stepDeadlines?.[index] && stepDeadlineIndex !== index" type="button"
                        class="fp-step-deadline-tag" :disabled="locked" @click="openStepDeadline(index)">
                        截止：{{ formatTaskDate(state.draft.stepDeadlines[index]) }}
                      </button>
                    </div>
                    <div class="fp-step-controls">
                      <button type="button" class="fp-time-pill" :class="{ 'is-unset': stepEstimate(index) == null }"
                        :disabled="locked"
                        :aria-label="'第 ' + (index + 1) + ' 步推荐用时 ' + (stepEstimate(index) != null ? stepEstimate(index) + ' 分钟，点击修改' : '未设置，点击设置')"
                        @click="startEstimateEdit(index)">
                        {{ stepEstimate(index) != null ? stepEstimate(index) + ' 分钟' : '设时间' }}
                      </button>
                      <div class="fp-menu-anchor">
                        <button type="button" class="fb-icon-button fp-more-trigger" :disabled="locked"
                          :aria-label="'第 ' + (index + 1) + ' 步更多操作'" aria-haspopup="menu"
                          :aria-expanded="stepMenuIndex === index" @click.stop="toggleStepMenu(index)">
                          <WorkspaceIcon name="more" />
                        </button>
                        <div v-if="stepMenuIndex === index" class="fp-popover-menu" role="menu" @click.stop>
                          <button type="button" role="menuitem" :disabled="locked" @click="openStepDeadline(index)">
                            {{ state.draft.stepDeadlines?.[index] ? '修改截止时间' : '设置截止时间' }}
                          </button>
                          <button v-if="state.draft.stepDeadlines?.[index]" type="button" role="menuitem" :disabled="locked"
                            @click="clearStepDeadline(index)">清除截止时间</button>
                          <button type="button" role="menuitem" class="is-danger" :disabled="locked || state.draft.steps.length <= 2"
                            @click="removeStepFromMenu(index)">删除步骤</button>
                        </div>
                      </div>
                    </div>
                  </div>
                  <div v-if="editingEstimateIndex === index" class="fp-estimate-editor">
                    <div class="fp-estimate-input-row">
                      <input ref="estimateInput" v-model="estimateDraft" type="number" min="1" max="720" step="1"
                        inputmode="numeric" class="fp-estimate-input"
                        :aria-label="'第 ' + (index + 1) + ' 步推荐分钟数（1–720）'"
                        @keydown="onEstimateKeydown($event, index)" />
                      <span>分钟</span>
                      <button type="button" class="fb-button fb-button-secondary fp-small-button"
                        @mousedown.prevent @click="commitEstimateEdit(index)">确定</button>
                      <button type="button" class="fb-button fp-small-button"
                        @mousedown.prevent @click="cancelEstimateEdit">取消</button>
                    </div>
                    <div class="fp-estimate-presets">
                      <button v-for="presetMin in estimatePresets" :key="presetMin" type="button" class="fp-preset-chip"
                        @mousedown.prevent @click="commitEstimateEdit(index, presetMin)">{{ presetMin }} 分钟</button>
                      <button v-if="stepEstimate(index) != null" type="button" class="fp-preset-chip"
                        @mousedown.prevent @click="commitEstimateEdit(index, null)">清除</button>
                    </div>
                    <p v-if="estimateError" class="fp-alert-text" role="alert">{{ estimateError }}</p>
                  </div>
                  <div v-if="stepDeadlineIndex === index" class="fp-inline-deadline">
                    <DeadlineInput compact :model-value="state.draft.stepDeadlines?.[index]" :disabled="locked"
                      :label="'第 ' + (index + 1) + ' 步截止时间（可选）'"
                      @update:model-value="workspace.setDraftStepDeadline(index, $event)" />
                    <button type="button" class="fb-button fb-button-secondary fp-small-button" @click="stepDeadlineIndex = null">完成</button>
                  </div>
                  <p v-if="afterDeadline(state.draft.stepDeadlines?.[index], state.draft.deadlineAt)" class="fp-caption fp-step-hint">
                    此步骤晚于任务截止时间，仍可保存。
                  </p>
                </li>
              </ol>
            </fieldset>
            <p v-if="activeItem.error && activeItem.error !== state.error" class="fp-live-help">{{ activeItem.error }}</p>
            <p v-if="state.pending" class="fp-live-help">上次保存结果待确认，可以用原内容重试。</p>
            <p v-if="guidance.conflictWarning" class="fp-inline-feedback" role="status">{{ guidance.conflictWarning }}</p>
            <div class="fp-confirm-bar">
              <button class="fb-button fb-button-primary fp-confirm-cta"
                :disabled="checkedCount > 1 ? !maySaveChecked : !maySave" type="submit">
                {{ state.busy === 'saving'
                  ? (state.batchSaveProgress ? `正在保存 (${state.batchSaveProgress.current}/${state.batchSaveProgress.total})…` : '正在保存…')
                  : checkedCount > 1 ? `确认 ${checkedCount} 个任务` : (state.pending ? '重试确认任务' : '确认任务') }}
              </button>
              <div class="fp-menu-anchor">
                <button type="button" class="fb-button fb-button-secondary fp-bottom-more-btn" :disabled="locked"
                  aria-label="更多任务操作" aria-haspopup="menu" :aria-expanded="bottomMenuOpen"
                  @click.stop="stepMenuIndex = null; bottomMenuOpen = !bottomMenuOpen">
                  <WorkspaceIcon name="more" />
                </button>
                <div v-if="bottomMenuOpen" class="fp-popover-menu fp-popover-up" role="menu" @click.stop>
                  <button type="button" role="menuitem" :disabled="locked"
                    @click="bottomMenuOpen = false; taskDeadlineOpen = !taskDeadlineOpen">
                    {{ state.draft.deadlineAt ? '修改任务截止时间' : '设置任务截止时间' }}
                  </button>
                  <button v-if="state.draft.deadlineAt" type="button" role="menuitem" :disabled="locked"
                    @click="bottomMenuOpen = false; state.draft.deadlineAt = null; workspace.persistAssistantSession()">清除任务截止时间</button>
                  <button type="button" role="menuitem" :disabled="locked" @click="bottomMenuOpen = false; followUp()">基于这版追问</button>
                  <button type="button" role="menuitem" class="is-danger" :disabled="locked"
                    @click="bottomMenuOpen = false; workspace.discardQueueItem(activeItem.id)">放弃此任务</button>
                </div>
              </div>
            </div>
          </form>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.follow-up-target { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; overflow-wrap: anywhere; }
.follow-up-target span { flex: 1 1 16rem; min-width: 0; }
.local-preview { max-height: 32vh; overflow: auto; overflow-wrap: anywhere; }
.local-preview summary { cursor: pointer; font-size: 13px; }
.local-preview article { padding: 12px; border-bottom: 1px solid var(--fb-border); }
.fp-inbox-panel { max-height: 28vh; overflow: auto; padding: 12px 0; }
.fp-inbox-item { margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--fb-border); }
.fp-inbox-copy { white-space: pre-wrap; overflow-wrap: anywhere; }
.fp-followup-row { margin-top: 14px; }
.fp-message-text { white-space: pre-wrap; }
.fp-tool-result, .fp-evidence-record { margin-top: 16px; overflow-wrap: anywhere; }
.fp-tool-result { padding: 14px 16px; border: 1px solid var(--fb-border); border-radius: var(--fb-radius-card); background: var(--fb-sidebar-bg); }
.fp-tool-error { border-color: var(--fb-danger-border); border-left: 3px solid var(--fb-danger-text); background: var(--fb-danger-bg); color: var(--fb-danger-text); padding-left: 16px; }
.fp-tool-error h3 { color: var(--fb-danger-text); }
.fp-candidate-steps { padding-left: 20px; margin: 12px 0; }
.fp-trace-summary { width: fit-content; max-width: 100%; margin-top: 12px; padding: 4px 10px; border: 1px solid var(--fb-border); border-radius: var(--fb-radius-control); }
.fp-trace-summary summary { margin-top: 0; cursor: pointer; }
.fp-trace-details { margin: 4px 0 0; }
</style>
