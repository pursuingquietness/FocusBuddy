export const statusLabels = { TODO: '待开始', IN_PROGRESS: '进行中', COMPLETED: '已完成', CANCELLED: '已取消' }
export const focusBuddyBase = '/focusbuddy'
export const wechatEnabled = import.meta.env?.VITE_FOCUSBUDDY_WECHAT_ENABLED === 'true'
export const DEFAULT_ICP_RECORD = '沪ICP备2026069627号'
export const ICP_RECORD_URL = 'https://beian.miit.gov.cn/'
export function resolveIcpRecord(env = import.meta.env) {
  const raw = env?.VITE_FOCUSBUDDY_ICP_RECORD
  if (raw === undefined) return DEFAULT_ICP_RECORD
  return typeof raw === 'string' ? raw.trim() : ''
}
export const icpRecord = resolveIcpRecord()

export const isActionableTask = task => task?.status === 'TODO' || task?.status === 'IN_PROGRESS'

export function formatTaskDate(value) {
  const date = new Date(value)
  return value && Number.isFinite(date.getTime())
    ? date.toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' }) : '—'
}

export const isActiveSession = session => ['RUNNING', 'PAUSED'].includes(session?.status)
export const isTerminalSession = session => ['ENDED', 'CANCELLED'].includes(session?.status)
export function focusSessionLabel(session) {
  if (session?.status === 'ENDED' && session.endReason === 'EXPIRED') return '已到期'
  return ({ RUNNING: '专注中', PAUSED: '已暂停', ENDED: '已结束', CANCELLED: '已取消' })[session?.status] || '未开始'
}
export function formatFocusTime(seconds) {
  const value = Math.max(0, Math.ceil(Number(seconds) || 0))
  return `${String(Math.floor(value / 60)).padStart(2, '0')}:${String(value % 60).padStart(2, '0')}`
}


export const isBusinessId = value => typeof value === 'string' && /^[1-9]\d{0,18}$/.test(value) && BigInt(value) <= 9223372036854775807n
const historyFailure = (code = 'INVALID_HISTORY_DATA') => { throw Object.assign(new Error(code), { code }) }
const safeNumberId = value => Number.isSafeInteger(value) && value > 0
const count = value => Number.isSafeInteger(value) && value >= 0
const instant = value => typeof value === 'string' && /^\d{4}-\d\d-\d\dT.+(?:Z|[+-]\d\d:\d\d)$/.test(value) && Number.isFinite(Date.parse(value))

export function formatHistoryTime(value) {
  return instant(value) ? new Date(value).toLocaleString('zh-CN', { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit' }) : '—'
}

export function historyDateInput(date) {
  return [String(date.getFullYear()).padStart(4, '0'), String(date.getMonth() + 1).padStart(2, '0'), String(date.getDate()).padStart(2, '0')].join('-')
}

export function historyTimeWindow(fromDate, toDate) {
  const midnight = value => {
    if (typeof value !== 'string' || !/^\d{4}-\d\d-\d\d$/.test(value)) historyFailure('INVALID_HISTORY_RANGE')
    const [year, month, day] = value.split('-').map(Number)
    const date = new Date(0)
    date.setFullYear(year, month - 1, day)
    date.setHours(0, 0, 0, 0)
    if (year < 1 || year > 9999 || historyDateInput(date) !== value || date.getUTCFullYear() < 1 || date.getUTCFullYear() > 9999) historyFailure('INVALID_HISTORY_RANGE')
    return date
  }
  const from = midnight(fromDate), to = midnight(toDate)
  to.setDate(to.getDate() + 1)
  to.setHours(0, 0, 0, 0)
  if (to.getFullYear() > 9999 || to.getUTCFullYear() > 9999 || to <= from || to - from > 366 * 86400000) historyFailure('INVALID_HISTORY_RANGE')
  return { from: from.toISOString(), to: to.toISOString() }
}

export function statisticsView(data, range) {
  const values = [data?.tasks?.completed_count, data?.sessions?.expired_count, data?.sessions?.user_ended_count, data?.self_reports?.started_count, data?.self_reports?.not_started_count]
  if (!instant(data?.from) || !instant(data?.to) || Date.parse(data.from) !== Date.parse(range.from) || Date.parse(data.to) !== Date.parse(range.to) || values.some(value => !count(value))) historyFailure()
  const [completed, expired, userEnded, started, notStarted] = values
  return { from: data.from, to: data.to, completed, expired, userEnded, started, notStarted }
}

export function feedbackView(data, taskId) {
  if (!Array.isArray(data?.items) || data.items.length > 20) historyFailure()
  const seen = new Set()
  return data.items.map(row => {
    if (!safeNumberId(row?.id) || !safeNumberId(row.taskId) || String(row.taskId) !== taskId || typeof row.reportedStarted !== 'boolean'
        || (row.sessionId != null && !safeNumberId(row.sessionId)) || !instant(row.createdAt) || seen.has(row.id)) historyFailure()
    seen.add(row.id)
    return { id: String(row.id), taskId, sessionId: row.sessionId == null ? null : String(row.sessionId), reportedStarted: row.reportedStarted, createdAt: row.createdAt }
  })
}

export const eventLabels = {
  TASK_CREATED: '任务已创建', TASK_COMPLETED: '任务已完成', TASK_CANCELLED: '任务已取消', STEP_COMPLETED: '微步骤已完成',
  SESSION_CREATED: '专注计划已保存', SESSION_STARTED: '专注已开始', SESSION_PAUSED: '专注已暂停', SESSION_RESUMED: '专注已恢复', SESSION_ENDED: '专注已结束', SESSION_CANCELLED: '专注已取消',
  USER_REPORTED_STARTED: '用户自述已启动', USER_REPORTED_NOT_STARTED: '用户自述未启动'
}
const stateNames = { ...statusLabels, CREATED: '未开始', RUNNING: '运行中', PAUSED: '已暂停', ENDED: '已结束' }
const payloadFields = {
  TASK_CREATED: ['initial_status', 'confirmation_source'], TASK_COMPLETED: ['from_status', 'to_status', 'source'], TASK_CANCELLED: ['from_status', 'to_status', 'source'], STEP_COMPLETED: ['from_status', 'to_status', 'source'],
  SESSION_CREATED: ['initial_status', 'duration_seconds'], SESSION_STARTED: ['start_at', 'due_at'], SESSION_PAUSED: ['remaining_seconds', 'paused_at', 'scheduled_due_at'], SESSION_RESUMED: ['due_at', 'remaining_seconds'],
  SESSION_ENDED: ['remaining_seconds', 'end_reason', 'scheduled_due_at', 'processed_at'], SESSION_CANCELLED: ['remaining_seconds', 'previous_status', 'scheduled_due_at', 'processed_at'],
  USER_REPORTED_STARTED: ['reported_started', 'source'], USER_REPORTED_NOT_STARTED: ['reported_started', 'source']
}

export function eventView(data, requestedId) {
  if (!isBusinessId(requestedId) || data?.event_id !== requestedId || !isBusinessId(data.task_id) || !instant(data.event_time)
      || typeof data.task_title !== 'string' || !data.task_title.trim() || [...data.task_title].length > 200 || !Object.hasOwn(statusLabels, data.current_task_status)
      || !Object.hasOwn(eventLabels, data.event_type) || (data.session_id != null && !isBusinessId(data.session_id))) historyFailure()
  const p = data.payload
  if (!p || p.schema_version !== 1 || typeof p !== 'object' || Array.isArray(p)) historyFailure()
  const type = data.event_type
  if (type.startsWith('SESSION_') && data.session_id == null) historyFailure()
  if (type.startsWith('USER_REPORTED_') && (typeof p.reported_started !== 'boolean' || p.reported_started !== (type === 'USER_REPORTED_STARTED'))) historyFailure()
  if (type === 'SESSION_ENDED' && (!['USER_ENDED', 'EXPIRED'].includes(p.end_reason) || (p.end_reason === 'EXPIRED' && (p.remaining_seconds !== 0 || !instant(p.scheduled_due_at))))) historyFailure()
  if (type === 'SESSION_CREATED' && (p.duration_seconds < 60 || p.duration_seconds > 7200)) historyFailure()
  if (['SESSION_PAUSED', 'SESSION_RESUMED'].includes(type) && p.remaining_seconds <= 0) historyFailure()
  if (type === 'TASK_CREATED' && (p.initial_status !== 'TODO' || p.confirmation_source !== 'USER_CONFIRMATION')) historyFailure()
  if (type === 'SESSION_CREATED' && p.initial_status !== 'CREATED') historyFailure()
  if (['TASK_COMPLETED', 'TASK_CANCELLED', 'STEP_COMPLETED'].includes(type) && (!['TODO', 'IN_PROGRESS'].includes(p.from_status) || p.to_status !== (type === 'TASK_CANCELLED' ? 'CANCELLED' : 'COMPLETED'))) historyFailure()
  const labels = { initial_status: '初始状态', from_status: '变更前状态', to_status: '变更后状态', previous_status: '取消前状态', confirmation_source: '确认来源', source: '记录来源', duration_seconds: '计划时长', remaining_seconds: '状态中剩余时间', start_at: '开始时间', due_at: '截止时间', paused_at: '暂停时间', scheduled_due_at: '原定截止时间', processed_at: '实际处理时间', end_reason: '结束原因', reported_started: '用户自述' }
  const facts = payloadFields[type].map(key => {
    let value = p[key]
    if (key === 'scheduled_due_at' && value === null) value = '无当前截止时间'
    else if (key.endsWith('_at')) { if (!instant(value)) historyFailure(); value = formatHistoryTime(value) }
    else if (key.endsWith('_seconds')) { if (!count(value)) historyFailure(); value = Math.floor(value / 60) + ' 分 ' + value % 60 + ' 秒' }
    else if (key.endsWith('_status')) { if (!Object.hasOwn(stateNames, value)) historyFailure(); value = stateNames[value] }
    else if (key === 'source') { if (value !== 'USER') historyFailure(); value = '用户明确操作' }
    else if (key === 'confirmation_source') { if (value !== 'USER_CONFIRMATION') historyFailure(); value = '用户明确确认' }
    else if (key === 'reported_started') { if (typeof value !== 'boolean') historyFailure(); value = value ? '已启动' : '未启动' }
    else if (key === 'end_reason') { if (!['EXPIRED', 'USER_ENDED'].includes(value)) historyFailure(); value = value === 'EXPIRED' ? '自然到期' : '用户手动结束' }
    return { label: labels[key], value }
  })
  return { id: data.event_id, time: data.event_time, type, label: eventLabels[type], taskId: data.task_id, title: data.task_title, taskStatus: data.current_task_status, sessionId: data.session_id ?? null, facts }
}

export function scheduleFeedbackSource(data, requestedId) {
  const evidence = eventView(data, requestedId)
  if (evidence.type !== 'USER_REPORTED_NOT_STARTED') historyFailure('NOT_STARTED_FEEDBACK_REQUIRED')
  if (!isActionableTask({ status: evidence.taskStatus })) historyFailure('FEEDBACK_TASK_INACTIVE')
  return evidence
}

export function historyError(error, section) {
  if (error?.response?.status === 404 && section === 'event') return '此记录不可见，请从任务反馈重新打开。'
  if (error?.response?.status === 404) return '此任务或反馈不可见，请重新读取任务列表。'
  if (error?.code === 'IDENTITY_CHANGED') return '当前身份已变化，旧内容已清除；请刷新页面后重试。'
  if (error?.code === 'FORBIDDEN' || error?.response?.status === 403) return '当前登录状态不可用，已清除旧内容，请刷新页面或重新登录。'
  if (error?.code === 'INVALID_HISTORY_RANGE') return '请选择有效的开始和结束日期，统计范围最多 366 天。'
  if (error?.code === 'INVALID_HISTORY_DATA') return '暂时无法显示这条记录，请重试。'
  return '暂时无法读取，请检查连接后重试。'
}


export const replyStyles = ['简短', '详细']
export function replyStyleValue(preferences) {
  const invalid = () => { throw Object.assign(new Error('Invalid preference response'), { code: 'INVALID_PREFERENCE_RESPONSE' }) }
  if (!Array.isArray(preferences) || preferences.some(row => typeof row?.key !== 'string' || !row.key.trim() || typeof row.value !== 'string' || row.source !== 'USER')) invalid()
  const matching = preferences.filter(row => row.key === 'reply_style')
  if (matching.length > 1 || (matching.length && !replyStyles.includes(matching[0].value))) invalid()
  return matching.length ? matching[0].value : null
}
