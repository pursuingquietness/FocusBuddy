import { reactive } from 'vue'
import { isTrustedUser } from '../api/focusbuddy.js'
import { isActiveSession as active, isTerminalSession as terminal } from '../constants/focusbuddy.js'

const positiveId = value => Number.isSafeInteger(value) && value > 0
const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
const problem = code => Object.assign(new Error(code), { code })
const freezeStart = (intent, key) => Object.freeze({ ...intent, body: Object.freeze({ ...intent.body }), key })
function startIntent(value) {
  if (!positiveId(value?.taskId) || !Number.isInteger(value.durationSeconds) || value.durationSeconds < 60 || value.durationSeconds > 7200
      || (value.stepId != null && !positiveId(value.stepId))) throw problem('INVALID_START')
  return { taskId: value.taskId, body: { durationSeconds: value.durationSeconds, ...(value.stepId != null ? { stepId: value.stepId } : {}) } }
}
function message(error) {
  const code = error.response?.status === 403 ? 'FORBIDDEN' : error.response?.data?.code || error.code
  return ({ INVALID_START: '请选择任务及 1–120 分钟的整数时长。', LOCAL_STORAGE: '无法保存本次请求记录，请检查浏览器存储后重试。',
    BROKEN_RECORD: '浏览器中的专注请求记录无法读取，已停止新建请求以免重复启动。',
    INVALID_RESPONSE: '暂时无法识别本次专注状态，请刷新后重试。', IDENTITY_CHANGED: '当前登录身份已变化，请刷新页面后继续。',
    FORBIDDEN: '当前登录状态不可用，请重新登录或刷新页面。', NOT_FOUND: '未找到可查看的记录。',
    CONFLICT: '专注或任务状态已变化，请重新读取后操作。', OFFLINE: '网络已断开，恢复连接后将重新核对服务端状态。' })[code]
    || '请求未能完成，请重新读取后核对结果。不会自动重发写入请求。'
}

export function createFocusSession(api, { storage, now = () => performance.now(), createRequestKey = () => crypto.randomUUID() } = {}) {
  const state = reactive({ user: null, session: null, task: null, feedback: null, pendingStart: null, pendingFeedback: null,
    remainingSeconds: 0, atDeadline: false, recoveryError: false, online: true, synchronized: false, loaded: false, busy: '', error: '', notice: '' })
  let disposed = false
  let sequence = 0
  let controller
  let quietController = null
  let owner = null
  let lastSessionId = null
  let sampledAt = 0
  let remainingAtSample = 0
  const storageKey = () => `focusbuddy:focus:v1:${owner}`
  const current = operation => operation.isCurrent()
  function saveRecord(required = false) {
    try { storage.setItem(storageKey(), JSON.stringify({ userId: owner, lastSessionId, pendingStart: state.pendingStart, pendingFeedback: state.pendingFeedback })) }
    catch { if (required) throw problem('LOCAL_STORAGE'); state.notice = '会话已从服务器确认，但浏览器临时记录未保存；刷新后可重新读取活跃会话。' }
  }
  function restoreRecord() {
    try {
      const raw = storage.getItem(storageKey())
      if (raw === null) return
      const record = JSON.parse(raw)
      if (record.userId !== owner || (record.lastSessionId != null && !positiveId(record.lastSessionId))) throw problem('BROKEN_RECORD')
      if (record.pendingStart) {
        const pending = record.pendingStart
        const normalized = startIntent({ taskId: pending.taskId, ...pending.body })
        if (!uuid(pending.key)) throw problem('BROKEN_RECORD')
        state.pendingStart = freezeStart(normalized, pending.key)
      }
      if (record.pendingFeedback) {
        const pending = record.pendingFeedback
        if (!positiveId(pending.taskId) || !positiveId(pending.sessionId) || typeof pending.reportedStarted !== 'boolean') throw problem('BROKEN_RECORD')
        state.pendingFeedback = pending
      }
      lastSessionId = record.lastSessionId ?? null
    } catch { state.recoveryError = true; throw problem('BROKEN_RECORD') }
  }
  async function identify(operation) {
    const user = await api.getMe({ signal: operation.signal })
    if (!current(operation)) return false
    if (!isTrustedUser(user)) throw problem('FORBIDDEN')
    if (state.user && state.user.id !== user.id) {
      clearContext()
      throw problem('IDENTITY_CHANGED')
    }
    state.user = user
    if (owner !== String(user.id)) { owner = String(user.id); state.recoveryError = false; restoreRecord() }
    if (state.recoveryError) throw problem('BROKEN_RECORD')
    return true
  }
  function clearContext() {
    Object.assign(state, { user: null, session: null, task: null, feedback: null, pendingStart: null, pendingFeedback: null,
      loaded: false, synchronized: false, recoveryError: false, remainingSeconds: 0, atDeadline: false, notice: '' })
    owner = null; lastSessionId = null
  }
  function abortQuietRefresh() {
    quietController?.abort()
    quietController = null
  }
  function begin(busy) {
    abortQuietRefresh()
    controller?.abort()
    controller = new AbortController()
    state.busy = busy; state.error = ''; state.synchronized = false
    const startedSequence = ++sequence
    return { signal: controller.signal, isCurrent: () => !disposed && sequence === startedSequence }
  }
  function finish(operation) { if (current(operation)) state.busy = '' }
  function report(operation, error) { if (current(operation)) state.error = message(error) }
  function tick() {
    if (disposed || !state.session) return
    state.remainingSeconds = state.session.status === 'RUNNING'
      ? Math.max(0, Math.ceil((remainingAtSample - Math.max(0, now() - sampledAt)) / 1000)) : state.session.remainingSeconds
    state.atDeadline = state.session.status === 'RUNNING' && state.remainingSeconds === 0
  }
  function accept(session) {
    if (!positiveId(session?.id) || !positiveId(session.taskId) || !['RUNNING', 'PAUSED', 'ENDED', 'CANCELLED'].includes(session.status)
        || !Number.isInteger(session.durationSeconds) || session.durationSeconds < 60 || session.durationSeconds > 7200
        || (session.stepId != null && !positiveId(session.stepId)) || !Number.isInteger(session.remainingSeconds) || session.remainingSeconds < 0 || session.remainingSeconds > session.durationSeconds
        || !Number.isFinite(Date.parse(session.serverTime))
        || (session.status === 'RUNNING' && !Number.isFinite(Date.parse(session.dueAt)))) throw problem('INVALID_RESPONSE')
    if (state.session?.id !== session.id) state.feedback = null
    if (state.task?.id !== session.taskId) state.task = null
    state.session = session
    lastSessionId = session.id
    sampledAt = now()
    remainingAtSample = session.status === 'RUNNING'
      ? Math.max(0, Math.min(session.remainingSeconds * 1000, Date.parse(session.dueAt) - Date.parse(session.serverTime))) : session.remainingSeconds * 1000
    tick()
    saveRecord()
  }
  async function readFeedback(operation, taskId, sessionId) {
    const page = await api.listFeedback(taskId, { signal: operation.signal })
    if (!current(operation)) return
    if (!Array.isArray(page?.items)) throw problem('INVALID_RESPONSE')
    const row = page.items.find(item => item.sessionId === sessionId && item.taskId === taskId && typeof item.reportedStarted === 'boolean')
    if (state.session?.id === sessionId) state.feedback = row || null
    if (row && state.pendingFeedback?.sessionId === sessionId && row.reportedStarted === state.pendingFeedback.reportedStarted) {
      state.pendingFeedback = null
      saveRecord()
    }
  }
  async function readServer(operation, quiet = false) {
    let session = null
    try { session = await api.getActiveSession({ signal: operation.signal }) }
    catch (error) { if (error.response?.status !== 404) throw error }
    if (!current(operation)) return
    if (!session && lastSessionId) {
      if (quiet && terminal(state.session)) session = state.session
      else {
        try { session = await api.getSession(lastSessionId, { signal: operation.signal }) }
        catch (error) {
          if (error.response?.status !== 404) throw error
          if (!current(operation)) return
          lastSessionId = null; saveRecord()
        }
      }
    }
    if (!current(operation)) return
    if (session) {
      accept(session)
      if (!state.task || !quiet) {
        const task = await api.getTask(session.taskId, { signal: operation.signal })
        if (!current(operation)) return
        if (task?.id !== session.taskId) throw problem('INVALID_RESPONSE')
        state.task = task
      }
      if (terminal(session) && (!quiet || !state.feedback || state.pendingFeedback)) await readFeedback(operation, session.taskId, session.id)
    } else Object.assign(state, { session: null, task: null, feedback: null, remainingSeconds: 0, atDeadline: false })
    if (state.pendingFeedback && state.pendingFeedback.sessionId !== state.session?.id) {
      await readFeedback(operation, state.pendingFeedback.taskId, state.pendingFeedback.sessionId)
    }
    if (current(operation)) { state.synchronized = true; state.loaded = true }
  }
  async function refresh({ quiet = false } = {}) {
    if (disposed || state.busy) return
    if (!state.online) { state.synchronized = false; return }
    if (quiet && state.loaded && state.synchronized) {
      if (quietController) return
      const startedSequence = sequence
      const activeController = quietController = new AbortController()
      const { signal } = activeController
      const quietCurrent = () => !disposed && !signal.aborted && startedSequence === sequence && quietController === activeController
      const operation = { signal, isCurrent: quietCurrent }
      try { if (await identify(operation)) await readServer(operation, true) }
      catch (error) {
        const code = error.response?.data?.code || error.code
        if (quietCurrent() && (code === 'IDENTITY_CHANGED' || code === 'FORBIDDEN' || error.response?.status === 403)) {
          clearContext()
          report(operation, error)
        }
      } finally { if (quietController === activeController) quietController = null }
      return
    }
    const operation = begin('loading')
    try { if (await identify(operation)) await readServer(operation) }
    catch (error) { report(operation, error) } finally { finish(operation) }
  }
  async function start(value) {
    if (disposed || state.recoveryError || state.busy || !state.online || !state.loaded || (!state.synchronized && !state.pendingStart) || (active(state.session) && !state.pendingStart)) return
    const operation = begin('starting')
    const restored = !!state.pendingStart
    let posted = false
    try {
      if (!await identify(operation)) return
      if (!state.pendingStart) {
        const intent = startIntent(value)
        const key = createRequestKey()
        if (!uuid(key)) throw problem('LOCAL_STORAGE')
        state.pendingStart = freezeStart(intent, key)
      }
      saveRecord(true)
      const pending = state.pendingStart
      posted = true
      const session = await api.startSession(pending.taskId, pending.body, pending.key, { signal: operation.signal })
      if (!current(operation)) return
      if (session.taskId !== pending.taskId || (session.stepId ?? null) !== (pending.body.stepId ?? null) || session.durationSeconds !== pending.body.durationSeconds) throw problem('INVALID_RESPONSE')
      accept(session)
      state.pendingStart = null; saveRecord()
      await readServer(operation)
      if (current(operation)) state.notice = '专注已开始。'
    } catch (error) {
      if (current(operation)) {
        if (!restored && posted && [400, 403, 409].includes(error.response?.status)) { state.pendingStart = null; saveRecord() }
        report(operation, error)
        if (error.response?.status === 409) {
          state.error = '已有活跃专注，或启动条件已变化。请处理当前会话后再开始新的专注。'
          try { await readServer(operation) } catch { if (current(operation)) state.error += ' 当前会话也未能读取，请手动刷新。' }
        }
      }
    } finally { finish(operation) }
  }
  async function act(action) {
    if (disposed || state.busy || !state.online || !state.synchronized || state.pendingStart || !active(state.session)) return
    if (!['pause', 'resume', 'end', 'cancel'].includes(action) || (action === 'pause' && (state.session.status !== 'RUNNING' || state.atDeadline))
        || (action === 'resume' && state.session.status !== 'PAUSED')) return
    const operation = begin(action)
    try {
      if (!await identify(operation)) return
      const id = state.session.id
      const session = await api.changeSession(id, action, { signal: operation.signal })
      if (!current(operation)) return
      if (session?.id !== id) throw problem('INVALID_RESPONSE')
      accept(session)
      await readServer(operation)
    } catch (error) { report(operation, error) } finally { finish(operation) }
  }
  async function submitFeedback(reportedStarted) {
    if (disposed || state.busy || !state.online || !state.synchronized || !terminal(state.session) || state.feedback || state.pendingFeedback || typeof reportedStarted !== 'boolean') return
    const operation = begin('feedback')
    let posted = false
    try {
      if (!await identify(operation)) return
      const session = state.session
      state.pendingFeedback = { taskId: session.taskId, sessionId: session.id, reportedStarted }
      saveRecord(true)
      posted = true
      const row = await api.reportFeedback(session.taskId, { sessionId: session.id, reportedStarted }, { signal: operation.signal })
      if (!current(operation)) return
      if (!positiveId(row?.id) || row.taskId !== session.taskId || row.sessionId !== session.id || row.reportedStarted !== reportedStarted) throw problem('INVALID_RESPONSE')
      state.feedback = row; state.pendingFeedback = null; saveRecord()
      state.synchronized = true
      state.notice = '已记录你的行动反馈。'
    } catch (error) {
      if (current(operation)) {
        if (!posted || error.response?.status) { state.pendingFeedback = null; saveRecord() }
        report(operation, error)
        if (error.response?.status === 409) state.error = '任务可能已完成或取消，暂时无法提交反馈。请重新读取任务状态。'
      }
    } finally { finish(operation) }
  }
  function prepareNext() {
    if (disposed || state.recoveryError || state.busy || active(state.session) || state.pendingStart) return
    abortQuietRefresh()
    Object.assign(state, { session: null, task: null, feedback: null, remainingSeconds: 0, atDeadline: false, notice: '' })
    lastSessionId = null; saveRecord()
  }
  function setOnline(online) {
    state.online = online; state.synchronized = false
    if (!online) { abortQuietRefresh(); controller?.abort(); sequence++; state.busy = '' }
  }
  function dispose() { disposed = true; sequence++; abortQuietRefresh(); controller?.abort() }
  return { state, refresh, start, act, submitFeedback, tick, prepareNext, setOnline, dispose }
}
