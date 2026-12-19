import { modelRateLimitMessage } from '../api/modelRateLimit.js'

const pendingStatus = status => status === 'PENDING' || status === 'RUNNING'
const terminalCodes = new Set(['USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'ADMISSION_EXPIRED', 'MODEL_BUSY',
  'PROVIDER_OUTCOME_UNKNOWN', 'MODEL_NOT_SENT', 'MODEL_TIMEOUT', 'MODEL_UNAVAILABLE', 'INVALID_MODEL_OUTPUT'])

export function scheduleFallbackMessage(code) {
  if (code == null || code === '') return undefined
  const rateLimit = modelRateLimitMessage(code)
  if (rateLimit) return rateLimit
  switch (code) {
    case 'AI_DISABLED':
    case 'API_KEY_MISSING':
      return '当前环境未启用 AI 排程，已按规则生成草稿。'
    case 'MODEL_BUSY':
      return 'AI 排程服务当前繁忙，已按规则生成草稿。'
    case 'MODEL_TIMEOUT':
      return 'AI 排程请求超时，已按规则生成草稿。'
    case 'MODEL_INTERRUPTED':
      return 'AI 排程请求已中断，已按规则生成草稿。'
    case 'MODEL_REQUEST_FAILED':
      return 'AI 排程请求失败，已按规则生成草稿。'
    case 'MODEL_RESPONSE_INVALID':
    case 'OUTPUT_LIMIT':
    case 'JSON_PARSE_FAILED':
    case 'FIELD_VALIDATION_FAILED':
      return 'AI 返回格式未通过校验，已按规则生成草稿。'
    case 'SCHEDULE_CONSTRAINT_REJECTED':
      return 'AI 建议未满足时段、截止或顺序约束，已按规则生成草稿。'
    default:
      return '未能采用 AI 结果，已按规则生成草稿。'
  }
}

function wait(milliseconds, signal) {
  signal.throwIfAborted()
  return new Promise((resolve, reject) => {
    const abort = () => { clearTimeout(timer); reject(signal.reason) }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', abort)
      resolve()
    }, milliseconds)
    signal.addEventListener('abort', abort, { once: true })
  })
}

function failure(code) {
  const rateLimited = code === 'USER_RATE_LIMITED' || code === 'GLOBAL_RATE_LIMITED'
  const status = code === 'SCHEDULE_CONFLICT' ? 409 : rateLimited ? 429 : 503
  return Object.assign(new Error(code), { response: { status, data: { code, message: modelRateLimitMessage(code) } } })
}

export function createScheduleJobs(api, { requestKey = () => crypto.randomUUID(), pollInterval = 1500, pollLimit = 15 } = {}) {
  let pending = null
  async function run(date, change, { retry = false, signal } = {}) {
    if (retry && pending?.date !== date) return null
    if (!retry && pending?.date === date) {
      throw Object.assign(new Error('当前日期已有未完成的 AI 生成任务，请先查询或重试本次生成。'), {
        code: 'SCHEDULE_JOB_PENDING'
      })
    }
    const snapshot = retry ? pending : Object.freeze({
      date, id: requestKey(),
      change: Object.freeze({
        ...change,
        ...(Array.isArray(change.selectedTaskIds) ? { selectedTaskIds: Object.freeze([...change.selectedTaskIds]) } : {})
      })
    })
    pending = snapshot
    try {
      const response = await api.submitScheduleGeneration(snapshot.date, snapshot.change, snapshot.id, { signal })
      signal.throwIfAborted()
      const first = response.data
      if (response.status === 200 && first?.jobId == null && first?.date === date && Number.isSafeInteger(first.version)) {
        pending = null
        return { version: first.version }
      }
      let job = first
      for (let polls = 0; ; polls++) {
        if (job?.requestId !== snapshot.id || typeof job.jobId !== 'string' || job.jobId !== first.jobId) throw failure('INVALID_RESPONSE')
        if (job.status === 'SUCCEEDED' && job.result?.date === date && Number.isSafeInteger(job.result.version)) {
          pending = null
          const fallbackReason = job.result.fallbackReason || null
          const fallback = scheduleFallbackMessage(fallbackReason)
          const draftSource = job.result.draft?.source ?? null
          return {
            version: job.result.version,
            ...(draftSource ? { draftSource } : {}),
            ...(fallbackReason ? { fallbackReason } : {}),
            ...(fallback ? { fallback } : {})
          }
        }
        if (job.status === 'FAILED' || job.status === 'REJECTED') {
          pending = null
          throw failure(job.errorCode || 'INVALID_RESPONSE')
        }
        if (!pendingStatus(job.status)) throw failure('INVALID_RESPONSE')
        if (polls === pollLimit) return null
        await wait(pollInterval, signal)
        job = await api.getScheduleGeneration(snapshot.id, { signal })
        signal.throwIfAborted()
      }
    } catch (error) {
      const status = error.response?.status
      if (pending === snapshot && ((status >= 400 && status < 500 && status !== 408) ||
          terminalCodes.has(error.response?.data?.code) || modelRateLimitMessage(error.response?.data?.code))) pending = null
      throw error
    }
  }
  return { run, pending: date => pending?.date === date, clear: () => { pending = null } }
}

export function canApplyScheduleView(view, date, currentVersion, committedVersion = 0) {
  return view?.date === date && Number.isSafeInteger(view.version) && view.version >= Math.max(currentVersion, committedVersion)
}
