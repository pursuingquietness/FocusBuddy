import { modelRateLimitMessage } from '../api/modelRateLimit.js'

const pendingStatus = status => status === 'PENDING' || status === 'RUNNING'
const terminalCodes = new Set(['USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'ADMISSION_EXPIRED', 'MODEL_BUSY',
  'PROVIDER_OUTCOME_UNKNOWN', 'MODEL_NOT_SENT', 'MODEL_TIMEOUT', 'MODEL_UNAVAILABLE', 'INVALID_MODEL_OUTPUT'])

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
    const snapshot = retry ? pending : Object.freeze({ date, change: Object.freeze({ ...change }), id: requestKey() })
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
          const fallback = modelRateLimitMessage(job.result.fallbackReason)
          return { version: job.result.version, ...(fallback ? { fallback } : {}) }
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
