import { reactive, watch } from 'vue'
import { isTrustedUser } from '../api/focusbuddy.js'
import { modelRateLimitMessage } from '../api/modelRateLimit.js'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const EXPANDED_PATH_ID = /^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}):path:([0-2])$/i
export const expandedPathQueueId = (requestId, pathIndex) => `${requestId}:path:${pathIndex}`
const MAX_PREVIEW_THINKING_CHARS = 24000
const MAX_PERSISTED_THINKING_CHARS = 12000
const MAX_PERSISTED_THINKING_STEPS = 20
const thinkingRoundLabel = round => round === 1 ? '分析需求' : '整理回复'
const ASSISTANT_SESSION_PREFIX = 'focusbuddy:assistant-session:v1:'
const inboxPrefix = 'focusbuddy:workspace-inbox:v1:'
export function queueWorkspaceMessage(storage, user, message, autoSend = true) {
  const key = inboxPrefix + identityId(user)
  const entries = JSON.parse(storage.getItem(key) || '[]')
  const marker = autoSend ? workspaceAutoSendState() : { workspaceEntryId: crypto.randomUUID() }
  entries.push({ id: marker.workspaceEntryId, message, ...(!autoSend ? { prefill: true } : {}) })
  storage.setItem(key, JSON.stringify(entries))
  return marker
}
const assistantSessionKey = id => ASSISTANT_SESSION_PREFIX + id
const storageKeys = storage => typeof storage.key === 'function'
  ? Array.from({ length: storage.length }, (_, index) => storage.key(index))
  : Array.from(storage.keys?.() ?? Object.keys(storage))
const removeStorageKey = (storage, key) => {
  if (typeof storage.removeItem === 'function') storage.removeItem(key)
  else if (typeof storage.delete === 'function') storage.delete(key)
  else delete storage[key]
}

export function clearAssistantSessions(storage) {
  try {
    for (const key of storageKeys(storage)) {
      if (typeof key === 'string' && (key.startsWith(ASSISTANT_SESSION_PREFIX) || key.startsWith(inboxPrefix))) removeStorageKey(storage, key)
    }
  } catch {}
}

// History state can outlive both the component and the current document.
let workspaceEntrySequence = 0
let pendingWorkspaceEntry = null

export function workspaceAutoSendState() {
  pendingWorkspaceEntry = `${performance.timeOrigin}:${++workspaceEntrySequence}`
  return { autoSend: true, workspaceEntryId: pendingWorkspaceEntry }
}

export function claimWorkspaceAutoSend(historyState) {
  if (historyState?.autoSend !== true || pendingWorkspaceEntry === null
      || historyState.workspaceEntryId !== pendingWorkspaceEntry) return false
  pendingWorkspaceEntry = null
  return true
}

const text = value => typeof value === 'string' ? value.trim() : ''
const flowError = code => Object.assign(new Error(code), { code })
const validText = (value, limit) => value.length > 0 && !value.includes('\0') && [...value].length <= limit
const emptyDraft = () => ({ title: '', steps: ['', ''] })
const cloneDraft = ({ title, category, steps, deadlineAt, stepDeadlines, stepEstimatedMinutes }) => ({
  title, ...(category === undefined ? {} : { category }), steps: [...steps],
  ...(deadlineAt ? { deadlineAt } : {}), ...(stepDeadlines ? { stepDeadlines: [...stepDeadlines] } : {}),
  ...(stepEstimatedMinutes ? { stepEstimatedMinutes: [...stepEstimatedMinutes] } : {})
})
const taskId = value => typeof value === 'string' && /^[1-9]\d{0,18}$/.test(value) && BigInt(value) <= 9223372036854775807n
const isPendingItem = item => item?.status === 'pending' || item?.status === 'error'
const errorCode = error => error.response?.data?.code || error.code
const accessLost = error => error.response?.status === 403 || ['FORBIDDEN', 'IDENTITY_CHANGED'].includes(errorCode(error))
const activeSuggestionJob = status => status === 'PENDING' || status === 'RUNNING'
const terminalChatErrors = new Set(['CHAT_RESULT_EXPIRED', 'CHAT_RESULT_UNAVAILABLE'])
const failedChatJob = status => status === 'FAILED' || status === 'REJECTED'
const terminalSuggestionErrors = new Set(['USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'ADMISSION_EXPIRED',
  'MODEL_BUSY', 'MODEL_NOT_SENT', 'PROVIDER_OUTCOME_UNKNOWN', 'MODEL_TIMEOUT', 'MODEL_UNAVAILABLE', 'INVALID_MODEL_OUTPUT',
  'RESULT_EXPIRED', 'IDEMPOTENCY_KEY_REUSED'])

function composePathTitle(baseTitle, pathTitle, label) {
  const base = text(baseTitle)
  const current = text(pathTitle) || base
  const tag = text(label)
  if (!tag || current !== base || current.includes(tag)) return current
  const suffix = ` · ${tag}`
  const combined = `${current}${suffix}`
  if ([...combined].length <= 200) return combined
  const titleLimit = 200 - [...suffix].length
  return titleLimit > 0
    ? `${[...current].slice(0, titleLimit).join('').trimEnd()}${suffix}`
    : [...combined].slice(0, 200).join('').trim()
}

function waitForSuggestionPoll(milliseconds, signal) {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const abort = () => {
      clearTimeout(timer)
      reject(signal.reason)
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', abort)
      resolve()
    }, milliseconds)
    signal.addEventListener('abort', abort, { once: true })
  })
}

export function copyTaskDraft(task) {
  const stepEstimatedMinutes = task.steps.map(step => step.estimatedMinutes ?? null)
  return normalizeDraft({
    title: task.title, category: task.category, deadlineAt: task.deadlineAt,
    steps: task.steps.map(step => step.description),
    stepDeadlines: task.steps.map(step => step.deadlineAt),
    ...(stepEstimatedMinutes.some(value => value != null) ? { stepEstimatedMinutes } : {})
  })
}

function normalizeStepEstimates(values, count) {
  if (values == null) return undefined
  if (!Array.isArray(values) || values.length !== count) throw flowError('INVALID_ESTIMATE')
  const normalized = values.map(value => {
    if (value == null) return null
    if (!Number.isSafeInteger(value) || value < 1 || value > 720) throw flowError('INVALID_ESTIMATE')
    return value
  })
  return normalized.some(value => value != null) ? normalized : undefined
}

function normalizeDraft(draft) {
  const title = text(draft?.title)
  if (!validText(title, 200) || !Array.isArray(draft?.steps) || draft.steps.length < 2 || draft.steps.length > 5) throw flowError('INVALID_DRAFT')
  const steps = draft.steps.map(text)
  if (steps.some(step => !validText(step, 500))) throw flowError('INVALID_DRAFT')
  const category = draft?.category == null ? undefined : text(draft.category)
  if (category !== undefined && !validText(category, 64)) throw flowError('INVALID_DRAFT')
  const deadlineAt = normalizeDeadline(draft.deadlineAt)
  if (draft.stepDeadlines != null && (!Array.isArray(draft.stepDeadlines) || draft.stepDeadlines.length !== steps.length)) {
    throw flowError('INVALID_DEADLINE')
  }
  const stepDeadlines = draft.stepDeadlines?.map(normalizeDeadline)
  const stepEstimatedMinutes = normalizeStepEstimates(draft.stepEstimatedMinutes, steps.length)
  return { title, ...(category === undefined ? {} : { category }), steps,
    ...(deadlineAt ? { deadlineAt } : {}), ...(stepDeadlines?.some(Boolean) ? { stepDeadlines } : {}),
    ...(stepEstimatedMinutes ? { stepEstimatedMinutes } : {}) }
}

function normalizeDeadline(value) {
  if (value == null) return null
  if (typeof value !== 'string' || !Number.isFinite(Date.parse(value)) || !value.endsWith('Z')) {
    throw flowError('INVALID_DEADLINE')
  }
  return new Date(value).toISOString()
}

const orderAllowed = value => ['asc', 'desc'].includes(value)
const rankedMode = value => ['custom', 'random'].includes(value)
const orderVersion = value => Number.isSafeInteger(value) && value >= 0

const positiveNumber = value => Number.isSafeInteger(value) && value > 0
const nonNegativeInt = value => Number.isSafeInteger(value) && value >= 0
const optionalNonNegativeInt = value => value == null || nonNegativeInt(value)
const agentStages = new Set(['THINKING', 'TOOL_CALLING', 'OUTPUT_VALIDATING', 'OUTPUT_REPAIRING', 'FINALIZING'])
const stageCodes = new Set(['CLEANED_FENCE', 'REPAIR_INVALID_JSON', 'REPAIR_INVALID_SCHEMA', 'EVIDENCE_VERIFIED', 'PARTIAL_RESULT'])
const traceDispositions = new Set(['PASSED', 'CLEANED_PASSED', 'REPAIRED_PASSED', 'PARTIALLY_SUCCEEDED', 'REJECTED'])
const taskStatuses = ['TODO', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED']
const sessionStatuses = ['RUNNING', 'PAUSED', 'ENDED', 'CANCELLED']
const invalidChat = () => { throw flowError('INVALID_CHAT_RESPONSE') }
const toolNames = { get_task_status: '任务状态查询', get_user_preferences: '偏好查询',
  get_recent_task_records: '历史记录查询', create_micro_task: '任务候选' }

function normalizeToolPaths(rawPaths, fallbackCandidate) {
  if (!Array.isArray(rawPaths) || rawPaths.length < 1 || rawPaths.length > 3) return undefined
  const labels = new Set()
  const paths = []
  try {
    for (const path of rawPaths) {
      const label = text(path?.label)
      const approach = text(path?.approach)
      const key = label.toLowerCase()
      if (!validText(label, 40) || !validText(approach, 200) || labels.has(key)) return undefined
      const title = path.title ?? fallbackCandidate.title
      const category = path.category ?? fallbackCandidate.category
      const stepEstimatedMinutes = path.stepEstimatedMinutes ?? fallbackCandidate.stepEstimatedMinutes
      paths.push({ label, approach, ...normalizeDraft({ title, category, steps: path.steps,
        ...(stepEstimatedMinutes ? { stepEstimatedMinutes } : {}) }) })
      labels.add(key)
    }
    return paths
  } catch { return undefined }
}

// Project actual tool output, never render raw JSON, provider diagnostics or confirmation context.
function chatTool(tool, verifiedJob) {
  const known = Object.hasOwn(toolNames, tool?.toolName)
  const name = known ? toolNames[tool.toolName] : '未知工具'
  const result = tool?.result
  const failure = summary => ({ name, kind: 'error', summary })
  if (!known) return failure('此工具不支持展示，未执行前端业务操作。')
  if (result?.code === 'PENDING_CONFIRMATION' && tool.toolName === 'create_micro_task') {
    const action = result.pendingAction
    if (action?.type !== 'CREATE_MICRO_TASK' || !UUID.test(action.requestId)) return failure('候选格式无法识别，请手动填写任务。')
    try {
      const candidate = normalizeDraft(action.candidate)
      const paths = normalizeToolPaths(action.paths, candidate)
      return { name, kind: 'candidate', requestId: action.requestId, durable: verifiedJob,
        summary: '等待你选择、编辑并确认保存，尚未创建任务。', candidate, ...(paths ? { paths } : {}) }
    }
    catch { return failure('候选格式无法识别，请手动填写任务。') }
  }
  if (verifiedJob && tool.toolName === 'create_micro_task' && result?.code === 'SAVED') {
    const task = result.task
    if (!positiveNumber(task?.id) || !taskStatuses.includes(task.status)
        || !Number.isInteger(task.stepCount) || task.stepCount < 2 || task.stepCount > 5) invalidChat()
    return { name: '任务保存', kind: 'saved', summary: '已保存到任务列表。', task }
  }
  if (tool.toolName === 'create_micro_task') return failure('聊天未确认保存任务，请以任务详情或下方确认保存结果为准。')
  if (result?.code !== 'OK') {
    return failure(({ NOT_FOUND: '未找到当前用户可访问的记录。', FORBIDDEN: '当前身份无法读取此记录。', INVALID_ARGUMENT: '查询参数不合要求，请调整后重试。' })[result?.code] || '工具读取失败，请稍后重试；手动任务操作仍可使用。')
  }
  if (tool.toolName === 'get_task_status') {
    const t = result.task
    if (!positiveNumber(t?.id) || !taskStatuses.includes(t.status) || !Number.isInteger(t.stepCount) || t.stepCount < 2 || t.stepCount > 5
        || !Number.isInteger(t.completedStepCount) || t.completedStepCount < 0 || t.completedStepCount > t.stepCount) return failure('任务查询结果无法识别。')
    const task = { id: t.id, status: t.status, stepCount: t.stepCount, completedStepCount: t.completedStepCount }
    const s = result.session
    if (s != null && (!positiveNumber(s.id) || !sessionStatuses.includes(s.status) || !Number.isInteger(s.remainingSeconds) || s.remainingSeconds < 0)) return failure('专注查询结果无法识别。')
    return { name, kind: 'read', summary: '已读取当前用户的任务状态。', task,
      session: s == null ? null : { id: s.id, status: s.status, remainingSeconds: s.remainingSeconds } }
  }
  if (tool.toolName === 'get_user_preferences') {
    if (!Array.isArray(result.preferences)) return failure('偏好查询结果无法识别。')
    const preferences = result.preferences.filter(p => p?.key === 'reply_style' && p.source === 'USER' && ['简短', '详细'].includes(p.value))
      .map(p => ({ key: p.key, value: p.value }))
    return { name, kind: 'read', summary: preferences.length ? '已读取明确保存的回复风格。' : '没有可展示的回复风格偏好。', preferences }
  }
  if (!Array.isArray(result.records) || result.records.length > 10) return failure('历史查询结果无法识别。')
  return { name, kind: 'read', summary: '读取到 ' + result.records.length + ' 条候选历史记录；仅下方经服务端复验的引用可作为依据。' }
}

function chatTrace(trace) {
  if (trace == null) return null
  if (typeof trace !== 'object' || Array.isArray(trace)) invalidChat()
  if (!nonNegativeInt(trace.totalMs)
      || !optionalNonNegativeInt(trace.firstRoundModelTtftMs)
      || !nonNegativeInt(trace.modelRounds)
      || !nonNegativeInt(trace.toolCalls)
      || !Number.isSafeInteger(trace.repairAttempts) || (trace.repairAttempts !== 0 && trace.repairAttempts !== 1)
      || typeof trace.formatCleaned !== 'boolean'
      || typeof trace.disposition !== 'string' || !traceDispositions.has(trace.disposition)
      || !optionalNonNegativeInt(trace.promptTokens)
      || !optionalNonNegativeInt(trace.completionTokens)
      || !optionalNonNegativeInt(trace.totalTokens)) invalidChat()
  return {
    totalMs: trace.totalMs,
    firstRoundModelTtftMs: trace.firstRoundModelTtftMs ?? null,
    modelRounds: trace.modelRounds,
    toolCalls: trace.toolCalls,
    repairAttempts: trace.repairAttempts,
    formatCleaned: trace.formatCleaned,
    disposition: trace.disposition,
    promptTokens: trace.promptTokens ?? null,
    completionTokens: trace.completionTokens ?? null,
    totalTokens: trace.totalTokens ?? null
  }
}

function chatResponse(response, verifiedJob = false) {
  if (!validText(text(response?.reply), 4000) || !UUID.test(response?.conversationId) || !Array.isArray(response.toolResults) || response.toolResults.length > 4
      || !Array.isArray(response.evidence_record_ids) || !Array.isArray(response.evidence_records)) invalidChat()
  const ids = response.evidence_record_ids
  const records = response.evidence_records
  if (ids.length > 10 || new Set(ids).size !== ids.length || ids.some(id => !taskId(id))) invalidChat()
  if (response.evidence_status === 'GENERAL_ADVICE') {
    if (ids.length || records.length) invalidChat()
  } else if (response.evidence_status !== 'VERIFIED_REFERENCES' || !ids.length || ids.length !== records.length) invalidChat()
  const evidence = records.map((record, index) => {
    if (record?.event_id !== ids[index] || !positiveNumber(record.task_id) || !validText(text(record.task_title), 200)
        || !taskStatuses.includes(record.current_task_status) || typeof record.reported_started !== 'boolean'
        || record.event_type !== (record.reported_started ? 'USER_REPORTED_STARTED' : 'USER_REPORTED_NOT_STARTED')
        || typeof record.event_time !== 'string' || !Number.isFinite(Date.parse(record.event_time))) invalidChat()
    return { eventId: record.event_id, eventTime: record.event_time, taskId: record.task_id, title: record.task_title,
      status: record.current_task_status, reportedStarted: record.reported_started }
  })
  const tools = response.toolResults.map(tool => chatTool(tool, verifiedJob))
  const partial = verifiedJob && response.status === 'PARTIALLY_SUCCEEDED'
  if (partial && (!tools.some(tool => tool.kind === 'saved') || response.summaryFailure?.stage !== 'AGENT_SUMMARY'
      || !/^[A-Z_]{1,40}$/.test(response.summaryFailure.code))) invalidChat()
  const trace = chatTrace(response.trace)
  return { role: 'assistant', text: response.reply, tools, evidence, conversationId: response.conversationId,
    ...(partial ? { summaryFailure: message(flowError(response.summaryFailure.code)) } : {}),
    ...(trace ? { trace } : {}) }
}

function identityId(user) {
  if (!isTrustedUser(user)) throw flowError('FORBIDDEN')
  return String(user.id)
}

function snapshotThinkingSteps(preview) {
  if (!preview?.thinkingSteps?.length) return []
  const result = []
  let remaining = MAX_PERSISTED_THINKING_CHARS
  for (const step of preview.thinkingSteps) {
    if (result.length >= MAX_PERSISTED_THINKING_STEPS) break
    if (step.kind === 'tool') result.push({ kind: 'tool', name: step.name, phase: 'finished' })
    else if (step.kind === 'thought' && step.text?.trim() && remaining > 0) {
      const slice = step.text.slice(0, remaining)
      remaining -= slice.length
      result.push({ kind: 'thought', round: step.round, label: step.label,
        text: slice + (slice.length < step.text.length ? '…' : '') })
    }
  }
  return result
}

function restoreMessage(entry) {
  if (typeof entry?.text !== 'string') invalidChat()
  if (entry.role === 'user') {
    if (!['sent', 'failed', 'cancelled'].includes(entry.status)) invalidChat()
    return { role: 'user', text: entry.text, status: entry.status }
  }
  if (entry.role !== 'assistant' || typeof entry.conversationId !== 'string'
      || !UUID.test(entry.conversationId) || !Array.isArray(entry.tools) || !Array.isArray(entry.evidence)) invalidChat()
  const tools = entry.tools.map(tool => {
    if (typeof tool?.name !== 'string' || typeof tool.summary !== 'string') invalidChat()
    const { name, kind, summary } = tool
    const base = { name, kind, summary }
    if (kind === 'candidate') {
      if (typeof tool.requestId !== 'string' || !UUID.test(tool.requestId)) invalidChat()
      const candidate = normalizeDraft(tool.candidate)
      const paths = normalizeToolPaths(tool.paths, candidate)
      paths?.forEach((path, index) => {
        const savedTaskId = tool.paths[index]?.savedTaskId
        if (taskId(savedTaskId)) path.savedTaskId = savedTaskId
      })
      return { ...base, requestId: tool.requestId, durable: tool.durable === true, candidate,
        ...(paths ? { paths } : {}), ...(taskId(tool.savedTaskId) ? { savedTaskId: tool.savedTaskId } : {}) }
    }
    if (kind === 'error') return base
    if (kind !== 'read' && kind !== 'saved') invalidChat()
    if (tool.task != null || kind === 'saved') {
      const task = chatTool(kind === 'saved'
        ? { toolName: 'create_micro_task', result: { code: 'SAVED', task: tool.task } }
        : { toolName: 'get_task_status', result: { code: 'OK', task: tool.task, session: tool.session } }, kind === 'saved')
      if (task.kind !== kind) invalidChat()
      return { ...base, task: { id: task.task.id, status: task.task.status, stepCount: task.task.stepCount,
        ...(kind === 'read' ? { completedStepCount: task.task.completedStepCount } : {}) },
      ...(task.session ? { session: task.session } : {}) }
    }
    const preferences = Array.isArray(tool.preferences) ? tool.preferences
      .filter(row => row?.key === 'reply_style' && ['简短', '详细'].includes(row.value))
      .map(({ key, value }) => ({ key, value })) : []
    return { ...base, preferences }
  })
  const evidence = entry.evidence.map(record => {
    if (!taskId(record?.eventId) || !positiveNumber(record.taskId) || typeof record.title !== 'string'
        || typeof record.eventTime !== 'string' || !Number.isFinite(Date.parse(record.eventTime))
        || !taskStatuses.includes(record.status) || typeof record.reportedStarted !== 'boolean') invalidChat()
    const { eventId, eventTime, taskId: recordTaskId, title, status, reportedStarted } = record
    return { eventId, eventTime, taskId: recordTaskId, title, status, reportedStarted }
  })
  let thinking
  if (entry.thinking != null) {
    if (!Array.isArray(entry.thinking) || entry.thinking.length > MAX_PERSISTED_THINKING_STEPS) invalidChat()
    thinking = entry.thinking.map(item => {
      if (item?.kind === 'thought') {
        if (!positiveNumber(item.round) || typeof item.label !== 'string' || !validText(item.label.trim(), 40)
            || typeof item.text !== 'string' || !item.text.length || item.text.length > MAX_PERSISTED_THINKING_CHARS + 1) invalidChat()
        return { kind: 'thought', round: item.round, label: item.label, text: item.text }
      }
      if (item?.kind === 'tool') {
        if (typeof item.name !== 'string' || !validText(item.name.trim(), 40) || item.phase !== 'finished') invalidChat()
        return { kind: 'tool', name: item.name, phase: 'finished' }
      }
      invalidChat()
    })
  }
  const trace = chatTrace(entry.trace)
  return { role: 'assistant', text: entry.text, conversationId: entry.conversationId, tools, evidence,
    ...(typeof entry.summaryFailure === 'string' ? { summaryFailure: entry.summaryFailure } : {}), ...(trace ? { trace } : {}),
    ...(thinking?.length ? { thinking } : {}) }
}

export function readStoredQueueItem(item) {
  if (typeof item?.id !== 'string' || !item.id || !['agent', 'suggestion', 'manual'].includes(item.source)
      || !['pending', 'saving', 'saved', 'discarded', 'error'].includes(item.status)
      || !Array.isArray(item.paths) || item.paths.length < 1 || item.paths.length > 3) invalidChat()
  const { id, source } = item
  let requestId = null
  let sourceRequestId = null
  let pathIndex = null
  let durable = false
  if (source === 'agent') {
    if (item.requestId === id && UUID.test(id)) {
      requestId = id
      sourceRequestId = id
      durable = item.durable === true
    } else if (EXPANDED_PATH_ID.test(id) && item.requestId == null
        && typeof item.sourceRequestId === 'string' && UUID.test(item.sourceRequestId)
        && nonNegativeInt(item.pathIndex) && item.pathIndex <= 2
        && id === expandedPathQueueId(item.sourceRequestId, item.pathIndex) && item.paths.length === 1) {
      sourceRequestId = item.sourceRequestId
      pathIndex = item.pathIndex
    } else invalidChat()
  }
  const paths = item.paths.map(path => {
    const draft = path?.draft
    if (typeof path?.label !== 'string' || typeof path.approach !== 'string' || typeof draft?.title !== 'string'
        || !Array.isArray(draft.steps) || draft.steps.length < 2 || draft.steps.length > 5
        || draft.steps.some(step => typeof step !== 'string')
        || (draft.category !== undefined && typeof draft.category !== 'string')) invalidChat()
    const deadlineAt = normalizeDeadline(draft.deadlineAt)
    if (draft.stepDeadlines != null && (!Array.isArray(draft.stepDeadlines) || draft.stepDeadlines.length !== draft.steps.length)) invalidChat()
    let stepEstimatedMinutes
    try { stepEstimatedMinutes = normalizeStepEstimates(draft.stepEstimatedMinutes, draft.steps.length) }
    catch { invalidChat() }
    return { label: path.label, approach: path.approach,
      draft: cloneDraft({ ...draft, deadlineAt, stepDeadlines: draft.stepDeadlines?.map(normalizeDeadline),
        ...(stepEstimatedMinutes ? { stepEstimatedMinutes } : {}) }) }
  })
  const status = item.status === 'saving' ? 'pending' : item.status
  const savedTaskId = status === 'saved' ? item.savedTaskId : null
  if (status === 'saved' && !taskId(savedTaskId)) invalidChat()
  const meta = item.suggestionMeta
  const suggestionMeta = positiveNumber(meta?.suggestedTimeboxSeconds) && typeof meta.reason === 'string'
    ? { suggestedTimeboxSeconds: meta.suggestedTimeboxSeconds, reason: meta.reason } : null
  return { id, source, requestId, sourceRequestId, pathIndex, durable,
    checked: isPendingItem({ status }) && item.checked === true, status, savedTaskId,
    error: typeof item.error === 'string' ? item.error : '',
    selectedPathIndex: nonNegativeInt(item.selectedPathIndex) && item.selectedPathIndex < paths.length ? item.selectedPathIndex : 0,
    paths, suggestionMeta, userPrompt: typeof item.userPrompt === 'string' ? item.userPrompt.slice(0, 2000) : '' }
}

function message(error) {
  const code = errorCode(error)
  const rateLimitMessage = modelRateLimitMessage(code)
  if (rateLimitMessage) return rateLimitMessage
  const messages = {
    INVALID_DRAFT: '请填写 1–200 字的标题，以及 2–5 个小步骤（每步最多 500 字）。',
    INVALID_DEADLINE: '请选择有效的截止日期和时间。',
    INVALID_ESTIMATE: '步骤推荐用时须为 1–720 分钟的整数。',
    INVALID_DESCRIPTION: '请输入 1–2000 字的任务描述。',
    INVALID_CHAT_RESPONSE: 'AI 未返回有效答复或引用，请手动重试；任务草稿已保留。',
    HELP_CONTEXT_STALE: '任务、步骤或专注已变化，请返回任务详情或专注页重新选择。',
    STREAM_INTERRUPTED: '对话连接中断，未完成的回复已清除。可手动重试。',
    INVALID_EVIDENCE: 'AI 回复中的引用未通过校验，请手动重试。',
    EVIDENCE_UNAVAILABLE: '任务、专注或历史记录暂时无法复验，请核对最新状态后重试。',
    ECONNABORTED: '对话等待超时，结果尚未确认；可手动重试，或继续编辑并确认任务。',
    ETIMEDOUT: '对话等待超时，结果尚未确认；可手动重试。',
    INVALID_REQUEST: '输入不合要求，请检查任务内容。',
    INVALID_TASK_ID: '任务编号不正确，请从已保存的任务链接进入。',
    INVALID_RESPONSE: '返回内容暂时无法识别，请保留当前页面后重试。',
    FORBIDDEN: '当前登录状态不可用，请重新登录或刷新页面。',
    IDENTITY_CHANGED: '当前身份已变化，请刷新页面后继续；原待确认请求已保留。',
    NOT_FOUND: '未找到当前用户可访问的任务。',
    STORAGE_UNAVAILABLE: '服务暂时无法读取数据库，请稍后重试。',
    MODEL_UNAVAILABLE: 'AI 暂时不可用，你仍可手动填写并保存任务。',
    INVALID_MODEL_OUTPUT: 'AI 建议格式不合要求，你仍可手动填写并保存任务。',
    CHAT_JOB_NOT_FOUND: '未找到上次对话作业。可以发送新消息。',
    CHAT_RESULT_EXPIRED: '这次对话的结果已过期。',
    CHAT_RESULT_UNAVAILABLE: '这次对话引用的记录已变更或无法访问，历史结果已失效。',
    MODEL_DISCONNECTED: 'AI 服务连接中断。',
    CLIENT_DISCONNECTED: '浏览器连接已断开。',
    AGENT_INTERRUPTED: '生成过程已中断。',
    AGENT_LIMIT_REACHED: '本次对话达到处理上限，未能完成回复。可以先只说一件事，或手动创建任务。',
    TOOL_NOT_ALLOWED: '这次对话无法使用所请求的工具，请换个说法再试。',
    TOOL_FAILURE: '助手处理任务时出错，暂时无法完成回复。请先核对任务状态。',
    INTERNAL_ERROR: '服务暂时无法处理这次请求，请稍后重试。',
    MODEL_TIMEOUT: 'AI 等待超时，你仍可手动填写任务，或稍后再次生成。',
    MODEL_BUSY: 'AI 正在处理其他请求，请稍后再试，也可以手动填写。',
    USER_RATE_LIMITED: '每分钟最多发起 5 次新的 AI 生成，请稍后再试，也可以先手动填写任务。',
    ADMISSION_DENIED: '这次生成未获准执行，可以手动填写任务。',
    ADMISSION_UNAVAILABLE: '暂时无法受理生成，可以稍后重新生成。',
    ADMISSION_EXPIRED: '这次生成已过期，可以重新生成。',
    MODEL_NOT_SENT: '这次请求未能发给 AI，可以重新生成。',
    PROVIDER_OUTCOME_UNKNOWN: 'AI 调用结果暂时无法确认，可以手动填写或主动重新生成。',
    RESULT_EXPIRED: '生成结果已过期，可以重新生成。',
    IDEMPOTENCY_KEY_REUSED: '生成请求与原输入不一致，请重新生成。',
    CONFLICT: '保存请求发生冲突，已保留原请求，请核对后重试。',
    CONFIRMATION_CONFLICT: '此候选已用另一份内容确认，请查看任务列表。',
    CONFIRMATION_NOT_FOUND: '此候选已不可确认，请选择新的候选。',
    CONFIRMATION_INVALIDATED: '此候选已过期，或原任务已不可访问。',
    CONFIRMATION_UNAVAILABLE: '暂时无法确认结果。请重试原请求。',
    OFFLINE: '当前网络已断开，内容已保留；恢复连接后请手动重试。',
    LOCAL_STORAGE: '浏览器无法暂存本次保存请求，请检查浏览器存储设置后重试。',
    DRAFT_CONFLICT: '本机版本已变化或已提交。请先在助手预览本机草稿，核对后再保存。',
    SAVE_IN_PROGRESS: '另有一条保存结果待确认。请重新打开创建入口核对原请求。',
    BROKEN_PENDING: '浏览器中的待确认请求无法读取，已停止保存以免重复创建。'
  }
  if (messages[code]) return messages[code]
  if (error.response?.status === 404) return messages.NOT_FOUND
  if (error.response?.status === 403) return messages.FORBIDDEN
  return '请求未能完成，请检查连接后重试；已有内容会保留。'
}

export function createTaskWorkspace(api, { storage, createRequestKey = () => crypto.randomUUID(), onSaved = () => {}, initiallyOnline = true,
  deadlineScope, streamChat = false, chatJobs = false, suggestionJobs = false, suggestionPollInterval = 2000, suggestionPollLimit = 15,
  assistantSession = false, shelf, manualId } = {}) {
  const state = reactive({ user: null, inbox: [], storageWarning: '', description: '', draft: emptyDraft(), selectedCandidateId: null, suggestion: null, savedTask: null, savedCandidateTaskId: null,
    items: [], nextBeforeId: null, nextCursor: null, deadlineOrder: 'asc', orderMode: 'deadline',
    taskOrderVersion: null, stepOrdering: null, listLoaded: false, messages: [], conversationId: null, chatRetry: null, chatPreview: null,
    pending: null, suggestionRequest: null, suggestionSettled: false, busy: '', error: '', notice: '', online: initiallyOnline, recoveryError: false,
    candidateQueue: [], activeQueueId: null, replaceTargetId: null, candidateDecision: null, batchSaveProgress: null, batchSavedResult: null })
  let disposed = false
  let sequence = 0
  let controller
  let chatIndex
  let selectedCandidateIsDurable = false
  const chatStorageKey = id => `focusbuddy:pending-chat:v1:${id}`
  const storageKey = id => `focusbuddy:pending-task:v1:${id}`
  const current = operation => !disposed && operation.sequence === sequence
  const start = busy => {
    const next = ++sequence
    controller?.abort()
    controller = new AbortController()
    state.busy = busy
    state.error = ''
    return { sequence: next, signal: controller.signal }
  }
  const finish = operation => { if (current(operation)) state.busy = '' }
  const report = (operation, error) => {
    if (!current(operation)) return
    if (assistantSession && accessLost(error)) {
      clearAssistant({ all: true })
      state.user = null
    }
    state.error = message(error)
  }
  const mayAct = assistantSession
    ? () => !disposed && !!state.user && !state.busy && !state.recoveryError
    : () => !disposed && !!state.user && !state.busy && !state.savedTask && !state.savedCandidateTaskId && !state.recoveryError
  const requireOnline = () => { if (!state.online) throw flowError('OFFLINE') }
  const freezePending = (id, key, payload, candidate = false, queueId) => Object.freeze({ userId: id, key,
    ...(candidate ? { candidate: true } : {}), ...(queueId ? { queueId } : {}),
    payload: Object.freeze({ ...payload, steps: Object.freeze([...payload.steps]),
      ...(payload.stepDeadlines ? { stepDeadlines: Object.freeze([...payload.stepDeadlines]) } : {}),
      ...(payload.stepEstimatedMinutes ? { stepEstimatedMinutes: Object.freeze([...payload.stepEstimatedMinutes]) } : {}) }) })
  const stopWatchingDescription = suggestionJobs ? watch(() => state.description, () => {
    if (state.suggestionRequest && state.busy === 'generating') controller?.abort()
    state.suggestionRequest = null
    state.suggestionSettled = false
  }, { flush: 'sync' }) : null

  const queueItem = id => state.candidateQueue.find(item => item.id === id)
  const activeQueueItem = () => queueItem(state.activeQueueId)
  const findNextPendingId = excludeId => state.candidateQueue.find(item => item.id !== excludeId && isPendingItem(item))?.id ?? null

  function syncDraftToActiveItem() {
    const item = activeQueueItem()
    if (assistantSession && item && item.status !== 'saved') {
      item.paths[item.selectedPathIndex].draft = cloneDraft(state.draft)
    }
  }

  function loadQueueItemIntoEditor(item) {
    state.activeQueueId = item?.id ?? null
    state.draft = item ? cloneDraft(item.paths[item.selectedPathIndex].draft) : emptyDraft()
    state.selectedCandidateId = item?.source === 'agent' ? item.requestId : null
    selectedCandidateIsDurable = !!item?.durable
    state.suggestion = item?.suggestionMeta ?? null
  }

  function setReplaceTarget(id) {
    state.replaceTargetId = assistantSession && isPendingItem(queueItem(id)) ? id : null
    state.candidateDecision = null
    persistAssistantSession()
  }

  function clearCandidateDecision() {
    setReplaceTarget(null)
  }

  function keepBothCandidates() {
    clearCandidateDecision()
  }

  function linkIncoming(incoming) {
    const target = queueItem(state.replaceTargetId)
    if (!isPendingItem(target) || !isPendingItem(incoming) || target.id === incoming.id) return
    state.candidateDecision = {
      incomingId: incoming.id, targetId: target.id,
      targetTitle: target.paths[target.selectedPathIndex].draft.title,
      incomingTitle: incoming.paths[incoming.selectedPathIndex].draft.title
    }
  }

  function applyReplaceCandidate(incomingId, targetId) {
    const incoming = queueItem(incomingId)
    const target = queueItem(targetId)
    if (!mayEditQueue() || incomingId === targetId || !isPendingItem(target) || !isPendingItem(incoming)) return
    syncDraftToActiveItem()
    target.checked = false
    incoming.checked = true
    loadQueueItemIntoEditor(incoming)
    clearCandidateDecision()
  }

  function makeQueueItem({ source, draft, tool, suggestionMeta = null, id = tool?.requestId }) {
    if (!id) {
      const base = createRequestKey()
      id = base
      for (let suffix = 1; queueItem(id); suffix++) id = `${base}-${suffix}`
    }
    return { id, source, requestId: tool?.requestId ?? null, sourceRequestId: tool?.requestId ?? null, pathIndex: null, durable: !!tool?.durable,
      checked: true, status: 'pending', savedTaskId: null, error: '', selectedPathIndex: 0,
      paths: tool?.paths?.map(({ label, approach, ...pathDraft }) => ({ label, approach, draft: cloneDraft(pathDraft) }))
        ?? [{ label: '', approach: '', draft: cloneDraft(draft ?? tool.candidate) }],
      suggestionMeta }
  }

  function makeAgentQueueItems(tool) {
    if (!tool.paths || tool.paths.length <= 1) return [makeQueueItem({ source: 'agent', tool })]
    return tool.paths.map((path, pathIndex) => ({
      id: expandedPathQueueId(tool.requestId, pathIndex), source: 'agent', requestId: null,
      sourceRequestId: tool.requestId, pathIndex, durable: false, checked: false,
      status: 'pending', savedTaskId: null, error: '', selectedPathIndex: 0, suggestionMeta: null,
      paths: [{ label: path.label, approach: path.approach, draft: cloneDraft({
        title: composePathTitle(tool.candidate.title, path.title, path.label), category: path.category, steps: path.steps,
        ...(path.stepEstimatedMinutes ? { stepEstimatedMinutes: path.stepEstimatedMinutes } : {})
      }) }]
    }))
  }

  function recoverDraft(row) {
    if (!mayEditQueue()) return
    const previous = queueItem(row.item.id)
    if (previous?.status === 'saved') return
    try {
      const item = shelf.choose(row)
      syncDraftToActiveItem()
      if (previous) state.candidateQueue.splice(state.candidateQueue.indexOf(previous), 1, item)
      else state.candidateQueue.push(item)
      loadQueueItemIntoEditor(item)
      state.error = ''
      persistAssistantSession()
    } catch { state.error = message(flowError('DRAFT_CONFLICT')) }
  }
  function persistAssistantSession() {
    if (!assistantSession || !state.user || disposed) return
    syncDraftToActiveItem()
    const owner = identityId(state.user)
    const key = assistantSessionKey(owner)
    const eligible = item => isPendingItem(item) || item?.status === 'saving'
    if (state.replaceTargetId && (!eligible(queueItem(state.replaceTargetId))
        || (state.candidateDecision && !eligible(queueItem(state.candidateDecision.incomingId))))) {
      state.replaceTargetId = null
      state.candidateDecision = null
    }
    state.storageWarning = ''
    const messages = state.messages.filter(entry => entry.status !== 'pending').slice(-40)
    try {
      if (!messages.length && !state.candidateQueue.length && !state.conversationId && !state.description && !state.inbox.length) {
        storage.removeItem(key)
        return
      }
      storage.setItem(key, JSON.stringify({
        version: 1, userId: owner, inbox: state.inbox, conversationId: state.conversationId, description: state.description, messages,
        replaceTargetId: state.replaceTargetId, candidateDecision: state.candidateDecision,
        candidateQueue: state.candidateQueue.map(item => ({ ...item, savedTask: undefined, status: item.status === 'saving' ? 'pending' : item.status })),
        activeQueueId: state.activeQueueId
      }))
    } catch {
      state.storageWarning = '当前标签页无法保存最新编辑，离开或刷新前请先复制未保存内容。'
    }
  }

  function restoreAssistantSession(owner) {
    const key = assistantSessionKey(owner)
    try {
      const raw = storage.getItem(key)
      if (raw == null) return
      const parsed = JSON.parse(raw)
      if (parsed?.version !== 1 || parsed.userId !== owner || typeof parsed.description !== 'string'
          || (parsed.conversationId !== null && (typeof parsed.conversationId !== 'string' || !UUID.test(parsed.conversationId)))
          || !Array.isArray(parsed.messages) || !Array.isArray(parsed.candidateQueue)
          || (parsed.activeQueueId !== null && typeof parsed.activeQueueId !== 'string')) invalidChat()
      const messages = parsed.messages.filter(entry => entry?.status !== 'pending').slice(-40).map(restoreMessage)
      const candidateQueue = parsed.candidateQueue.map(readStoredQueueItem)
      if (new Set(candidateQueue.map(item => item.id)).size !== candidateQueue.length) invalidChat()
      const inbox = parsed.inbox ?? []
      if (!Array.isArray(inbox) || inbox.some(entry => typeof entry?.message !== 'string')) invalidChat()
      Object.assign(state, { inbox, messages, candidateQueue, description: parsed.description, conversationId: parsed.conversationId,
        activeQueueId: parsed.activeQueueId })
      if (isPendingItem(queueItem(parsed.replaceTargetId))) {
        state.replaceTargetId = parsed.replaceTargetId
        if (parsed.candidateDecision?.targetId === state.replaceTargetId) {
          linkIncoming(queueItem(parsed.candidateDecision.incomingId))
          if (!state.candidateDecision) state.replaceTargetId = null
        }
      }
      // V1 saved the selected path as a single candidate. The queue records which path was selected.
      for (const item of candidateQueue) {
        if (item.status === 'saved' && item.paths.length > 1) markQueueSaved(item, item.savedTaskId)
      }
      if (!state.pending) loadQueueItemIntoEditor(activeQueueItem() ?? queueItem(findNextPendingId()) ?? candidateQueue.at(-1))
    } catch {
      state.storageWarning = '无法恢复本标签页的助手草稿。'
      try { storage.removeItem(key) } catch {}
    }
  }

  function restorePendingQueueItem() {
    const { queueId, key, payload, candidate } = state.pending
    // The saved intent ties the editor to this request even if the queue snapshot is missing or stale.
    let item = queueItem(queueId ?? (candidate ? key : null))
    if (!item) {
      item = candidate
        ? makeQueueItem({ source: 'agent', draft: payload, tool: { requestId: key, durable: true } })
        : makeQueueItem({ source: 'manual', draft: payload, id: queueItem(key) ? undefined : key })
      state.candidateQueue.push(item)
    }
    Object.assign(item, { status: 'pending', savedTaskId: null })
    state.activeQueueId = item.id
    state.selectedCandidateId = item.requestId
    selectedCandidateIsDurable = !!candidate
    state.suggestion = item.suggestionMeta
    persistAssistantSession()
  }

  async function readOrderSettings(options) {
    const preferences = await api.listPreferences(options)
    if (!Array.isArray(preferences)) throw flowError('INVALID_RESPONSE')
    const deadline = preferences.find(row => row?.key === deadlineScope + '_deadline_order')?.value
    const mode = preferences.find(row => row?.key === deadlineScope + '_order_mode')?.value
    return { deadlineOrder: orderAllowed(deadline) ? deadline : 'asc', orderMode: rankedMode(mode) ? mode : 'deadline' }
  }

  function clearPending() {
    try { storage.removeItem(storageKey(identityId(state.user))) } catch {
      state.notice = '服务器结果已确认，但浏览器临时记录未能清除；请保留已保存的任务链接。'
    }
    state.pending = null
  }

  async function open(id) {
    if (disposed) return
    const previousOwner = assistantSession && state.user && identityId(state.user)
    persistAssistantSession()
    const operation = start('loading')
    Object.assign(state, { user: null, inbox: [], storageWarning: '', description: '', savedTask: null, savedCandidateTaskId: null, stepOrdering: null, draft: emptyDraft(),
      selectedCandidateId: null, suggestion: null, pending: null, suggestionRequest: null, suggestionSettled: false,
      notice: '', recoveryError: false, messages: [], conversationId: null, chatRetry: null, chatPreview: null,
      candidateQueue: [], activeQueueId: null, replaceTargetId: null, candidateDecision: null, batchSaveProgress: null, batchSavedResult: null })
    try {
      // If the authenticated Assistant route just opened, try verifying identity even in offline mode.
      if (!assistantSession || id !== undefined) requireOnline()
      const user = await api.getMe({ signal: operation.signal })
      if (!current(operation)) return
      const owner = identityId(user)
      if (assistantSession && previousOwner && previousOwner !== owner) clearAssistant({ all: true })
      state.user = user
      if (id !== undefined) {
        if (!taskId(id)) throw flowError('INVALID_TASK_ID')
        const saved = await api.getTask(id, { signal: operation.signal })
        if (!current(operation)) return
        if (!Number.isSafeInteger(saved?.id) || String(saved.id) !== id || !Array.isArray(saved.steps)) throw flowError('INVALID_RESPONSE')
        state.savedTask = saved
        if (deadlineScope === 'step') {
          const options = { signal: operation.signal }
          const [settings, ordering] = await Promise.allSettled([readOrderSettings(options), api.getStepOrder(id, options)])
          if (current(operation)) {
            Object.assign(state, settings.status === 'fulfilled' ? settings.value : { deadlineOrder: 'asc', orderMode: 'deadline' })
            if (ordering.status === 'fulfilled') state.stepOrdering = validateStepOrdering(ordering.value, saved.steps)
            if (settings.status === 'rejected' || ordering.status === 'rejected') {
              state.notice = '暂时无法恢复微步骤排序设置，请刷新任务重试。'
            }
          }
        }
      } else {
        try {
          const raw = storage.getItem(storageKey(owner))
          if (raw !== null) {
            const restored = JSON.parse(raw)
            if (restored.userId !== owner || !UUID.test(restored.key)
                || (restored.candidate !== undefined && restored.candidate !== true)) throw flowError('BROKEN_PENDING')
            const payload = normalizeDraft(restored.payload)
            const queueId = typeof restored.queueId === 'string' ? restored.queueId : undefined
            state.pending = freezePending(owner, restored.key, payload, restored.candidate, queueId)
            state.draft = cloneDraft(payload)
            state.notice = '上次保存的结果尚待确认。重试会核对同一次请求，不会新建一份重复任务。'
          }
        } catch {
          state.recoveryError = true
          throw flowError('BROKEN_PENDING')
        }
        if (assistantSession) {
          try {
            for (const key of storageKeys(storage)) {
              if (key?.startsWith?.(ASSISTANT_SESSION_PREFIX) && key !== assistantSessionKey(owner)) removeStorageKey(storage, key)
            }
          } catch {}
          restoreAssistantSession(owner)
          if (state.pending) restorePendingQueueItem()
        }
        if (chatJobs) await restoreChat(owner, operation)
      }
    } catch (error) { report(operation, error) } finally { finish(operation) }
  }

  async function generate({ retry = false, forceNew = false } = {}) {
    if (!mayAct() || state.pending) return
    if (retry && (!suggestionJobs || (!state.suggestionRequest && !state.suggestionSettled))) return
    const operation = start('generating')
    state.notice = ''
    try {
      requireOnline()
      const originalDescription = state.description
      const description = text(originalDescription)
      if (!validText(description, 2000)) throw flowError('INVALID_DESCRIPTION')
      const latest = await api.getMe({ signal: operation.signal })
      if (!current(operation)) return
      if (identityId(latest) !== identityId(state.user)) {
        clearAssistant()
        state.user = null
        throw flowError('IDENTITY_CHANGED')
      }
      if (suggestionJobs && state.description !== originalDescription) return
      const suggestion = suggestionJobs ? await generateJob(description, { retry, forceNew }, operation) :
        await api.suggest(description, { signal: operation.signal })
      if (!current(operation) || operation.signal.aborted || suggestion === undefined) return
      const draft = normalizeDraft(suggestion)
      if (!draft.stepEstimatedMinutes && positiveNumber(suggestion.suggestedTimeboxSeconds)) {
        const firstMinutes = Math.min(720, Math.max(1, Math.ceil(suggestion.suggestedTimeboxSeconds / 60)))
        draft.stepEstimatedMinutes = [firstMinutes, ...draft.steps.slice(1).map(() => null)]
      }
      if (assistantSession) {
        syncDraftToActiveItem()
        state.batchSavedResult = null
        const { suggestedTimeboxSeconds, reason } = suggestion
        const item = makeQueueItem({ source: 'suggestion', draft, suggestionMeta: { suggestedTimeboxSeconds, reason } })
        item.userPrompt = description
        state.candidateQueue.push(item)
        if (!state.candidateDecision) linkIncoming(item)
        loadQueueItemIntoEditor(item)
        persistAssistantSession()
      } else {
        state.draft = draft
        state.selectedCandidateId = null
        state.suggestion = suggestion
      }
      state.notice = '建议已生成。可以修改标题和步骤，再确认保存。'
    } catch (error) {
      if (!operation.signal.aborted) report(operation, error)
    } finally { finish(operation) }
  }

  async function generateJob(description, { retry, forceNew }, operation) {
    const previous = retry ? state.suggestionRequest : null
    const snapshot = previous ?? Object.freeze({ id: createRequestKey(), description, forceNew: forceNew || state.suggestionSettled })
    if (snapshot.description !== description || operation.signal.aborted) return
    if (!UUID.test(snapshot.id)) throw flowError('INVALID_REQUEST')
    state.suggestionRequest = snapshot
    state.suggestionSettled = false
    const options = { signal: operation.signal }
    const settle = () => {
      state.suggestionRequest = null
      state.suggestionSettled = true
    }
    try {
      const { status, data } = await api.submitSuggestionJob(snapshot.description, snapshot.id, { ...options, forceNew: snapshot.forceNew })
      operation.signal.throwIfAborted()
      if (status === 200) {
        settle()
        return data
      }
      if (status !== 202 || data?.requestId !== snapshot.id || !UUID.test(data.jobId) || !activeSuggestionJob(data.status)) {
        throw flowError('INVALID_RESPONSE')
      }
      for (let attempt = 0; attempt < suggestionPollLimit; attempt++) {
        await waitForSuggestionPoll(suggestionPollInterval, operation.signal)
        const job = await api.getSuggestionJob(snapshot.id, options)
        operation.signal.throwIfAborted()
        if (job?.requestId !== snapshot.id || job.jobId !== data.jobId) throw flowError('INVALID_RESPONSE')
        if (activeSuggestionJob(job.status)) continue
        if (job.status === 'SUCCEEDED') {
          settle()
          return job.result
        }
        if (job.status === 'FAILED' || job.status === 'REJECTED') {
          settle()
          throw flowError(job.errorCode || 'INVALID_RESPONSE')
        }
        throw flowError('INVALID_RESPONSE')
      }
      state.notice = '生成仍在处理中，可以稍后重试这次生成。'
    } catch (error) {
      const status = error.response?.status
      const knownHttpFailure = status >= 400 && status < 500 && status !== 408
      if (current(operation) && !operation.signal.aborted &&
          (knownHttpFailure || terminalSuggestionErrors.has(error.response?.data?.code) ||
            modelRateLimitMessage(error.response?.data?.code))) {
        settle()
      }
      throw error
    }
  }

  function storeChat(snapshot) {
    state.chatRetry = snapshot
    try { storage.setItem(chatStorageKey(snapshot.owner), snapshot.key) }
    catch { state.notice = '本次对话只能在当前页面恢复。' }
  }

  function clearChat(snapshot) {
    if (state.chatRetry?.key !== snapshot.key) return
    state.chatRetry = null
    try {
      const key = chatStorageKey(snapshot.owner)
      if (storage.getItem(key) === snapshot.key) storage.removeItem(key)
    } catch { state.notice = '浏览器未能清除本次对话的恢复记录。' }
  }

  function acceptChat(response, index, snapshot, thinkingSteps = []) {
    if (snapshot && (response?.requestId !== snapshot.key || !UUID.test(response.jobId)
        || !['SUCCEEDED', 'PARTIALLY_SUCCEEDED'].includes(response.status))) invalidChat()
    const reply = chatResponse(response, !!snapshot)
    if (thinkingSteps.length) reply.thinking = thinkingSteps
    if (index !== undefined) state.messages[index].status = 'sent'
    state.messages.push(reply)
    state.conversationId = reply.conversationId
    if (snapshot) clearChat(snapshot)
    else state.chatRetry = null
    if (index !== undefined && text(state.description) === state.messages[index].text) state.description = ''
    if (assistantSession) {
      if (state.replaceTargetId && !state.candidateDecision) {
        syncDraftToActiveItem()
        const tool = reply.tools.find(tool => tool.kind === 'candidate')
        const incoming = tool && makeAgentQueueItems(tool).find(item => !queueItem(item.id))
        if (incoming && isPendingItem(queueItem(state.replaceTargetId))) {
          incoming.userPrompt = state.messages[index]?.text ?? snapshot?.request?.message ?? ''
          incoming.checked = true
          state.candidateQueue.push(incoming)
          linkIncoming(incoming)
          loadQueueItemIntoEditor(incoming)
        } else state.replaceTargetId = null
      }
      persistAssistantSession()
    }
  }

  function readChatJob(job, snapshot) {
    if (job?.requestId !== snapshot.key || !UUID.test(job.jobId)) invalidChat()
    if (activeSuggestionJob(job.status)) return null
    if (job.resultAvailability === 'EXPIRED' || job.resultAvailability === 'INVALIDATED') {
      throw flowError(job.resultAvailability === 'EXPIRED' ? 'CHAT_RESULT_EXPIRED' : 'CHAT_RESULT_UNAVAILABLE')
    }
    if (failedChatJob(job.status)) {
      throw Object.assign(flowError(job.errorCode || 'INVALID_CHAT_RESPONSE'), { job })
    }
    if (!job.result || job.result.jobId !== job.jobId || job.result.status !== job.status) invalidChat()
    return job.result
  }

  function handleChatError(error, snapshot) {
    if (!snapshot) return
    const data = error.response?.data || error.data || error.job
    const code = data?.code || error.code
    if (terminalChatErrors.has(code) || (data?.requestId === snapshot.key && failedChatJob(data.status))
        || (error.response?.status === 409 && code === 'IDEMPOTENCY_KEY_REUSED')) clearChat(snapshot)
  }

  async function restoreChat(owner, operation) {
    let key
    try { key = storage.getItem(chatStorageKey(owner)) } catch { return }
    if (!UUID.test(key)) return
    const snapshot = { key, owner }
    state.chatRetry = snapshot
    try {
      const job = await api.getChatJob(key, { signal: operation.signal })
      if (!current(operation) || !await checkIdentity(operation)) return
      const result = readChatJob(job, snapshot)
      if (result) acceptChat(result, undefined, snapshot)
    } catch (error) {
      if (!current(operation)) return
      handleChatError(error, snapshot)
      if (error.response?.status !== 404) report(operation, error)
    }
  }

  async function sendChat({ retry = false, context } = {}) {
    if (!mayAct() || state.pending) return
    const previous = retry ? state.chatRetry : null
    if (retry && !previous || chatJobs && !retry && state.chatRetry) return
    const input = previous?.request?.message || previous?.message || text(state.description)
    const operation = start('chatting')
    state.notice = ''
    chatIndex = undefined
    let index = previous?.index
    let snapshot = chatJobs ? previous : null
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      if (chatJobs && snapshot && snapshot.owner !== identityId(state.user)) return
      if (!chatJobs || !retry) {
        if (!validText(input, 2000)) throw flowError('INVALID_DESCRIPTION')
      }
      const options = { signal: operation.signal }
      if (snapshot) {
        try {
          const job = await api.getChatJob(snapshot.key, options)
          if (!current(operation) || !await checkIdentity(operation)) return
          const recovered = readChatJob(job, snapshot)
          if (recovered) acceptChat(recovered, index, snapshot)
          else state.notice = '这次对话仍在处理，可稍后查询。'
          return
        } catch (error) {
          if (!current(operation)) return
          if (error.response?.status !== 404) throw error
          if (!snapshot.request) {
            clearChat(snapshot)
            throw flowError('CHAT_JOB_NOT_FOUND')
          }
        }
      }
      if (index === undefined) {
        state.messages = state.messages.slice(-38)
        index = state.messages.push({ role: 'user', text: input, status: 'pending' }) - 1
      } else state.messages[index].status = 'pending'
      chatIndex = index
      const request = previous?.request || { message: input, ...(state.conversationId ? { conversationId: state.conversationId } : {}),
        ...(context ? { context: { ...context } } : {}) }
      if (chatJobs) {
        snapshot = snapshot || { owner: identityId(state.user), key: createRequestKey(), index, request: Object.freeze(request) }
        storeChat(snapshot)
        options.requestId = snapshot.key
      } else state.chatRetry = { message: input, index, request }
      if (streamChat) state.chatPreview = { text: '', tools: [], stage: null, thinkingSteps: [],
        thinkingOpen: true, thinkingUserToggled: false, thinkingChars: 0 }
      const response = streamChat
        ? await api.chatStream(request, { ...options, onEvent: event => updateChatPreview(operation, event) })
        : await api.chat(request, options)
      if (!current(operation)) return
      const thinkingSteps = snapshotThinkingSteps(state.chatPreview)
      state.chatPreview = null
      if (!await checkIdentity(operation)) return
      if (snapshot && activeSuggestionJob(response?.status)) {
        readChatJob(response, snapshot)
        state.notice = '这次对话仍在处理，可稍后查询。'
        return
      }
      acceptChat(response, index, snapshot, thinkingSteps)
    } catch (error) {
      if (current(operation)) {
        if (index !== undefined && state.messages[index]?.role === 'user') state.messages[index].status = 'failed'
        if (chatJobs) handleChatError(error, snapshot)
        else if (modelRateLimitMessage(error.response?.data?.code || error.code)) state.chatRetry = null
        if (!assistantSession && ((error.response?.status === 403 && error.response?.data?.code !== 'ADMISSION_DENIED')
            || error.code === 'FORBIDDEN')) { clearAssistant(); state.user = null }
        report(operation, error)
        persistAssistantSession()
      }
    } finally {
      if (current(operation)) {
        chatIndex = undefined
        state.chatPreview = null
        finish(operation)
      }
    }
  }

  async function receiveWorkspaceMessages(marker) {
    if (!state.user || state.busy || state.recoveryError) return
    const key = inboxPrefix + identityId(state.user)
    try {
      const entries = JSON.parse(storage.getItem(key) || '[]')
      if (!entries.length) return
      for (const entry of entries) {
        if (!state.inbox.some(item => item.id === entry.id)) state.inbox.push(entry)
      }
      persistAssistantSession()
      if (state.storageWarning) return
      storage.removeItem(key)
      const index = state.inbox.findIndex(item => marker ? item.id === marker : item.prefill === true)
      if (index >= 0 && !state.description.trim() && !state.chatRetry) {
        const [entry] = state.inbox.splice(index, 1)
        await consumeWorkspaceDescription(entry.message, { autoSend: !entry.prefill })
      }
    } catch {
      state.storageWarning = '无法读取工作台消息，请检查本标签页存储。'
    }
  }

  async function useInboxMessage(index, send) {
    if (!mayAct() || state.pending || !state.inbox[index] || (send && state.chatRetry)) return
    const [entry] = state.inbox.splice(index, 1)
    if (state.description.trim()) state.inbox.push({ id: entry.id, message: state.description })
    state.description = ''
    await consumeWorkspaceDescription(entry.message, { autoSend: send })
  }

  async function consumeWorkspaceDescription(description, { autoSend = false } = {}) {
    if (disposed || !state.user || state.busy || state.recoveryError || typeof description !== 'string') return false
    if (state.description.trim()) {
      state.inbox.push({ id: createRequestKey(), message: description })
      persistAssistantSession()
      return false
    }
    if (!state.candidateDecision && !state.chatRetry) state.replaceTargetId = null
    state.description = description
    persistAssistantSession()
    if (state.storageWarning) return false
    if (!autoSend || !text(description)) return false
    if (!state.online) {
      state.notice = '当前网络已断开，已填入任务描述，恢复连接后请手动发送。'
      return false
    }
    if (state.pending) {
      state.notice = '上次保存的结果尚待确认，已填入新任务描述，请先处理保存后再发送。'
      return false
    }
    if (chatJobs && state.chatRetry) {
      state.notice = '上次对话仍在恢复中，已填入新任务描述，请先查询或重试上次对话后再发送。'
      return false
    }
    await sendChat()
    return true
  }

  function updateChatPreview(operation, { type, data }) {
    if (!current(operation) || !state.chatPreview) return
    const preview = state.chatPreview
    if (type === 'reasoning') {
      if (typeof data?.text !== 'string' || !positiveNumber(data.round)) invalidChat()
      if (!data.text) return
      if (preview.thinkingChars < MAX_PREVIEW_THINKING_CHARS) {
        const chunk = data.text.slice(0, MAX_PREVIEW_THINKING_CHARS - preview.thinkingChars)
        preview.thinkingChars += chunk.length
        const last = preview.thinkingSteps.at(-1)
        if (last?.kind === 'thought' && last.round === data.round) last.text += chunk
        else preview.thinkingSteps.push({ kind: 'thought', round: data.round, label: thinkingRoundLabel(data.round), text: chunk })
      }
    } else if (type === 'delta') {
      if (typeof data.text !== 'string' || preview.text.length + data.text.length > 8000) invalidChat()
      preview.text += data.text
      if (data.text.length && !preview.thinkingUserToggled) preview.thinkingOpen = false
    } else if (type === 'tool' && Object.hasOwn(toolNames, data.toolName)) {
      const name = toolNames[data.toolName]
      if (data.phase === 'running') {
        if (preview.tools.length >= 4) invalidChat()
        preview.text = ''
        preview.tools.push({ name, phase: 'running' })
        preview.thinkingSteps.push({ kind: 'tool', toolName: data.toolName, name, phase: 'running' })
      } else if (data.phase === 'finished') {
        const tool = preview.tools.find(tool => tool.name === name && tool.phase === 'running')
        if (tool) tool.phase = 'finished'
        const step = preview.thinkingSteps.find(step => step.kind === 'tool' && step.toolName === data.toolName && step.phase === 'running')
        if (step) step.phase = 'finished'
      }
    } else if (type === 'stage' && agentStages.has(data?.stage)) {
      if (!positiveNumber(data.round) || !nonNegativeInt(data.elapsedMs)) return
      const code = data.code == null ? null : (stageCodes.has(data.code) ? data.code : null)
      preview.stage = { stage: data.stage, round: data.round, code, elapsedMs: data.elapsedMs }
      if (data.stage === 'OUTPUT_REPAIRING') preview.text = ''
    }
  }

  function togglePreviewThinking() {
    if (!state.chatPreview) return
    state.chatPreview.thinkingOpen = !state.chatPreview.thinkingOpen
    state.chatPreview.thinkingUserToggled = true
  }

  function cancelChat(offline = false) {
    if (!streamChat || state.busy !== 'chatting') return
    sequence++
    controller?.abort()
    if (state.messages[chatIndex]?.role === 'user') state.messages[chatIndex].status = offline ? 'failed' : 'cancelled'
    chatIndex = undefined
    state.chatPreview = null
    state.busy = ''
    state.notice = offline ? '' : chatJobs ? '已停止接收，可查询本次对话结果。' : '本次生成已取消。'
    state.error = offline ? message(flowError('OFFLINE')) : ''
    persistAssistantSession()
  }

  function resolveChatCandidateTarget(requestId, pathIndex = null) {
    const tool = state.messages.flatMap(entry => entry.tools || [])
      .find(item => item.kind === 'candidate' && item.requestId === requestId)
    if (!tool) return null
    if (tool.paths?.length > 1) {
      const targetIndex = nonNegativeInt(pathIndex) && pathIndex < tool.paths.length ? pathIndex : 0
      return { tool, targetIndex, targetId: expandedPathQueueId(requestId, targetIndex), isMultiPath: true }
    }
    return { tool, targetIndex: null, targetId: requestId, isMultiPath: false }
  }

  function isChatCandidateSelected(requestId, pathIndex = null) {
    const target = resolveChatCandidateTarget(requestId, pathIndex)
    const id = target?.targetId ?? (pathIndex != null ? expandedPathQueueId(requestId, pathIndex) : requestId)
    const item = queueItem(id)
    return !!item && (item.checked || item.status === 'saved')
  }

  function adoptChatCandidate({ tool, targetIndex, targetId, isMultiPath }) {
    let item = queueItem(targetId)
    if (!item) {
      if (isMultiPath ? tool.paths[targetIndex].savedTaskId : tool.savedTaskId) return false
      item = isMultiPath ? makeAgentQueueItems(tool)[targetIndex] : makeQueueItem({ source: 'agent', tool })
      const replyIndex = state.messages.findIndex(entry => entry.tools?.includes(tool))
      const prompt = state.messages[replyIndex - 1]
      item.userPrompt = prompt?.role === 'user' ? prompt.text : ''
      item.checked = true
      state.candidateQueue.push(item)
    } else if (item.status === 'discarded') {
      Object.assign(item, { status: 'pending', checked: true, error: '' })
    }
    focusQueueItem(item)
    return true
  }

  function toggleChatCandidate(requestId, pathIndex = null) {
    if (!mayEditQueue()) return false
    const target = resolveChatCandidateTarget(requestId, pathIndex)
    if (!target) return false
    const existing = queueItem(target.targetId)
    if (!existing || existing.status === 'discarded') return adoptChatCandidate(target)
    if (isPendingItem(existing)) {
      state.error = ''
      toggleQueueChecked(existing.id)
      if (existing.checked) focusQueueItem(existing)
      return existing.checked
    }
    return false
  }

  async function useChatCandidate(requestId, pathIndex = null) {
    if (!mayAct() || state.pending) return
    const target = resolveChatCandidateTarget(requestId, pathIndex)
    if (!target) return
    const { tool } = target
    const operation = start('reading')
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      if (assistantSession) {
        adoptChatCandidate(target)
      } else {
        state.draft = normalizeDraft(tool.candidate)
        state.selectedCandidateId = requestId
        selectedCandidateIsDurable = tool.durable
        state.suggestion = null
        state.notice = '候选已放入编辑区，尚未保存。请核对后点击“确认保存任务”。'
      }
    } catch (error) { report(operation, error) } finally { finish(operation) }
  }

  function discardChatCandidate() {
    if (assistantSession) return discardQueueItem(state.activeQueueId)
    if (!mayAct() || state.pending || !state.selectedCandidateId) return
    state.draft = emptyDraft()
    state.selectedCandidateId = null
    state.notice = '已放弃候选草稿。'
  }

  function clearAssistant({ all = false } = {}) {
    if (assistantSession) {
      if (state.user) {
        try { storage.removeItem(assistantSessionKey(identityId(state.user))) } catch {}
      }
      if (all) clearAssistantSessions(storage)
    }
    Object.assign(state, { inbox: [], messages: [], conversationId: null, chatRetry: null, chatPreview: null, draft: emptyDraft(),
      selectedCandidateId: null, suggestion: null,
      suggestionRequest: null, suggestionSettled: false, description: '',
      candidateQueue: [], activeQueueId: null, replaceTargetId: null, candidateDecision: null, batchSaveProgress: null, batchSavedResult: null })
  }

  function focusQueueItem(item) {
    state.batchSavedResult = null
    if (item.id !== state.activeQueueId) {
      syncDraftToActiveItem()
      loadQueueItemIntoEditor(item)
      state.error = ''
    }
    persistAssistantSession()
  }

  const mayEditQueue = () => assistantSession && mayAct() && !state.pending

  function selectQueueItem(id) {
    const item = queueItem(id)
    if (mayEditQueue() && item) focusQueueItem(item)
  }

  function selectQueuePath(id, pathIndex) {
    const item = queueItem(id)
    if (!mayEditQueue() || !isPendingItem(item) || !nonNegativeInt(pathIndex) || !item.paths[pathIndex]) return
    syncDraftToActiveItem()
    item.selectedPathIndex = pathIndex
    loadQueueItemIntoEditor(item)
    state.error = ''
    persistAssistantSession()
  }

  function toggleQueueChecked(id) {
    const item = queueItem(id)
    if (!mayEditQueue() || !isPendingItem(item)) return
    item.checked = !item.checked
    persistAssistantSession()
  }

  function addManualQueueItem() {
    if (!mayEditQueue()) return
    const item = makeQueueItem({ source: 'manual', draft: emptyDraft() })
    state.candidateQueue.push(item)
    focusQueueItem(item)
  }

  function discardQueueItem(id) {
    const item = queueItem(id)
    if (!mayEditQueue() || !isPendingItem(item)) return
    Object.assign(item, { status: 'discarded', checked: false, error: '' })
    shelf?.write(item)
    state.error = ''
    persistAssistantSession()
  }

  function restoreQueueItem(id) {
    const item = queueItem(id)
    if (!mayEditQueue() || item?.status !== 'discarded') return
    Object.assign(item, { status: 'pending', checked: true })
    focusQueueItem(item)
  }

  function resetConversation() {
    if (!mayEditQueue()) return false
    try { storage.removeItem(chatStorageKey(identityId(state.user))) } catch {}
    for (const item of state.candidateQueue) if (isPendingItem(item)) shelf?.write({ ...item, status: 'discarded' })
    clearAssistant()
    state.error = ''
    state.notice = ''
    return true
  }

  async function saveDraft(operation, payload, item) {
    let createdHere = false
    let postStarted = false
    try {
      const latest = await api.getMe({ signal: operation.signal })
      if (!current(operation)) return
      const owner = identityId(state.user)
      if (identityId(latest) !== owner) { clearAssistant(); state.user = null; throw flowError('IDENTITY_CHANGED') }
      if (!state.pending) {
        const candidate = !!state.selectedCandidateId && selectedCandidateIsDurable
        const key = candidate ? state.selectedCandidateId : createRequestKey()
        if (!UUID.test(key)) throw flowError('LOCAL_STORAGE')
        const pending = freezePending(owner, key, payload, candidate, item?.id)
        let existing
        try { existing = storage.getItem(storageKey(owner)) } catch { throw flowError('LOCAL_STORAGE') }
        if (existing !== null) throw flowError('SAVE_IN_PROGRESS')
        const persist = () => {
          if (!current(operation)) throw flowError('LOCAL_STORAGE')
          try {
            const raw = JSON.stringify(pending)
            storage.setItem(storageKey(owner), raw)
            if (storage.getItem(storageKey(owner)) !== raw) throw flowError('LOCAL_STORAGE')
          } catch { throw flowError('LOCAL_STORAGE') }
          return () => {
            if (storage.getItem(storageKey(owner)) === JSON.stringify(pending)) storage.removeItem(storageKey(owner))
          }
        }
        if (shelf) {
          if (String(shelf.owner) !== owner) throw flowError('IDENTITY_CHANGED')
          try { await shelf.beginSubmit(item?.id ?? manualId, persist) }
          catch (failure) {
            if (failure.code === 'DRAFT_CONFLICT') throw failure
            throw flowError('LOCAL_STORAGE')
          }
          if (!current(operation)) return
        } else persist()
        state.pending = pending
        createdHere = true
      }
      postStarted = true
      const { payload: submitted, key, candidate } = state.pending
      const saved = await api.createTask(submitted, key, { signal: operation.signal, ...(candidate ? { candidate: true } : {}) })
      if (!current(operation)) return
      let savedId
      let verifiedTask = null
      if (candidate) {
        if (!/^[a-f0-9]{64}$/.test(saved?.operationId ?? '')) throw flowError('INVALID_RESPONSE')
        const result = chatTool(saved.toolResult, true)
        if (result.kind !== 'saved') throw flowError('INVALID_RESPONSE')
        savedId = String(result.task.id)
        if (!assistantSession) state.savedCandidateTaskId = savedId
        // Confirmation committed. A detail read failure must never trigger another create.
        try {
          const details = await api.getTask(savedId, { signal: operation.signal })
          if (String(details?.id) === savedId && Array.isArray(details.steps)) verifiedTask = details
        } catch {
          // Launch can retry the read independently using savedId.
          verifiedTask = null
        }
        if (!current(operation)) return
      } else {
        if (!Number.isSafeInteger(saved?.id) || saved.id <= 0 || !Array.isArray(saved.steps)) throw flowError('INVALID_RESPONSE')
        verifiedTask = saved
        if (!assistantSession) state.savedTask = saved
        savedId = String(saved.id)
      }
      if (!assistantSession) clearPending()
      if (item && verifiedTask) item.savedTask = verifiedTask
      return { savedId, task: verifiedTask }
    } catch (error) {
      // A rejected replay or identity check cannot disprove a previous unknown commit.
      if (current(operation) && postStarted && state.pending) {
        const { status, data } = error.response ?? {}
        if (state.pending.candidate && ((status === 409 && data?.code === 'CONFIRMATION_CONFLICT')
            || (status === 404 && data?.code === 'CONFIRMATION_NOT_FOUND')
            || (status === 410 && data?.code === 'CONFIRMATION_INVALIDATED'))) {
          const key = state.pending.key
          for (const entry of state.messages) {
            entry.tools = entry.tools?.map(tool => tool.requestId === key
              ? { name: tool.name, kind: 'error', summary: message(error) } : tool)
          }
          clearPending()
          if (!assistantSession) {
            state.selectedCandidateId = null
            state.draft = emptyDraft()
          }
        } else if (createdHere && [400, 403].includes(status)) {
          clearPending()
          if (status === 400 && shelf) await shelf.rejected(item?.id ?? manualId,
            item ?? { id: manualId, source: 'manual', paths: [{ draft: payload }] })
        }
      }
      throw error
    }
  }

  function markQueueSaved(item, savedId) {
    Object.assign(item, { status: 'saved', savedTaskId: savedId, checked: false, error: '' })
    const targetRequestId = item.sourceRequestId ?? item.requestId
    if (!targetRequestId) return
    for (const entry of state.messages) {
      for (const tool of entry.tools ?? []) {
        if (tool.kind !== 'candidate' || tool.requestId !== targetRequestId) continue
        if (item.pathIndex != null && tool.paths?.[item.pathIndex]) tool.paths[item.pathIndex].savedTaskId = savedId
        else if (item.requestId && tool.requestId === item.requestId) {
          tool.savedTaskId = savedId
          if (item.paths.length > 1 && tool.paths?.[item.selectedPathIndex]) tool.paths[item.selectedPathIndex].savedTaskId = savedId
        }
      }
    }
  }

  function markQueueError(item, error) {
    if (item) Object.assign(item, { status: 'error', error: message(error) })
  }

  async function notifySaved(operation, savedId) {
    try { await onSaved(savedId) } catch {
      if (current(operation)) state.notice = assistantSession
        ? '任务已保存，可从队列打开任务详情。'
        : '任务已保存，请保留下方任务链接；地址栏暂未更新。'
    }
  }

  async function confirm() {
    if (!mayAct()) return
    let item = assistantSession ? activeQueueItem() : null
    if (item && !isPendingItem(item)) return
    const operation = start('saving')
    try {
      requireOnline()
      if (assistantSession) state.batchSavedResult = null
      if (assistantSession && !item) {
        item = makeQueueItem({ source: 'manual', draft: state.draft })
        state.candidateQueue.push(item)
        loadQueueItemIntoEditor(item)
      }
      syncDraftToActiveItem()
      const payload = state.pending?.payload || normalizeDraft(state.draft)
      if (item) {
        item.status = 'saving'
        persistAssistantSession()
      }
      const saved = await saveDraft(operation, payload, item)
      const savedId = saved?.savedId
      if (!current(operation) || !savedId) return
      if (item) {
        markQueueSaved(item, savedId)
        state.activeQueueId = item.id
        state.notice = '任务已保存。'
        persistAssistantSession()
        clearPending()
      } else {
        state.selectedCandidateId = null
        state.notice = '任务已保存。刷新此链接会重新从服务器读取。'
      }
      await notifySaved(operation, savedId)
      if (current(operation)) return saved
    } catch (error) {
      if (!current(operation)) return
      markQueueError(item, error)
      report(operation, error)
      persistAssistantSession()
    } finally { finish(operation) }
  }

  async function confirmSelected() {
    if (!assistantSession || !mayAct()) return
    syncDraftToActiveItem()
    const targets = state.candidateQueue.filter(item => item.checked && isPendingItem(item))
    if (!targets.length) return
    const recovery = state.pending ? activeQueueItem() : null
    if (state.pending && !targets.includes(recovery)) {
      state.error = '请先重试当前任务的保存，再确认其他任务。'
      return
    }
    if (recovery) targets.sort((a, b) => Number(b === recovery) - Number(a === recovery))
    const payloads = []
    for (const item of targets) {
      try { payloads.push(item === recovery ? state.pending.payload : normalizeDraft(item.paths[item.selectedPathIndex].draft)) }
      catch (error) {
        if (!recovery) loadQueueItemIntoEditor(item)
        markQueueError(item, error)
        state.notice = ''
        state.error = recovery ? '请先重试当前任务的保存，再修改未通过校验的任务。' : message(error)
        persistAssistantSession()
        return
      }
    }
    const operation = start('saving')
    state.notice = ''
    state.batchSavedResult = null
    let savedCount = 0
    const savedItems = []
    try {
      for (const [index, item] of targets.entries()) {
        state.batchSaveProgress = { current: index + 1, total: targets.length }
        if (item !== recovery) loadQueueItemIntoEditor(item)
        requireOnline()
        item.status = 'saving'
        persistAssistantSession()
        const saved = await saveDraft(operation, payloads[index], item)
        const savedId = saved?.savedId
        if (!current(operation) || !savedId) return
        markQueueSaved(item, savedId)
        savedCount++
        const draft = item.paths[item.selectedPathIndex].draft
        const ests = saved.task?.steps?.map(s => s.estimatedMinutes) ?? draft.stepEstimatedMinutes ?? []
        const allEst = ests.length === draft.steps.length && ests.every(v => Number.isSafeInteger(v) && v >= 1 && v <= 720)
        savedItems.push({
          id: savedId,
          queueId: item.id,
          title: saved.task?.title ?? draft.title,
          stepCount: saved.task?.steps?.length ?? draft.steps.length,
          totalMinutes: allEst ? ests.reduce((a, b) => a + b, 0) : null
        })
        persistAssistantSession()
        clearPending()
        await notifySaved(operation, savedId)
        if (!current(operation)) return
      }
      if (savedItems.length === 1) {
        const single = queueItem(savedItems[0].queueId)
        if (single) state.activeQueueId = single.id
      } else if (savedItems.length > 1) {
        state.batchSavedResult = { items: savedItems, partial: false, totalTargets: targets.length }
      }
      state.notice = `已保存 ${savedCount} 项任务。`
      persistAssistantSession()
    } catch (error) {
      if (!current(operation)) return
      markQueueError(activeQueueItem(), error)
      state.notice = `批量保存已停止，本次已保存 ${savedCount} / ${targets.length} 项任务。`
      report(operation, error)
      persistAssistantSession()
    } finally {
      if (current(operation)) state.batchSaveProgress = null
      finish(operation)
    }
  }

  const positiveId = value => Number.isSafeInteger(value) && value > 0
  const readableTask = (task, id) => {
    if (!positiveId(task?.id) || String(task.id) !== String(id) || !Array.isArray(task.steps)) throw flowError('INVALID_RESPONSE')
    return task
  }
  async function checkIdentity(operation) {
    let latest
    try { latest = await api.getMe({ signal: operation.signal }) }
    catch (error) {
      if (current(operation) && error.response?.status === 403) { clearAssistant(); state.user = null }
      throw error
    }
    if (!current(operation)) return false
    if (state.user && identityId(latest) !== identityId(state.user)) {
      clearAssistant()
      Object.assign(state, { user: null, savedTask: null, savedCandidateTaskId: null, items: [], nextBeforeId: null, nextCursor: null,
        taskOrderVersion: null, stepOrdering: null, listLoaded: false })
      throw flowError('IDENTITY_CHANGED')
    }
    identityId(latest)
    state.user = latest
    return true
  }

  async function loadTasks({ more = false, order, mode } = {}) {
    const deadlines = deadlineScope === 'task'
    const cursor = deadlines ? state.nextCursor : state.nextBeforeId
    if (disposed || state.busy || (more && (!state.listLoaded || cursor === null))) return
    const operation = start('listing')
    state.notice = ''
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      const options = { signal: operation.signal }
      let direction = state.deadlineOrder
      let displayMode = state.orderMode
      if (deadlines && !more) {
        if (orderAllowed(order)) {
          await api.setDeadlineOrder('task', order, options)
          direction = order
          if (displayMode !== 'deadline') await api.setOrderMode('task', 'deadline', options)
          displayMode = 'deadline'
        } else if (rankedMode(mode)) {
          if (mode !== displayMode) await api.setOrderMode('task', mode, options)
          displayMode = mode
        } else {
          const settings = await readOrderSettings(options)
          direction = settings.deadlineOrder
          displayMode = settings.orderMode
        }
        if (!current(operation)) return
        if (direction !== state.deadlineOrder || displayMode !== state.orderMode) {
          Object.assign(state, { deadlineOrder: direction, orderMode: displayMode, items: [], savedTask: null,
            nextCursor: null, taskOrderVersion: null, listLoaded: false })
        }
      }
      const query = deadlines
        ? { ...(displayMode === 'deadline' ? { deadlineOrder: direction } : { sort: displayMode }), cursor: more ? cursor : undefined }
        : { beforeId: more ? cursor : undefined }
      const page = await api.listTasks(query, options)
      if (!current(operation)) return
      if (!Array.isArray(page?.items) || page.items.some(item => !positiveId(item?.id))) throw flowError('INVALID_RESPONSE')
      if (deadlines ? page.nextCursor !== null && !/^[A-Za-z0-9_.-]{1,100}$/.test(page.nextCursor ?? '')
        : page.nextBeforeId !== null && !positiveId(page.nextBeforeId)) throw flowError('INVALID_RESPONSE')
      // Keep the server's order and cursor; the loaded row count is never a total.
      const items = more ? [...state.items] : []
      const ids = new Set(items.map(item => item.id))
      for (const item of page.items) if (!ids.has(item.id)) { items.push(item); ids.add(item.id) }
      state.items = items
      if (deadlines) {
        state.nextCursor = page.nextCursor
        state.taskOrderVersion = orderVersion(page.orderVersion) ? page.orderVersion : null
      }
      else state.nextBeforeId = page.nextBeforeId
      state.listLoaded = true
      if (!more) state.savedTask = null
    } catch (error) {
      if (more && current(operation) && error.response?.status === 409) {
        state.nextCursor = null
        state.error = '任务顺序已更新，请刷新列表后继续翻页。'
      } else report(operation, error)
    } finally { finish(operation) }
  }

  async function setSort(value) {
    const deadline = orderAllowed(value)
    if ((!deadline && !rankedMode(value)) || disposed || state.busy || !deadlineScope) return
    if (value === (state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode)) return
    if (deadlineScope === 'task') return loadTasks(deadline ? { order: value } : { mode: value })
    const operation = start('ordering')
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      const options = { signal: operation.signal }
      const mode = deadline ? 'deadline' : value
      if (deadline) await api.setDeadlineOrder('step', value, options)
      if (mode !== state.orderMode) await api.setOrderMode('step', mode, options)
      if (current(operation)) {
        state.orderMode = mode
        if (deadline) state.deadlineOrder = value
      }
    } catch (error) { report(operation, error) } finally { finish(operation) }
  }

  function validateStepOrdering(ordering, steps) {
    const ids = new Set(steps.map(step => step.id))
    const matches = order => Array.isArray(order) && order.length === ids.size
      && new Set(order).size === ids.size && order.every(id => ids.has(id))
    if (!orderVersion(ordering?.version) || !Array.isArray(ordering.links)
        || !matches(ordering.customIds) || !matches(ordering.randomIds)) throw flowError('INVALID_RESPONSE')
    return ordering
  }

  async function reorder(change) {
    if (disposed || state.busy || !state.user || !deadlineScope) return
    const taskScope = deadlineScope === 'task'
    const version = taskScope ? state.taskOrderVersion : state.stepOrdering?.version
    const task = state.savedTask
    if (!orderVersion(version) || (!taskScope && (!task || ['COMPLETED', 'CANCELLED'].includes(task.status)))) return
    const operation = start('ordering')
    let refresh = false
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      const options = { signal: operation.signal }
      const request = { ...change, version }
      if (taskScope) {
        await api.reorderTasks(request, options)
        if (!current(operation)) return
        Object.assign(state, { nextCursor: null, taskOrderVersion: null, listLoaded: false })
        refresh = true
      } else {
        const result = await api.reorderSteps(task.id, request, options)
        if (!current(operation)) return
        state.stepOrdering = validateStepOrdering(result, task.steps)
        if (change.action === 'SHUFFLE' && state.orderMode !== 'random') {
          await api.setOrderMode('step', 'random', options)
          if (current(operation)) state.orderMode = 'random'
        }
      }
    } catch (error) {
      if (current(operation) && error.response?.status === 409) {
        state.error = '顺序已变化，或可重排的项目不足。请刷新后再操作。'
      } else report(operation, error)
    } finally { finish(operation) }
    if (refresh) await loadTasks(change.action === 'SHUFFLE' ? { mode: 'random' } : {})
  }

  async function updateDeadline(stepId, deadlineAt) {
    const task = state.savedTask
    if (disposed || state.busy || !state.user || !task || ['COMPLETED', 'CANCELLED'].includes(task.status)) return
    const operation = start('updating')
    state.notice = ''
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      const result = await api.setDeadline(String(task.id), stepId, normalizeDeadline(deadlineAt), { signal: operation.signal })
      if (!current(operation)) return
      state.savedTask = readableTask(result, task.id)
      state.notice = deadlineAt ? '截止时间已保存。' : '截止时间已清除。'
    } catch (error) {
      if (current(operation) && error.response?.status === 409) {
        state.error = '任务或截止时间已变化，请刷新后重试。'
      } else report(operation, error)
    } finally { finish(operation) }
  }

  async function selectTask(id) {
    if (disposed || state.busy || !positiveId(id)) return
    const operation = start('reading')
    state.savedTask = null
    state.notice = ''
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      const task = await api.getTask(String(id), { signal: operation.signal })
      if (current(operation)) state.savedTask = readableTask(task, id)
    } catch (error) { report(operation, error) } finally { finish(operation) }
  }

  async function changeTask(action, stepId) {
    const task = state.savedTask
    if (disposed || state.busy || !state.user || !task || ['COMPLETED', 'CANCELLED'].includes(task.status)) return
    if (action === 'completeStep' && !task.steps.some(step => step.id === stepId && step.status === 'TODO')) return
    const operation = start('updating')
    state.notice = ''
    try {
      requireOnline()
      if (!await checkIdentity(operation)) return
      const options = { signal: operation.signal }
      const result = action === 'completeStep'
        ? await api.completeStep(String(task.id), String(stepId), options)
        : await api[action](String(task.id), options)
      if (!current(operation)) return
      state.savedTask = readableTask(result, task.id)
      state.items = state.items.map(item => item.id === result.id
        ? { ...item, status: result.status, version: result.version, updatedAt: result.updatedAt, completedAt: result.completedAt }
        : item)
      state.notice = action === 'completeStep' ? '微步骤已完成。父任务状态以服务器返回为准，需要单独确认完成。'
        : action === 'completeTask' ? '任务已完成，未完成的微步骤保持原状。' : '任务已取消。'
    } catch (error) {
      if (current(operation) && error.response?.status === 409) {
        state.error = action === 'cancelTask'
          ? '暂时无法取消：任务状态可能已变化，或仍有未结束的专注会话。请先处理该会话，再重新读取任务。'
          : '任务状态已变化，请重新读取后再操作。'
      } else report(operation, error)
    } finally { finish(operation) }
  }

  function setDraftStepDeadline(index, value) {
    if (!mayAct() || state.pending) return
    state.draft.stepDeadlines ??= state.draft.steps.map(() => null)
    state.draft.stepDeadlines[index] = value
  }
  function setDraftStepEstimate(index, value) {
    if (!mayAct() || state.pending || index < 0 || index >= state.draft.steps.length) return false
    if (value != null && (!Number.isSafeInteger(value) || value < 1 || value > 720)) return false
    state.draft.stepEstimatedMinutes ??= state.draft.steps.map(() => null)
    state.draft.stepEstimatedMinutes[index] = value ?? null
    if (state.draft.stepEstimatedMinutes.every(entry => entry == null)) delete state.draft.stepEstimatedMinutes
    syncDraftToActiveItem()
    persistAssistantSession()
    return true
  }
  function addStep() {
    if (!mayAct() || state.pending || state.draft.steps.length >= 5) return
    state.draft.steps.push('')
    state.draft.stepDeadlines?.push(null)
    state.draft.stepEstimatedMinutes?.push(null)
  }
  function removeStep(index) {
    if (!mayAct() || state.pending || state.draft.steps.length <= 2) return
    state.draft.steps.splice(index, 1)
    state.draft.stepDeadlines?.splice(index, 1)
    state.draft.stepEstimatedMinutes?.splice(index, 1)
    if (state.draft.stepEstimatedMinutes?.every(entry => entry == null)) delete state.draft.stepEstimatedMinutes
  }
  function setOnline(online) {
    state.online = online
    if (!online) cancelChat(true)
  }
  function dispose() {
    persistAssistantSession()
    disposed = true
    sequence++
    stopWatchingDescription?.()
    controller?.abort()
    if (state.busy === 'generating') state.busy = ''
    state.chatPreview = null
    if (state.busy === 'chatting') {
      if (state.messages[chatIndex]?.status === 'pending') state.messages[chatIndex].status = 'cancelled'
      chatIndex = undefined
      state.busy = ''
    }
  }
  return { state, recoverDraft, open, generate, sendChat, cancelChat, togglePreviewThinking, useChatCandidate, discardChatCandidate, confirm, addStep, removeStep, setOnline, dispose, loadTasks, selectTask,
    setReplaceTarget, clearCandidateDecision, applyReplaceCandidate, keepBothCandidates,
    selectQueueItem, selectQueuePath, toggleQueueChecked, toggleChatCandidate, isChatCandidateSelected,
    addManualQueueItem, discardQueueItem, restoreQueueItem,
    resetConversation, persistAssistantSession, confirmSelected, receiveWorkspaceMessages, useInboxMessage, consumeWorkspaceDescription,
    setDraftStepDeadline, setDraftStepEstimate, setSort, setDeadlineOrder: setSort, reorder, updateDeadline,
    completeStep: stepId => changeTask('completeStep', stepId),
    completeTask: () => changeTask('completeTask'), cancelTask: () => changeTask('cancelTask') }
}
