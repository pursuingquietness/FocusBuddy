import axios from 'axios'
import { readChatEvents, streamError } from './chatStream.js'
import { isBusinessId } from '../constants/focusbuddy.js'

export const transport = axios.create({
  baseURL: import.meta.env?.VITE_API_BASE_URL || '/api',
  timeout: 10000
})

async function csrfHeader(request, signal, allowMissing) {
  try {
    const { data } = await request.get('/focusbuddy/auth/csrf', { signal })
    return [data.headerName, data.token]
  } catch (error) {
    // The explicitly isolated development identity has no authentication endpoints.
    if (error.response?.status !== 404 || !allowMissing) throw error
    return null
  }
}

transport.interceptors.request.use(async request => {
  if (!['post', 'put', 'patch', 'delete'].includes(request.method)) return request
  const csrf = await csrfHeader(transport, request.signal, !request.url.startsWith('/focusbuddy/auth/'))
  if (csrf) request.headers.set(...csrf)
  return request
})

transport.interceptors.response.use(undefined, error => {
  if (error.response?.status === 401 && !error.config?.suppressSessionRedirect && !['login', 'register'].some(action =>
    error.config?.url === '/focusbuddy/auth/' + action)) {
    globalThis.dispatchEvent?.(new Event('focusbuddy-session-expired'))
  }
  throw error
})

// No retries here: generation consumes quota, and task retries must retain their original key.
export function createFocusBuddyApi(request = transport, fetcher = globalThis.fetch) {
  const postSchedule = (date, change, options) => {
    const path = '/focusbuddy/schedule/' + encodeURIComponent(date)
    const config = { ...options, timeout: 35000 }
    if (typeof change.feedbackEventId !== 'string') return request.post(path, change, config)
    const { feedbackEventId, ...fields } = change
    if (!isBusinessId(feedbackEventId)) throw new Error('INVALID_FEEDBACK_EVENT_ID')
    // Send the integer token without a JavaScript number round-trip.
    const body = JSON.stringify(fields)
    return request.post(path, body.slice(0, -1) + `${body === '{}' ? '' : ','}"feedbackEventId":${feedbackEventId}}`, {
      ...config, headers: { ...options.headers, 'Content-Type': 'application/json' }
    })
  }
  return {
    getEvent: async (id, options = {}) => (await request.get('/focusbuddy/events/' + encodeURIComponent(id), options)).data,
    getSchedule: async (date, zone, options = {}) =>
      (await request.get('/focusbuddy/schedule/' + encodeURIComponent(date), { ...options, params: { zone } })).data,
    getScheduleReminders: async (options = {}) =>
      (await request.get('/focusbuddy/schedule/reminders', options)).data,
    setScheduleReminderLead: async (minutes, options = {}) =>
      (await request.put('/focusbuddy/schedule/reminders/lead', { minutes }, options)).data,
    changeScheduleReminder: async (id, change, options = {}) =>
      (await request.post('/focusbuddy/schedule/reminders/' + encodeURIComponent(id), change, options)).data,
    changeSchedule: async (date, change, options = {}) => (await postSchedule(date, change, options)).data,
    submitScheduleGeneration: async (date, change, requestId, options = {}) => {
      const { status, data } = await postSchedule(date, change, { ...options,
        headers: { ...options.headers, 'Idempotency-Key': requestId } })
      return { status, data }
    },
    getScheduleGeneration: async (requestId, options = {}) => (await request.get(
      '/focusbuddy/schedule/jobs/' + encodeURIComponent(requestId), { ...options, timeout: 3000 })).data,
    setScheduleEstimate: async (date, zone, estimate, options = {}) =>
      (await request.put('/focusbuddy/schedule/' + encodeURIComponent(date) + '/estimate',
        estimate, { ...options, params: { zone } })).data,
    getTodayPlan: async (date, zone, options = {}) =>
      (await request.get('/focusbuddy/today-plan/' + encodeURIComponent(date), { ...options, params: { zone } })).data,
    generateTodayPlan: async (date, payload, requestId, options = {}) =>
      (await request.post('/focusbuddy/today-plan/' + encodeURIComponent(date) + '/generate', payload, {
        ...options,
        timeout: 35000,
        ...(requestId ? { headers: { ...options.headers, 'Idempotency-Key': requestId } } : {})
      })).data,
    adjustTodayPlan: async (date, payload, requestId, options = {}) =>
      (await request.post('/focusbuddy/today-plan/' + encodeURIComponent(date) + '/adjust', payload, {
        ...options,
        timeout: 35000,
        ...(requestId ? { headers: { ...options.headers, 'Idempotency-Key': requestId } } : {})
      })).data,
    reorderTodayPlan: async (date, payload, options = {}) =>
      (await request.post('/focusbuddy/today-plan/' + encodeURIComponent(date) + '/reorder', payload, options)).data,
    confirmTodayPlan: async (date, payload, requestId, options = {}) =>
      (await request.post('/focusbuddy/today-plan/' + encodeURIComponent(date) + '/confirm', payload, {
        ...options,
        ...(requestId ? { headers: { ...options.headers, 'Idempotency-Key': requestId } } : {})
      })).data,
    discardTodayPlan: async (date, payload, options = {}) =>
      (await request.post('/focusbuddy/today-plan/' + encodeURIComponent(date) + '/discard', payload, options)).data,
    setTodayPlanEstimate: async (date, zone, estimate, options = {}) =>
      (await request.put('/focusbuddy/today-plan/' + encodeURIComponent(date) + '/estimate',
        estimate, { ...options, params: { zone } })).data,
    getStatistics: async ({ from, to }, options = {}) => (await request.get('/focusbuddy/stats/overview', { ...options, params: { from, to } })).data,
    listPreferences: async (options = {}) => (await request.get('/focusbuddy/preferences', options)).data,
    setDeadlineOrder: async (scope, value, options = {}) => {
      if (!['task', 'step'].includes(scope) || !['asc', 'desc'].includes(value)) throw new Error('Invalid deadline order')
      return (await request.put('/focusbuddy/preferences', { key: scope + '_deadline_order', value, source: 'USER' }, options)).data
    },
    setOrderMode: async (scope, value, options = {}) => (await request.put('/focusbuddy/preferences',
      { key: scope + '_order_mode', value, source: 'USER' }, options)).data,
    setReplyStyle: async (value, options = {}) => {
      if (!['简短', '详细'].includes(value)) throw Object.assign(new Error('Invalid reply style'), { code: 'INVALID_PREFERENCE_RESPONSE' })
      return (await request.put('/focusbuddy/preferences', { key: 'reply_style', value, source: 'USER' }, options)).data
    },
    deleteReplyStyle: async (options = {}) => {
      const result = await request.delete('/focusbuddy/preferences', { ...options, params: { key: 'reply_style' } })
      if (result.status !== 204) throw Object.assign(new Error('Invalid deletion response'), { code: 'INVALID_PREFERENCE_RESPONSE' })
    },
    getMe: async (options = {}) => (await request.get('/focusbuddy/me', options)).data,
    chat: async ({ message, conversationId, category, context }, { requestId, ...options } = {}) => {
      const response = await request.post('/focusbuddy/chat', {
        message, ...(conversationId ? { conversationId } : {}), ...(category ? { category } : {}), ...(context ? { context } : {})
      }, { ...options, timeout: 75000,
        ...(requestId ? { headers: { ...options.headers, 'Idempotency-Key': requestId } } : {}) })
      return response.data
    },
    getChatJob: async (requestId, options = {}) => (await request.get(
      '/focusbuddy/chat/jobs/' + encodeURIComponent(requestId), { ...options, timeout: 3000 })).data,
    chatStream: async ({ message, conversationId, category, context }, { signal, onEvent, requestId } = {}) => {
      const timeout = new AbortController()
      const timer = setTimeout(() => timeout.abort(), 75000)
      const combined = signal ? AbortSignal.any([signal, timeout.signal]) : timeout.signal
      try {
        const headers = new Headers({ Accept: 'text/event-stream, application/json', 'Content-Type': 'application/json' })
        const csrf = await csrfHeader(request, combined, true)
        if (csrf) headers.set(...csrf)
        if (requestId) headers.set('Idempotency-Key', requestId)
        const response = await fetcher(request.getUri({ url: '/focusbuddy/chat/stream' }), {
          method: 'POST', headers, signal: combined, credentials: request.defaults?.withCredentials ? 'include' : 'same-origin',
          body: JSON.stringify({ message, ...(conversationId ? { conversationId } : {}), ...(category ? { category } : {}), ...(context ? { context } : {}) })
        })
        if (!response.ok) {
          if (response.status === 401) globalThis.dispatchEvent?.(new Event('focusbuddy-session-expired'))
          const data = await response.json().catch(() => ({}))
          throw Object.assign(streamError('CHAT_HTTP_ERROR'), { response: { status: response.status, data } })
        }
        const contentType = response.headers.get('content-type')?.toLowerCase()
        if (requestId && response.status === 202 && contentType?.startsWith('application/json')) {
          return await response.json()
        }
        if (!contentType?.startsWith('text/event-stream')) {
          await response.body?.cancel()
          throw streamError('INVALID_CHAT_RESPONSE')
        }
        const result = await readChatEvents(response.body, onEvent)
        combined.throwIfAborted()
        return result
      } catch (error) {
        if (timeout.signal.aborted) throw streamError('MODEL_TIMEOUT')
        throw error
      } finally {
        clearTimeout(timer)
      }
    },
    suggest: async (description, options = {}) => (await request.post('/focusbuddy/task-suggestions', { description }, { ...options, timeout: 30000 })).data,
    submitSuggestionJob: async (description, requestId, { forceNew = false, ...options } = {}) => {
      const { status, data } = await request.post('/focusbuddy/task-suggestions/jobs', { description, ...(forceNew ? { forceNew } : {}) },
        { ...options, timeout: 30000, headers: { ...options.headers, 'Idempotency-Key': requestId } })
      return { status, data }
    },
    getSuggestionJob: async (requestId, options = {}) => (await request.get(
      '/focusbuddy/task-suggestions/jobs/' + encodeURIComponent(requestId), { ...options, timeout: 3000 })).data,
    createTask: async (payload, key, { candidate = false, ...options } = {}) =>
      (await request.post('/focusbuddy/tasks', payload, { ...options, headers: {
        'Idempotency-Key': key, ...(candidate ? { 'FocusBuddy-Task-Confirmation': 'CREATE_MICRO_TASK' } : {})
      } })).data,
    listTasks: async ({ beforeId, deadlineOrder, sort, cursor } = {}, options = {}) =>
      (await request.get('/focusbuddy/tasks', { ...options, params: {
        limit: 20, ...(beforeId ? { beforeId } : {}), ...(deadlineOrder ? { deadlineOrder } : {}),
        ...(sort ? { sort } : {}), ...(cursor ? { cursor } : {})
      } })).data,
    reorderTasks: async (change, options = {}) => (await request.put('/focusbuddy/tasks/order', change, options)).data,
    getStepOrder: async (id, options = {}) =>
      (await request.get('/focusbuddy/tasks/' + encodeURIComponent(id) + '/step-order', options)).data,
    reorderSteps: async (id, change, options = {}) =>
      (await request.put('/focusbuddy/tasks/' + encodeURIComponent(id) + '/step-order', change, options)).data,
    setDeadline: async (id, stepId, deadlineAt, options = {}) => {
      const task = '/focusbuddy/tasks/' + encodeURIComponent(id)
      const target = stepId == null ? task : task + '/steps/' + encodeURIComponent(stepId)
      return (await request.put(target + '/deadline', { deadlineAt }, options)).data
    },
    completeStep: async (id, stepId, options = {}) => (await request.post(`/focusbuddy/tasks/${encodeURIComponent(id)}/steps/${encodeURIComponent(stepId)}/complete`, undefined, options)).data,
    completeTask: async (id, options = {}) => (await request.post(`/focusbuddy/tasks/${encodeURIComponent(id)}/complete`, undefined, options)).data,
    cancelTask: async (id, options = {}) => (await request.post(`/focusbuddy/tasks/${encodeURIComponent(id)}/cancel`, undefined, options)).data,
    startSession: async (taskId, payload, key, options = {}) => (await request.post(`/focusbuddy/tasks/${encodeURIComponent(taskId)}/sessions`, payload, { ...options, headers: { 'Idempotency-Key': key } })).data,
    getActiveSession: async (options = {}) => (await request.get('/focusbuddy/sessions/active', options)).data,
    getSession: async (id, options = {}) => (await request.get(`/focusbuddy/sessions/${encodeURIComponent(id)}`, options)).data,
    changeSession: async (id, action, options = {}) => {
      if (!['pause', 'resume', 'end', 'cancel'].includes(action)) throw new Error('Invalid session action')
      return (await request.post(`/focusbuddy/sessions/${encodeURIComponent(id)}/${action}`, undefined, options)).data
    },
    reportFeedback: async (id, payload, { requestId, ...options } = {}) => {
      if (requestId) options.headers = { ...options.headers, 'Idempotency-Key': requestId }
      return (await request.post(`/focusbuddy/tasks/${encodeURIComponent(id)}/feedback`, payload, options)).data
    },
    getFeedbackRequest: async (id, key, options = {}) =>
      (await request.get(`/focusbuddy/tasks/${encodeURIComponent(id)}/feedback/requests/${encodeURIComponent(key)}`, options)).data,
    listFeedback: async (id, options = {}) => {
      const response = await request.get(`/focusbuddy/tasks/${encodeURIComponent(id)}/feedback`, { ...options, params: { limit: 20 } })
      return { ...response.data, supportsRequestKeys: response.headers?.['focusbuddy-feedback-keys'] === 'v1' }
    },
    getTask: async (id, options = {}) => (await request.get(`/focusbuddy/tasks/${encodeURIComponent(id)}`, options)).data
  }
}

export default createFocusBuddyApi()

export function isTrustedUser(user) {
  return Number.isSafeInteger(user?.id) && user.id > 0
    && ['AUTHENTICATED', 'LOCAL_DEVELOPMENT'].includes(user.identityMode)
}

// A read can only be displayed for the same trusted identity at both ends of the request.
export async function readCurrentUser(api, read, expectedUserId, options = {}) {
  const owner = user => {
    if (!isTrustedUser(user)) throw Object.assign(new Error('FORBIDDEN'), { code: 'FORBIDDEN' })
    return String(user.id)
  }
  const user = await api.getMe(options)
  const id = owner(user)
  if (expectedUserId != null && id !== String(expectedUserId)) throw Object.assign(new Error('IDENTITY_CHANGED'), { code: 'IDENTITY_CHANGED' })
  options.signal?.throwIfAborted()
  const data = await read(options)
  options.signal?.throwIfAborted()
  if (owner(await api.getMe(options)) !== id) throw Object.assign(new Error('IDENTITY_CHANGED'), { code: 'IDENTITY_CHANGED' })
  return { user, data }
}
