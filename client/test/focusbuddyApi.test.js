import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createFocusBuddyApi } from '../src/api/focusbuddy.js'

test('schedule jobs reuse the dated route and preserve full decimal feedback identifiers', async () => {
  const calls = []
  const api = createFocusBuddyApi({
    post: async (...args) => { calls.push(args); return { status: 202, data: { status: 'RUNNING' } } },
    get: async (...args) => { calls.push(args); return { data: { status: 'SUCCEEDED' } } }
  })
  const { signal } = new AbortController()
  assert.equal((await api.submitScheduleGeneration('2035-01-01', {
    action: 'GENERATE', ai: true, forceNew: false, feedbackEventId: '9007199254740997'
  }, 'stable-id', { signal })).status, 202)
  assert.equal((await api.getScheduleGeneration('stable-id', { signal })).status, 'SUCCEEDED')
  assert.deepEqual(calls, [
    ['/focusbuddy/schedule/2035-01-01', '{"action":"GENERATE","ai":true,"forceNew":false,"feedbackEventId":9007199254740997}',
      { signal, timeout: 35000, headers: { 'Idempotency-Key': 'stable-id', 'Content-Type': 'application/json' } }],
    ['/focusbuddy/schedule/jobs/stable-id', { signal, timeout: 3000 }]
  ])
})

test('isolated suggestions send the caller request key and keep the 202 status for polling', async () => {
  const calls = []
  const snapshot = { requestId: 'same-key', status: 'PENDING' }
  const api = createFocusBuddyApi({
    post: async (...args) => { calls.push(args); return { status: 202, data: snapshot } },
    get: async (...args) => { calls.push(args); return { data: { ...snapshot, status: 'SUCCEEDED' } } }
  })
  const signal = new AbortController().signal
  assert.deepEqual(await api.submitSuggestionJob('description', 'same-key', { signal }),
    { status: 202, data: snapshot })
  assert.equal((await api.getSuggestionJob('same-key', { signal })).status, 'SUCCEEDED')
  assert.deepEqual(calls, [
    ['/focusbuddy/task-suggestions/jobs', { description: 'description' },
      { signal, timeout: 30000, headers: { 'Idempotency-Key': 'same-key' } }],
    ['/focusbuddy/task-suggestions/jobs/same-key', { signal, timeout: 3000 }]
  ])
  await api.submitSuggestionJob('description', 'new-key', { signal, forceNew: true })
  assert.deepEqual(calls[2], ['/focusbuddy/task-suggestions/jobs', { description: 'description', forceNew: true },
    { signal, timeout: 30000, headers: { 'Idempotency-Key': 'new-key' } }])
})

test('streaming uses the configured Axios URL, CSRF and fetch while leaving the JSON API available', async () => {
  const requests = []
  const api = createFocusBuddyApi({
    get: async (path, options) => { requests.push({ path, options }); return { data: { headerName: 'X-CSRF-TOKEN', token: 'fixture' } } },
    getUri: config => '/gateway/api' + config.url
  }, async (url, options) => {
    requests.push({ url, options })
    return new Response('event: done\ndata: {"reply":"done"}\n\n', { headers: { 'Content-Type': 'text/event-stream; charset=utf-8' } })
  })
  assert.deepEqual(await api.chatStream({ message: 'sample' }), { reply: 'done' })
  assert.equal(requests[0].path, '/focusbuddy/auth/csrf')
  assert.equal(requests[1].url, '/gateway/api/focusbuddy/chat/stream')
  assert.equal(requests[1].options.method, 'POST')
  assert.equal(requests[1].options.headers.get('X-CSRF-TOKEN'), 'fixture')
  assert.deepEqual(JSON.parse(requests[1].options.body), { message: 'sample' })
  const context = { taskId: 4, sessionId: 6 }
  await api.chatStream({ message: 'help', context })
  assert.deepEqual(JSON.parse(requests.at(-1).options.body), { message: 'help', context })
})

test('streaming rejects a terminal response if the request was aborted during reader cleanup', async () => {
  const controller = new AbortController()
  const api = createFocusBuddyApi({
    get: async () => ({ data: { headerName: 'X-CSRF-TOKEN', token: 'fixture' } }),
    getUri: config => '/api' + config.url
  }, async () => new Response(new ReadableStream({
    start(stream) {
      stream.enqueue(new TextEncoder().encode('event: done\ndata: {"reply":"late"}\n\n'))
    },
    cancel() { controller.abort() }
  }), { headers: { 'Content-Type': 'text/event-stream' } }))

  await assert.rejects(api.chatStream({ message: 'sample' }, { signal: controller.signal }), { name: 'AbortError' })
})

test('uses the existing routes, keeps the supplied request key and sends no caller identity', async () => {
  const calls = []
  const transport = {
    get: async (...args) => { calls.push(['get', ...args]); return { data: { id: 7 } } },
    post: async (...args) => { calls.push(['post', ...args]); return { data: { id: 70 } } }
  }
  const api = createFocusBuddyApi(transport)
  const signal = new AbortController().signal
  assert.deepEqual(await api.getMe({ signal }), { id: 7 })
  await api.suggest('Task', { signal })
  await api.createTask({ title: 'Task', steps: ['a', 'b'] }, 'stable-key', { signal })
  await api.getTask('70', { signal })
  assert.deepEqual(calls.map(row => row.slice(0, 2)), [['get', '/focusbuddy/me'], ['post', '/focusbuddy/task-suggestions'], ['post', '/focusbuddy/tasks'], ['get', '/focusbuddy/tasks/70']])
  assert.deepEqual(calls[1][2], { description: 'Task' })
  assert.equal(calls[2][3].headers['Idempotency-Key'], 'stable-key')
  assert.equal(calls[2][3].signal, signal)
  assert.equal(calls[1][3].timeout, 30000)
})


test('candidate confirmation sends its dedicated header and the supplied slot key', async () => {
  const calls = []
  const api = createFocusBuddyApi({ post: async (...args) => { calls.push(args); return { data: { operationId: 'fixture' } } } })
  const payload = { title: 'Edited', steps: ['a', 'b'] }
  const signal = new AbortController().signal
  await api.createTask(payload, 'slot-uuid', { candidate: true, signal })
  await api.createTask(payload, 'manual-uuid', { signal })
  assert.deepEqual(calls, [
    ['/focusbuddy/tasks', payload, { signal, headers: {
      'Idempotency-Key': 'slot-uuid', 'FocusBuddy-Task-Confirmation': 'CREATE_MICRO_TASK'
    } }],
    ['/focusbuddy/tasks', payload, { signal, headers: { 'Idempotency-Key': 'manual-uuid' } }]
  ])
})

test('task management uses cursor pagination and deterministic state endpoints', async () => {
  const calls = []
  const transport = {
    get: async (...args) => { calls.push(['get', ...args]); return { data: { items: [], nextBeforeId: null } } },
    post: async (...args) => { calls.push(['post', ...args]); return { data: { id: 70 } } }
  }
  const api = createFocusBuddyApi(transport)
  const signal = new AbortController().signal
  await api.listTasks({ beforeId: 70 }, { signal })
  await api.completeStep('70', '71', { signal })
  await api.completeTask('70', { signal })
  await api.cancelTask('70', { signal })
  assert.deepEqual(calls[0], ['get', '/focusbuddy/tasks', { signal, params: { limit: 20, beforeId: 70 } }])
  assert.deepEqual(calls.slice(1).map(row => row.slice(0, 3)), [
    ['post', '/focusbuddy/tasks/70/steps/71/complete', undefined],
    ['post', '/focusbuddy/tasks/70/complete', undefined],
    ['post', '/focusbuddy/tasks/70/cancel', undefined]
  ])
  assert.ok(calls.slice(1).every(row => row[3].signal === signal))
})


test('focus uses only single-step start, authoritative reads, state endpoints and explicit boolean feedback', async () => {
  const calls = []
  const transport = {
    get: async (...args) => { calls.push(['get', ...args]); return { data: {} } },
    post: async (...args) => { calls.push(['post', ...args]); return { data: {} } }
  }
  const api = createFocusBuddyApi(transport)
  const signal = new AbortController().signal
  await api.startSession(70, { durationSeconds: 60, stepId: 71 }, 'same-key', { signal })
  await api.getActiveSession({ signal })
  await api.getSession(2, { signal })
  for (const action of ['pause', 'resume', 'end', 'cancel']) await api.changeSession(2, action, { signal })
  await api.reportFeedback(70, { sessionId: 2, reportedStarted: false }, { signal })
  await api.listFeedback(70, { signal })
  assert.equal(calls[0][1], '/focusbuddy/tasks/70/sessions')
  assert.deepEqual(calls[0][2], { durationSeconds: 60, stepId: 71 })
  assert.equal(calls[0][3].headers['Idempotency-Key'], 'same-key')
  assert.deepEqual(calls.slice(1, 7).map(c => c[1]), ['/focusbuddy/sessions/active', '/focusbuddy/sessions/2',
    '/focusbuddy/sessions/2/pause', '/focusbuddy/sessions/2/resume', '/focusbuddy/sessions/2/end', '/focusbuddy/sessions/2/cancel'])
  assert.equal(calls[7][2].reportedStarted, false)
  assert.equal(calls[8][3], undefined)
  assert.equal(calls[8][2].params.limit, 20)
  await assert.rejects(async () => api.changeSession(2, 'start'), /Invalid/)
})

test('chat uses non-streaming DTO fields, omits absent optionals and waits beyond the server model budget', async () => {
  const calls = []
  const api = createFocusBuddyApi({ post: async (...args) => { calls.push(args); return { data: { reply: 'Hello' } } } })
  const signal = new AbortController().signal
  await api.chat({ message: 'Hello', conversationId: null, category: undefined, userId: 99, confirmation: 'secret' }, { signal })
  assert.deepEqual(calls[0][1], { message: 'Hello' })
  assert.equal(calls[0][0], '/focusbuddy/chat')
  assert.equal(calls[0][2].signal, signal)
  assert.equal(calls[0][2].timeout, 75000)
  await api.chat({ message: 'Continue', conversationId: '65b420cf-75fb-4c8d-9c9f-67c02bb30b28', category: 'study' })
  assert.deepEqual(calls[1][1], { message: 'Continue', conversationId: '65b420cf-75fb-4c8d-9c9f-67c02bb30b28', category: 'study' })
  await api.chat({ message: 'help', context: { taskId: 4, stepId: 8 } })
  assert.deepEqual(calls[2][1], { message: 'help', context: { taskId: 4, stepId: 8 } })
})

test('feedback keys are explicit and capability comes from the response header', async () => {
  const requests = []
  const api = createFocusBuddyApi({
    post: async (...args) => { requests.push(args); return { data: {} } },
    get: async (...args) => { requests.push(args); return { data: {}, headers: { 'focusbuddy-feedback-keys': 'v1' } } }
  })
  assert.equal((await api.listFeedback(70)).supportsRequestKeys, true)
  await api.reportFeedback(70, { reportedStarted: false }, { requestId: 'key' })
  await api.getFeedbackRequest(70, 'key')
  assert.equal(requests[1][2].headers['Idempotency-Key'], 'key')
  assert.equal(requests[2][0], '/focusbuddy/tasks/70/feedback/requests/key')
})
