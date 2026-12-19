import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readChatEvents } from '../src/api/chatStream.js'
import { copyTaskDraft, claimWorkspaceAutoSend, clearAssistantSessions, createTaskWorkspace, expandedPathQueueId,
  workspaceAutoSendState } from '../src/composables/taskWorkspace.js'
import { orderedSteps, fromLocalDeadline, toLocalDeadline, isOverdue } from '../src/constants/taskDeadlines.js'

const user = { id: 7, displayName: 'Test A', identityMode: 'LOCAL_DEVELOPMENT' }
const candidate = { title: 'Prepare meeting', steps: ['Open notes', 'Write one point'], suggestedFirstStep: 'Open notes', suggestedTimeboxSeconds: 120, reason: 'Small action first', evidenceRecordIds: [] }
const task = { id: 70, title: 'Prepare meeting', steps: [{ id: 71, stepOrder: 1, description: 'Open notes', status: 'TODO' }, { id: 72, stepOrder: 2, description: 'Write one point', status: 'TODO' }], status: 'TODO' }
const key = '35235885-162c-4cdd-9a1a-e5d3867f3590'
const failed = (status, code) => Object.assign(new Error('private diagnostic'), { response: { status, data: { code, message: 'private diagnostic' } } })
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }

function fixture(overrides = {}, storage = new Map(), options = {}) {
  const calls = []
  const api = {
    getMe: async () => user,
    suggest: async (description) => { calls.push(['suggest', description]); return candidate },
    createTask: async (payload, requestKey) => { calls.push(['create', structuredClone(payload), requestKey]); return { ...task, title: payload.title } },
    getTask: async (id) => { calls.push(['get', id]); return task },
    ...overrides
  }
  const saved = []
  const persistence = { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, v), removeItem: k => storage.delete(k) }
  const workspace = createTaskWorkspace(api, { storage: persistence, createRequestKey: () => key, onSaved: id => saved.push(id), ...options })
  return { workspace, calls, storage, saved, api }
}

test('suggestion retry holds its request snapshot and editing or regenerating rotates the key', async () => {
  const requests = []
  const ids = [key, '35235885-162c-4cdd-9a1a-e5d3867f3591', '35235885-162c-4cdd-9a1a-e5d3867f3592']
  const { workspace: w } = fixture({
    submitSuggestionJob: async (input, id, { forceNew }) => {
      requests.push([input, id, forceNew])
      throw new Error('network interrupted')
    }
  }, new Map(), { suggestionJobs: true, createRequestKey: () => ids.shift() })
  await w.open()
  w.state.description = 'Original input'
  await w.generate()
  await w.generate({ retry: true })
  assert.equal(w.state.suggestionRequest.id, key)
  w.state.description = 'Edited input'
  assert.equal(w.state.suggestionRequest, null)
  await w.generate({ retry: true })
  await w.generate()
  const editedKey = w.state.suggestionRequest.id
  await w.generate({ forceNew: true })
  assert.deepEqual(requests, [
    ['Original input', key, false], ['Original input', key, false], ['Edited input', editedKey, false],
    ['Edited input', w.state.suggestionRequest.id, true]
  ])
  assert.equal(new Set(requests.map(([, id]) => id)).size, 3)
  w.dispose()
})

test('unknown transport and storage failures retain the forced request snapshot', async () => {
  const requests = []
  const errors = [new Error('network interrupted'), Object.assign(new Error('timeout'), { code: 'ETIMEDOUT' }),
    failed(503, 'STORAGE_UNAVAILABLE'), failed(502, undefined)]
  const { workspace: w } = fixture({
    submitSuggestionJob: async (input, id, { forceNew }) => {
      requests.push([input, id, forceNew])
      if (errors.length) throw errors.shift()
      return { status: 200, data: candidate }
    }
  }, new Map(), { suggestionJobs: true })
  await w.open()
  w.state.description = 'Immutable input'
  await w.generate({ forceNew: true })
  for (let attempt = 0; attempt < 4; attempt++) await w.generate({ retry: true })
  assert.deepEqual(requests, Array.from({ length: 5 }, () => ['Immutable input', key, true]))
  assert.equal(w.state.suggestion.title, candidate.title)
  w.dispose()
})

test('a confirmed failure or an expired result requires a new forced request', async () => {
  const jobId = 'f07a7698-b485-4cc2-a259-9e1f23aa2bd3'
  for (const terminal of ['FAILED', 'REJECTED', 'PROVIDER_OUTCOME_UNKNOWN', 'GONE']) {
    const requests = []
    const ids = [key, '35235885-162c-4cdd-9a1a-e5d3867f3591', '35235885-162c-4cdd-9a1a-e5d3867f3592']
    const { workspace: w } = fixture({
      submitSuggestionJob: async (_, requestId, { forceNew }) => {
        requests.push([requestId, forceNew])
        if (requests.length > 1) return { status: 200, data: candidate }
        if (terminal === 'PROVIDER_OUTCOME_UNKNOWN') throw failed(502, terminal)
        return { status: 202, data: { requestId, jobId, status: 'RUNNING' } }
      },
      getSuggestionJob: async requestId => {
        if (terminal === 'GONE') throw failed(410, undefined)
        return { requestId, jobId, status: terminal, errorCode: 'MODEL_BUSY' }
      }
    }, new Map(), { suggestionJobs: true, suggestionPollInterval: 0, createRequestKey: () => ids.shift() })
    await w.open()
    w.state.description = 'Retry a settled failure'
    await w.generate()
    assert.equal(w.state.suggestionRequest, null)
    assert.equal(w.state.suggestionSettled, true)
    await w.generate({ retry: true })
    await w.generate({ forceNew: true })
    assert.equal(new Set(requests.map(([id]) => id)).size, 3)
    assert.deepEqual(requests.map(([, forceNew]) => forceNew), [false, true, true])
    w.dispose()
  }
})

for (const [code, status, hint] of [
  ['GLOBAL_RATE_LIMITED', 429, /请求较多/],
  ['GLOBAL_LIMITER_UNAVAILABLE', 503, /暂时无法受理/],
  ['GLOBAL_PERMIT_EXPIRED', 503, /未能及时发出/]
]) {
  test(`${code} settles suggestion UUID and clears the provisional chat reply`, async () => {
    const requests = []
    const nextKey = '35235885-162c-4cdd-9a1a-e5d3867f3591'
    const { workspace: w } = fixture({
      submitSuggestionJob: async (_, id, { forceNew }) => {
        requests.push([id, forceNew])
        if (id === key) throw failed(status, code)
        return { status: 200, data: candidate }
      },
      chatStream: async (_, { onEvent }) => {
        onEvent({ type: 'delta', data: { text: 'Provisional' } })
        throw Object.assign(new Error(code), { code })
      }
    }, new Map(), { suggestionJobs: true, streamChat: true, createRequestKey: () => requests.length ? nextKey : key })
    await w.open()
    w.state.description = 'A task to start'
    await w.generate()
    assert.equal(w.state.suggestionRequest, null)
    assert.match(w.state.error, hint)
    await w.generate({ retry: true })
    assert.deepEqual(requests, [[key, false], [nextKey, true]])
    await w.sendChat()
    assert.equal(w.state.chatRetry, null)
    assert.equal(w.state.chatPreview, null)
    assert.match(w.state.error, hint)
    w.dispose()
  })
}

test('429 USER_RATE_LIMITED clears suggestion snapshot and next click uses a fresh UUID', async () => {
  const jobId = 'f07a7698-b485-4cc2-a259-9e1f23aa2bd3'
  for (const mode of ['direct', 'polled']) {
    const requests = []
    const ids = [key, '35235885-162c-4cdd-9a1a-e5d3867f3591']
    const { workspace: w } = fixture({
      submitSuggestionJob: async (_, requestId, { forceNew }) => {
        requests.push([requestId, forceNew])
        if (requests.length > 1) return { status: 200, data: candidate }
        if (mode === 'direct') throw failed(429, 'USER_RATE_LIMITED')
        return { status: 202, data: { requestId, jobId, status: 'PENDING' } }
      },
      getSuggestionJob: async requestId => ({
        requestId, jobId, status: 'REJECTED', errorCode: 'USER_RATE_LIMITED'
      })
    }, new Map(), { suggestionJobs: true, suggestionPollInterval: 0, createRequestKey: () => ids.shift() })
    await w.open()
    w.state.description = 'Rate limited input'
    await w.generate()
    assert.equal(w.state.suggestionRequest, null)
    assert.equal(w.state.suggestionSettled, true)
    assert.match(w.state.error, /5 次/)
    await w.generate()
    assert.deepEqual(requests.map(([id]) => id), [key, '35235885-162c-4cdd-9a1a-e5d3867f3591'])
    assert.equal(w.state.suggestion.title, candidate.title)
    w.dispose()
  }
})

test('suggestion polling stops on a terminal response and keeps a key only at its upper bound', async () => {
  const jobId = 'f07a7698-b485-4cc2-a259-9e1f23aa2bd3'
  for (const status of ['SUCCEEDED', 'FAILED', 'REJECTED', 'RUNNING']) {
    let queries = 0
    const { workspace: w } = fixture({
      submitSuggestionJob: async (_, requestId) => ({ status: 202, data: { requestId, jobId, status: 'PENDING' } }),
      getSuggestionJob: async requestId => ({
        requestId, jobId, status: ++queries === 1 ? 'RUNNING' : status,
        result: status === 'SUCCEEDED' ? candidate : null, errorCode: 'MODEL_BUSY'
      })
    }, new Map(), { suggestionJobs: true, suggestionPollInterval: 0, suggestionPollLimit: 3 })
    await w.open()
    w.state.description = 'Poll for the result'
    await w.generate()
    assert.equal(queries, status === 'RUNNING' ? 3 : 2)
    assert.equal(w.state.suggestionRequest?.id, status === 'RUNNING' ? key : undefined)
    assert.equal(w.state.suggestion?.title, status === 'SUCCEEDED' ? candidate.title : undefined)
    assert.equal(w.state.busy, '')
    w.dispose()
  }
})

test('unmount clears a pending poll timer and aborts an in-flight poll', async () => {
  const jobId = 'f07a7698-b485-4cc2-a259-9e1f23aa2bd3'
  for (const duringRequest of [false, true]) {
    const entered = deferred()
    let queries = 0
    let pollSignal
    const { workspace: w } = fixture({
      submitSuggestionJob: async (_, requestId) => {
        if (!duringRequest) entered.resolve()
        return { status: 202, data: { requestId, jobId, status: 'RUNNING' } }
      },
      getSuggestionJob: async (_, { signal }) => {
        queries++
        pollSignal = signal
        entered.resolve()
        return new Promise((_, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }))
      }
    }, new Map(), { suggestionJobs: true, suggestionPollInterval: duringRequest ? 0 : 60_000 })
    await w.open()
    w.state.description = 'Unmount while waiting'
    const generating = w.generate()
    await entered.promise
    await Promise.resolve()
    await Promise.resolve()
    w.dispose()
    await generating
    assert.equal(queries, duringRequest ? 1 : 0)
    if (duringRequest) assert.equal(pollSignal.aborted, true)
    assert.equal(w.state.suggestion, null)
    assert.equal(w.state.busy, '')
  }
})

test('deadline list follows the server cursor and saves a new direction before restarting the list', async () => {
  const pages = []
  const saved = []
  const { workspace } = fixture({
    listPreferences: async () => [{ key: 'task_deadline_order', value: 'desc', source: 'USER' }],
    setDeadlineOrder: async (...args) => saved.push(args.slice(0, 2)),
    listTasks: async query => {
      pages.push(query)
      return { items: [{ id: query.cursor ? 8 : 9 }], nextCursor: query.cursor ? null : 'serverCursor' }
    }
  }, new Map(), { deadlineScope: 'task' })
  await workspace.loadTasks()
  await workspace.loadTasks({ more: true })
  assert.deepEqual(workspace.state.items.map(item => item.id), [9, 8])
  await workspace.setDeadlineOrder('asc')
  assert.deepEqual(pages, [
    { deadlineOrder: 'desc', cursor: undefined },
    { deadlineOrder: 'desc', cursor: 'serverCursor' },
    { deadlineOrder: 'asc', cursor: undefined }
  ])
  assert.deepEqual(saved, [['task', 'asc']])
  assert.deepEqual(workspace.state.items.map(item => item.id), [9])
})

test('task shuffle sends the loaded version and reloads the first random page', async () => {
  const calls = []
  const { workspace } = fixture({
    listPreferences: async () => [],
    listTasks: async query => {
      calls.push(['list', query])
      return { items: [{ id: 9 }, { id: 8 }], nextCursor: null, orderVersion: query.sort ? 5 : 4 }
    },
    reorderTasks: async change => calls.push(['write', change]),
    setOrderMode: async (scope, mode) => calls.push(['mode', scope, mode])
  }, new Map(), { deadlineScope: 'task' })
  await workspace.loadTasks()
  await workspace.reorder({ action: 'SHUFFLE' })
  assert.deepEqual(calls, [
    ['list', { deadlineOrder: 'asc', cursor: undefined }],
    ['write', { action: 'SHUFFLE', version: 4 }],
    ['mode', 'task', 'random'],
    ['list', { sort: 'random', cursor: undefined }]
  ])
  assert.equal(workspace.state.taskOrderVersion, 5)
})

test('deadline creation keeps step alignment and unknown results replay exactly the same UTC payload', async () => {
  const calls = []
  const storage = new Map()
  const api = { createTask: async (payload, requestKey) => {
    calls.push([structuredClone(payload), requestKey])
    if (calls.length === 1) throw new Error('lost response')
    return task
  } }
  const first = fixture(api, storage).workspace
  await first.open()
  first.state.draft.title = 'Task'
  first.state.draft.steps.splice(0, 2, 'first', 'second', 'third')
  first.state.draft.deadlineAt = '2027-01-02T10:00:00.000Z'
  first.setDraftStepDeadline(1, '2027-01-03T10:00:00.000Z')
  first.removeStep(0)
  await first.confirm()
  const second = fixture(api, storage).workspace
  await second.open()
  await second.confirm()
  assert.deepEqual(calls[0], calls[1])
  assert.deepEqual(calls[1][0], { title: 'Task', steps: ['second', 'third'],
    deadlineAt: '2027-01-02T10:00:00.000Z', stepDeadlines: ['2027-01-03T10:00:00.000Z', null] })
})

test('step deadlines are sorted independently with stable ties, nulls last and explicit overdue states', () => {
  const due = '2027-01-02T10:00:00.000Z'
  const local = '2027-01-02T10:30'
  assert.equal(toLocalDeadline(fromLocalDeadline(local)), local)
  assert.equal(fromLocalDeadline(''), null)
  const steps = [{ id: 1, stepOrder: 1 }, { id: 2, stepOrder: 2, deadlineAt: due },
    { id: 3, stepOrder: 3, deadlineAt: due }, { id: 4, stepOrder: 4, deadlineAt: '2027-01-01T10:00:00Z' }]
  assert.deepEqual(orderedSteps(steps, 'asc').map(step => step.id), [4, 2, 3, 1])
  assert.deepEqual(orderedSteps(steps, 'desc').map(step => step.id), [2, 3, 4, 1])
  assert.equal(isOverdue(due, true, Date.parse(due)), true)
  assert.equal(isOverdue(due, false, Date.parse(due)), false)
  assert.equal(isOverdue(null, true, Date.parse(due)), false)
})

test('generating produces an editable unsaved draft and never confirms it', async () => {
  const { workspace: w, calls } = fixture()
  await w.open()
  w.state.description = 'Prepare tomorrow meeting'
  await w.generate()
  assert.equal(w.state.user.id, 7)
  assert.equal(w.state.savedTask, null)
  assert.equal(w.state.draft.title, 'Prepare meeting')
  assert.deepEqual([...w.state.draft.steps], ['Open notes', 'Write one point'])
  assert.deepEqual(calls, [['suggest', 'Prepare tomorrow meeting']])
})

test('manual edited confirmation is explicit and only sends the current title and steps', async () => {
  const { workspace: w, calls, saved, storage } = fixture()
  await w.open()
  Object.assign(w.state.draft, { title: ' Edited task ', steps: [' a ', 'b'] })
  await w.confirm()
  assert.deepEqual(calls, [['create', { title: 'Edited task', steps: ['a', 'b'] }, key]])
  assert.equal(w.state.savedTask.id, 70)
  assert.deepEqual(saved, ['70'])
  assert.equal(storage.size, 0)
})

test('model failure preserves existing draft and manual confirmation remains available', async () => {
  const { workspace: w, calls } = fixture({ suggest: async () => { throw failed(502, 'MODEL_UNAVAILABLE') } })
  await w.open()
  Object.assign(w.state.draft, { title: 'Manual task', steps: ['a', 'b'] })
  w.state.description = 'Help'
  await w.generate()
  assert.match(w.state.error, /手动/)
  assert.doesNotMatch(w.state.error, /private/)
  assert.equal(w.state.draft.title, 'Manual task')
  await w.confirm()
  assert.equal(calls.filter(row => row[0] === 'create').length, 1)
})

test('validates 1/2/5/6 step and text boundaries before any confirmation', async () => {
  for (const steps of [['one'], Array(6).fill('a'), ['', 'b'], ['a'.repeat(501), 'b']]) {
    const { workspace: w, calls } = fixture()
    await w.open()
    Object.assign(w.state.draft, { title: 'Task', steps })
    await w.confirm()
    assert.ok(w.state.error)
    assert.equal(calls.length, 0)
  }
  for (const length of [2, 5]) {
    const { workspace: w, calls } = fixture()
    await w.open()
    Object.assign(w.state.draft, { title: '😀'.repeat(200), steps: Array.from({ length }, (_, i) => `Step ${i}`) })
    await w.confirm()
    assert.equal(calls.length, 1)
  }
})

test('identity failure and changed identity cannot send or transfer drafts', async () => {
  const first = fixture({ getMe: async () => { throw failed(403, 'FORBIDDEN') } })
  await first.workspace.open()
  await first.workspace.generate()
  await first.workspace.confirm()
  assert.equal(first.calls.length, 0)
  assert.equal(first.workspace.state.user, null)
  const { workspace: w, api, calls } = fixture()
  await w.open()
  Object.assign(w.state.draft, { title: 'Task', steps: ['a', 'b'] })
  api.getMe = async () => ({ ...user, id: 8 })
  await w.confirm()
  assert.match(w.state.error, /身份.*变化/)
  assert.equal(calls.length, 0)
})

test('response lost after commit retries the identical payload and key, including after refresh', async () => {
  const storage = new Map()
  const sent = []
  const first = fixture({ createTask: async (payload, k) => { sent.push([structuredClone(payload), k]); throw new Error('connection lost') } }, storage)
  await first.workspace.open()
  Object.assign(first.workspace.state.draft, { title: 'Pending task', steps: ['a', 'b'] })
  await first.workspace.confirm()
  assert.ok(first.workspace.state.pending)
  assert.equal(storage.size, 1)
  const second = fixture({ createTask: async (payload, k) => { sent.push([structuredClone(payload), k]); return task } }, storage)
  await second.workspace.open()
  assert.equal(sent.length, 1, 'refresh must not automatically retry')
  assert.equal(second.workspace.state.draft.title, 'Pending task')
  second.workspace.state.draft.title = 'A direct mutation must not change a pending request'
  await second.workspace.confirm()
  assert.deepEqual(sent, [[{ title: 'Pending task', steps: ['a', 'b'] }, key], [{ title: 'Pending task', steps: ['a', 'b'] }, key]])
  assert.equal(storage.size, 0)
})

test('temporary identity rejection during replay cannot delete an unknown committed request key', async () => {
  const sent = []
  let rejectIdentity = false
  let completed = false
  let serial = 0
  const storage = new Map()
  const w = createTaskWorkspace({
    getMe: async () => { if (rejectIdentity) throw failed(403, 'FORBIDDEN'); return user },
    createTask: async (payload, requestKey) => {
      sent.push([structuredClone(payload), requestKey])
      if (!completed) { completed = true; throw new Error('response lost after commit') }
      return task
    }
  }, { storage: { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, v), removeItem: k => storage.delete(k) },
    createRequestKey: () => `${key.slice(0, -1)}${serial++}` })
  await w.open()
  Object.assign(w.state.draft, { title: 'Pending', steps: ['a', 'b'] })
  await w.confirm()
  const original = JSON.stringify(w.state.pending)
  rejectIdentity = true
  await w.confirm()
  assert.equal(JSON.stringify(w.state.pending), original)
  assert.equal(storage.size, 1)
  rejectIdentity = false
  await w.confirm()
  assert.deepEqual(sent[0], sent[1])
  assert.equal(serial, 1)
})

test('generation checks current identity and explicit reopening removes old description', async () => {
  let generated = 0
  const { workspace: w, api } = fixture({ suggest: async () => { generated++; return candidate } })
  await w.open()
  w.state.description = 'Private task from user A'
  w.state.suggestion = candidate
  api.getMe = async () => ({ ...user, id: 8 })
  await w.generate()
  assert.equal(generated, 0)
  assert.equal(w.state.description, '')
  assert.equal(w.state.suggestion, null)
  await w.open()
  assert.equal(w.state.user.id, 8)
  assert.equal(w.state.description, '')
})

test('duplicate clicks cannot send a second confirmation while the first is pending', async () => {
  const reply = deferred()
  let count = 0
  const { workspace: w } = fixture({ createTask: async () => { count++; return reply.promise } })
  await w.open()
  Object.assign(w.state.draft, { title: 'Task', steps: ['a', 'b'] })
  const first = w.confirm()
  const second = w.confirm()
  await Promise.resolve()
  reply.resolve(task)
  await Promise.all([first, second])
  assert.equal(count, 1)
})

test('refresh of a saved URL reads its actual server task without generating or saving', async () => {
  const { workspace: w, calls } = fixture()
  await w.open('70')
  assert.equal(w.state.savedTask.id, 70)
  assert.deepEqual(calls, [['get', '70']])
})

test('invalid or foreign task URLs never invent saved task data', async () => {
  for (const id of [null, '', '0', '1/other', '1.5', '9223372036854775808']) {
    const { workspace: w, calls } = fixture()
    await w.open(id)
    assert.equal(w.state.savedTask, null)
    assert.ok(w.state.error)
    assert.equal(calls.length, 0)
  }
  const { workspace: w } = fixture({ getTask: async () => { throw failed(404, 'NOT_FOUND') } })
  await w.open('70')
  assert.equal(w.state.savedTask, null)
  assert.match(w.state.error, /未找到/)
})

test('offline mode blocks remote actions and reconnect never automatically retries', async () => {
  const { workspace: w, calls } = fixture()
  await w.open()
  w.setOnline(false)
  w.state.description = 'Task'
  Object.assign(w.state.draft, { title: 'Task', steps: ['a', 'b'] })
  await w.generate()
  await w.confirm()
  w.setOnline(true)
  assert.equal(calls.length, 0)
  await w.confirm()
  assert.equal(calls.length, 1)
})

test('unavailable or corrupt browser storage cannot silently create a replacement intent', async () => {
  const first = fixture()
  await first.workspace.open()
  Object.assign(first.workspace.state.draft, { title: 'Task', steps: ['a', 'b'] })
  first.storage.set('focusbuddy:pending-task:v1:7', 'broken JSON')
  const next = fixture({}, first.storage)
  await next.workspace.open()
  await next.workspace.confirm()
  assert.ok(next.workspace.state.recoveryError)
  assert.equal(next.calls.length, 0)
  const brokenStorage = { getItem: () => null, setItem: () => { throw new Error('denied') }, removeItem: () => {} }
  let count = 0
  const w = createTaskWorkspace({ getMe: async () => user, createTask: async () => { count++; return task } }, { storage: brokenStorage, createRequestKey: () => key })
  await w.open()
  Object.assign(w.state.draft, { title: 'Task', steps: ['a', 'b'] })
  await w.confirm()
  assert.equal(count, 0)
  assert.match(w.state.error, /暂存/)
})

test('late responses and disposed workspaces cannot overwrite a later task page', async () => {
  const reply = deferred()
  let signal
  const { workspace: w } = fixture({ suggest: async (_, options) => { signal = options.signal; return reply.promise } })
  await w.open()
  w.state.description = 'Task'
  const pending = w.generate()
  await Promise.resolve()
  await w.open('70')
  assert.equal(signal.aborted, true)
  reply.resolve(candidate)
  await pending
  assert.equal(w.state.savedTask.id, 70)
  assert.equal(w.state.draft.title, '')
  w.dispose()
  await w.generate()
  assert.equal(w.state.savedTask.id, 70)
})


test('cursor pages preserve server order, deduplicate and retain the cursor after failure', async () => {
  const seen = []
  let fail = true
  const { workspace: w } = fixture({ listTasks: async ({ beforeId }) => {
    seen.push(beforeId)
    if (beforeId && fail) { fail = false; throw new Error('lost page') }
    return beforeId ? { items: [{ id: 8 }, { id: 7 }], nextBeforeId: null }
      : { items: [{ id: 9 }, { id: 8 }], nextBeforeId: 8 }
  } })
  await w.loadTasks()
  assert.deepEqual(w.state.items.map(t => t.id), [9, 8])
  await w.loadTasks({ more: true })
  assert.equal(w.state.nextBeforeId, 8)
  assert.deepEqual(w.state.items.map(t => t.id), [9, 8])
  assert.ok(w.state.error)
  await w.loadTasks({ more: true })
  assert.deepEqual(w.state.items.map(t => t.id), [9, 8, 7])
  await w.loadTasks({ more: true })
  assert.deepEqual(seen, [undefined, 8, 8])
})

test('empty lists stay empty and list reads never create or restore a task intent', async () => {
  const { workspace: w, calls, storage } = fixture({ listTasks: async () => ({ items: [], nextBeforeId: null }) })
  await w.loadTasks()
  assert.deepEqual(w.state.items, [])
  assert.equal(w.state.savedTask, null)
  assert.equal(storage.size, 0)
  assert.equal(calls.some(call => call[0] === 'create'), false)
})

test('step completion is explicit, prevents duplicate clicks and never completes the parent', async () => {
  let resolve
  let requests = 0
  const original = { id: 70, status: 'TODO', steps: [{ id: 71, status: 'TODO' }, { id: 72, status: 'TODO' }] }
  const { workspace: w } = fixture({ getTask: async () => original, completeStep: async () => {
    requests++; return new Promise(done => { resolve = done })
  } })
  await w.open('70')
  const pending = w.completeStep(71)
  await new Promise(done => setImmediate(done))
  await w.completeStep(71)
  assert.equal(requests, 1)
  assert.equal(w.state.savedTask.steps[0].status, 'TODO')
  resolve({ ...original, steps: [{ id: 71, status: 'COMPLETED' }, original.steps[1]] })
  await pending
  assert.equal(w.state.savedTask.steps[0].status, 'COMPLETED')
  assert.equal(w.state.savedTask.status, 'TODO')
})

test('task completion applies the server result and does not mark remaining steps complete', async () => {
  const original = { id: 70, status: 'TODO', steps: [{ id: 71, status: 'TODO' }] }
  let writes = 0
  const { workspace: w } = fixture({ getTask: async () => original, completeTask: async () => {
    writes++; return { ...original, status: 'COMPLETED' }
  } })
  await w.open('70')
  await w.completeTask()
  await w.completeTask()
  assert.equal(writes, 1)
  assert.equal(w.state.savedTask.status, 'COMPLETED')
  assert.equal(w.state.savedTask.steps[0].status, 'TODO')
})

test('cancel conflict preserves the task and a subsequent explicit reload reads the server', async () => {
  let reads = 0
  const original = { id: 70, status: 'TODO', steps: [] }
  const { workspace: w } = fixture({ getTask: async () => ({ ...original, version: ++reads }),
    cancelTask: async () => { throw { response: { status: 409, data: { code: 'CONFLICT' } } } } })
  await w.open('70')
  await w.cancelTask()
  assert.equal(w.state.savedTask.status, 'TODO')
  assert.match(w.state.error, /专注|状态/)
  await w.open('70')
  assert.equal(reads, 2)
  assert.equal(w.state.savedTask.version, 2)
})

test('successful cancellation synchronizes loaded summaries from the server', async () => {
  const original = { id: 70, status: 'TODO', steps: [] }
  const { workspace: w } = fixture({ listTasks: async () => ({ items: [original], nextBeforeId: null }),
    getTask: async () => original, cancelTask: async () => ({ ...original, status: 'CANCELLED' }) })
  await w.loadTasks()
  await w.selectTask(70)
  await w.cancelTask()
  assert.equal(w.state.savedTask.status, 'CANCELLED')
  assert.equal(w.state.items[0].status, 'CANCELLED')
})

test('identity change blocks task mutations and discards visible data from the former user', async () => {
  let identityReads = 0
  let writes = 0
  const { workspace: w } = fixture({ getMe: async () => (++identityReads === 1 ? user : { ...user, id: 8 }),
    completeTask: async () => { writes++; return task } })
  await w.open('70')
  await w.completeTask()
  assert.equal(writes, 0)
  assert.equal(w.state.savedTask, null)
  assert.match(w.state.error, /身份/)
})

// Chat shares the existing workspace, identity checks and confirmed task writer.
const conversation = '65b420cf-75fb-4c8d-9c9f-67c02bb30b28'
const chatReply = (toolResults = [], extra = {}) => ({ reply: '请核对结果。', toolResults, conversationId: conversation,
  evidence_record_ids: [], evidence_status: 'GENERAL_ADVICE', evidence_records: [], ...extra })
const repairedTrace = {
  totalMs: 1240, firstRoundModelTtftMs: 90, modelRounds: 2, toolCalls: 0, repairAttempts: 1,
  formatCleaned: false, disposition: 'REPAIRED_PASSED', promptTokens: 40, completionTokens: 12, totalTokens: 52
}
const candidateKey = '35235885-162c-4cdd-9a1a-e5d3867f3591'
const pendingTool = (requestId = candidateKey) => ({ toolName: 'create_micro_task', result: { code: 'PENDING_CONFIRMATION',
  pendingAction: { type: 'CREATE_MICRO_TASK', requestId,
    candidate: { title: 'Agent task', category: 'study', steps: ['Open paper', 'Write a question'] } }, task: null } })

test('execution help validates the selected step and keeps the original context on retry', async () => {
  const { helpTarget, helpLabel } = await import('../src/composables/taskHelp.js')
  const target = helpTarget({ helpTask: '41', helpStep: '12', helpSession: '9' })
  assert.deepEqual(target, { taskId: 41, stepId: 12, sessionId: 9 })
  assert.equal(helpTarget({ helpTask: '41', helpStep: ['12'] }), null)
  assert.equal(helpTarget({ helpTask: '9007199254740992' }), null)
  const task = { id: 41, title: '实验', status: 'IN_PROGRESS', steps: [
    { id: 11, description: '画图', status: 'COMPLETED' }, { id: 12, description: '分析', status: 'TODO' }] }
  assert.equal(helpLabel(task, target), '实验 · 分析')
  assert.equal(helpLabel(task, { ...target, stepId: 11 }), '')
  assert.equal(helpLabel({ ...task, status: 'COMPLETED' }, target), '')
  const sent = []
  const { workspace: w, calls } = fixture({ chat: async payload => {
    sent.push(payload)
    if (sent.length === 1) throw new Error('offline')
    return chatReply()
  } })
  await w.open()
  w.state.description = '我不知道怎么解释结果'
  await w.sendChat({ context: target })
  await w.sendChat({ retry: true })
  assert.deepEqual(sent[0], { message: '我不知道怎么解释结果', context: target })
  assert.deepEqual(sent[1], sent[0])
  assert.equal(w.state.candidateQueue.length, 0)
  assert.equal(calls.length, 0)
})

test('chat posts only a message then continues the returned conversation, never saving or starting', async () => {
  const sent = []
  const { workspace: w, calls } = fixture({ chat: async payload => { sent.push(payload); return chatReply() } })
  await w.open()
  w.state.description = '  Check my task  '
  await w.sendChat()
  assert.deepEqual(sent, [{ message: 'Check my task' }])
  assert.deepEqual(w.state.messages.map(m => m.role), ['user', 'assistant'])
  assert.equal(w.state.messages[1].text, '请核对结果。')
  w.state.description = 'And now?'
  await w.sendChat()
  assert.deepEqual(sent[1], { message: 'And now?', conversationId: conversation })
  assert.equal(calls.length, 0)
})

test('pending action needs explicit adoption and the original edited confirmation writer with a fresh key', async () => {
  const { workspace: w, calls, storage } = fixture({ chat: async () => chatReply([pendingTool()]) })
  await w.open()
  w.state.description = 'Help me prepare'
  await w.sendChat()
  assert.equal(w.state.draft.title, '')
  assert.equal(w.state.pending, null)
  assert.equal(storage.size, 0)
  assert.equal(calls.length, 0)
  await w.useChatCandidate(candidateKey)
  assert.equal(w.state.draft.title, 'Agent task')
  assert.equal(w.state.draft.category, 'study')
  w.state.draft.title = 'Edited agent task'
  await w.confirm()
  assert.deepEqual(calls, [['create', { title: 'Edited agent task', category: 'study', steps: ['Open paper', 'Write a question'] }, key]])
  assert.equal(w.state.savedTask.id, 70)
})

const confirmedToolResult = { operationId: 'a'.repeat(64), toolResult: {
  toolName: 'create_micro_task', result: { code: 'SAVED', task: { id: 70, status: 'TODO', stepCount: 2 } }
} }

test('identical persisted cards keep separate UUIDs when the final draft is edited and confirmed', async () => {
  const secondKey = '35235885-162c-4cdd-9a1a-e5d3867f3592'
  const jobId = '35235885-162c-4cdd-9a1a-e5d3867f3593'
  const keys = [key]
  const calls = []
  const { workspace: w, saved } = fixture({ chat: async () => chatReply([pendingTool(), pendingTool(secondKey)], {
    requestId: key, jobId, status: 'SUCCEEDED'
  }), createTask: async (payload, requestKey, options) => {
    calls.push(['create', structuredClone(payload), requestKey, options.candidate])
    return confirmedToolResult
  } }, new Map(), { chatJobs: true, createRequestKey: () => keys.shift() })
  await w.open()
  w.state.description = 'Give me two options'
  await w.sendChat()
  const cards = w.state.messages[1].tools
  assert.deepEqual(cards.map(card => card.requestId), [candidateKey, secondKey])
  assert.deepEqual(cards[0].candidate, cards[1].candidate)
  await w.useChatCandidate(candidateKey)
  assert.equal(w.state.selectedCandidateId, candidateKey)
  w.state.draft.steps[0] = 'Edited only in the first draft'
  w.state.draft.deadlineAt = '2026-11-25T03:04:05Z'
  w.discardChatCandidate()
  assert.equal(w.state.selectedCandidateId, null)
  assert.deepEqual(w.state.draft, { title: '', steps: ['', ''] })
  assert.deepEqual(calls, [])
  await w.useChatCandidate(secondKey)
  assert.equal(w.state.selectedCandidateId, secondKey)
  assert.deepEqual(w.state.draft.steps, ['Open paper', 'Write a question'])
  assert.equal(w.state.draft.deadlineAt, undefined)
  w.state.draft.title = ' Edited title '
  w.state.draft.deadlineAt = '2026-11-25T03:04:05Z'
  w.setDraftStepDeadline(1, '2026-11-25T01:04:05.1234Z')
  await w.confirm()
  assert.deepEqual(calls, [['create', { title: 'Edited title', category: 'study', steps: ['Open paper', 'Write a question'],
    deadlineAt: '2026-11-25T03:04:05.000Z', stepDeadlines: [null, '2026-11-25T01:04:05.123Z'] }, secondKey, true]])
  assert.equal(w.state.selectedCandidateId, null)
  assert.deepEqual(saved, ['70'])
  assert.equal(cards[0].candidate.title, 'Agent task')
  assert.equal(cards[1].candidate.title, 'Agent task')
})

test('a lost candidate save response retries the same edited payload and slot UUID after reload', async () => {
  const storage = new Map()
  const sent = []
  const createTask = async (payload, requestKey, options) => {
    sent.push([structuredClone(payload), requestKey, options.candidate])
    if (sent.length === 1) throw new Error('lost response')
    return confirmedToolResult
  }
  const first = fixture({
    chat: async () => chatReply([pendingTool()], { requestId: key, jobId: conversation, status: 'SUCCEEDED' }),
    createTask
  }, storage, { chatJobs: true })
  await first.workspace.open()
  first.workspace.state.description = 'Give me a task'
  await first.workspace.sendChat()
  await first.workspace.useChatCandidate(candidateKey)
  first.workspace.state.draft.title = 'Edited before confirming'
  await first.workspace.confirm()
  const second = fixture({ createTask }, storage)
  await second.workspace.open()
  await second.workspace.confirm()
  assert.deepEqual(sent, Array(2).fill([{ title: 'Edited before confirming', category: 'study',
    steps: ['Open paper', 'Write a question'] }, candidateKey, true]))
  assert.deepEqual(second.saved, ['70'])
  assert.equal(storage.size, 0)
})

for (const [status, code] of [[409, 'CONFIRMATION_CONFLICT'], [404, 'CONFIRMATION_NOT_FOUND'], [410, 'CONFIRMATION_INVALIDATED']]) {
  test(`candidate confirmation ${status} invalidates that card without switching to a manual key`, async () => {
    let attempts = 0
    const { workspace: w, storage } = fixture({
      chat: async () => chatReply([pendingTool()], { requestId: key, jobId: conversation, status: 'SUCCEEDED' }),
      createTask: async () => { attempts++; throw failed(status, code) }
    }, new Map(), { chatJobs: true })
    await w.open()
    w.state.description = 'Give me a task'
    await w.sendChat()
    await w.useChatCandidate(candidateKey)
    await w.confirm()
    assert.equal(w.state.selectedCandidateId, null)
    assert.equal(w.state.messages[1].tools[0].kind, 'error')
    assert.equal(storage.size, 0)
    await w.useChatCandidate(candidateKey)
    await w.confirm()
    assert.equal(attempts, 1)
  })
}

test('chat read results expose only allowed fields and do not treat raw history as verified evidence', async () => {
  const secret = 'PRIVATE_TOKEN'
  const tools = [
    { toolName: 'get_task_status', result: { code: 'OK', task: { id: 70, status: 'TODO', stepCount: 2, completedStepCount: 0, token: secret }, session: null, token: secret } },
    { toolName: 'get_user_preferences', result: { code: 'OK', preferences: [{ key: 'reply_style', value: '简短', source: 'USER', token: secret }] } },
    { toolName: 'get_recent_task_records', result: { code: 'OK', records: [{ event_id: '21', task_title: secret }] } },
    { toolName: 'terminal', result: { code: 'OK', token: secret } }
  ]
  const { workspace: w } = fixture({ chat: async () => chatReply(tools) })
  await w.open(); w.state.description = 'Read'; await w.sendChat()
  const reply = w.state.messages[1]
  assert.equal(reply.tools.length, 4)
  assert.equal(reply.tools[0].task.id, 70)
  assert.deepEqual(reply.tools[1].preferences, [{ key: 'reply_style', value: '简短' }])
  assert.equal(reply.evidence.length, 0)
  assert.match(reply.tools[3].summary, /不支持|无法/)
  assert.doesNotMatch(JSON.stringify(reply), /PRIVATE_TOKEN/)
})

test('only matching server-verified evidence is shown, with decimal string IDs unchanged', async () => {
  const record = { event_id: '9223372036854775807', event_time: '2026-11-01T10:00:00Z', event_type: 'USER_REPORTED_NOT_STARTED',
    task_id: 70, task_title: 'Paper', category: 'study', current_task_status: 'TODO', reported_started: false, session_id: null, planned_duration_seconds: null }
  const { workspace: w, api } = fixture({ chat: async () => chatReply([], { evidence_record_ids: [record.event_id], evidence_status: 'VERIFIED_REFERENCES', evidence_records: [record] }) })
  await w.open(); w.state.description = 'Evidence'; await w.sendChat()
  assert.equal(w.state.messages[1].evidence[0].eventId, '9223372036854775807')
  assert.equal(w.state.messages[1].evidence[0].reportedStarted, false)
  api.chat = async () => chatReply([], { evidence_record_ids: ['22'], evidence_status: 'VERIFIED_REFERENCES', evidence_records: [record] })
  w.state.description = 'Bad evidence'; await w.sendChat()
  assert.equal(w.state.messages.length, 3)
  assert.ok(w.state.error)
})

test('absent and explicit null TTFT and token counts stay null in the projected trace', async () => {
  const required = { totalMs: 0, modelRounds: 1, toolCalls: 0, repairAttempts: 0, formatCleaned: false, disposition: 'PASSED' }
  const expected = { ...required, firstRoundModelTtftMs: null, promptTokens: null, completionTokens: null, totalTokens: null }
  for (const trace of [required, expected]) {
    const { workspace: w } = fixture({ chat: async () => chatReply([], { trace }) })
    await w.open()
    w.state.description = 'Metrics'
    await w.sendChat()
    assert.deepEqual(w.state.messages[1].trace, expected)
  }
})

test('malformed trace fields reject the chat response without committing an assistant message', async () => {
  const invalidFields = {
    totalMs: -1, firstRoundModelTtftMs: 1.5, modelRounds: '2', toolCalls: -1, repairAttempts: 2,
    formatCleaned: 'false', disposition: 'UNKNOWN', promptTokens: -1, completionTokens: '12', totalTokens: Number.MAX_SAFE_INTEGER + 1
  }
  const invalidTraces = Object.entries(invalidFields).map(([field, value]) => [field, { ...repairedTrace, [field]: value }])
  for (const [field, trace] of [...invalidTraces, ['array', [repairedTrace]], ['primitive', 'trace']]) {
    const { workspace: w } = fixture({ chat: async () => chatReply([], { trace }) })
    await w.open()
    w.state.description = 'Metrics'
    await w.sendChat()
    assert.equal(w.state.error, 'AI 未返回有效答复或引用，请手动重试；任务草稿已保留。', field)
    assert.deepEqual(w.state.messages.map(entry => [entry.role, entry.status]), [['user', 'failed']], field)
    assert.equal(w.state.conversationId, null, field)
  }
})

test('empty and invalid replies stay failed, retain the draft and never invent an assistant message', async () => {
  for (const response of [null, chatReply([], { reply: '  ' }), chatReply([], { conversationId: 'bad' })]) {
    const { workspace: w, calls } = fixture({ chat: async () => response })
    await w.open(); Object.assign(w.state.draft, { title: 'Manual', steps: ['a', 'b'] })
    w.state.notice = '建议已生成。'; w.state.description = 'Hello'; await w.sendChat()
    assert.equal(w.state.notice, '')
    assert.ok(w.state.error)
    assert.equal(w.state.messages.length, 1)
    assert.equal(w.state.messages[0].status, 'failed')
    assert.equal(w.state.draft.title, 'Manual')
    assert.equal(calls.length, 0)
  }
})

test('timeout has a sanitized explicit retry without duplicating the user row or auto saving', async () => {
  let count = 0
  const { workspace: w, calls } = fixture({ chat: async () => { if (++count === 1) throw failed(504, 'MODEL_TIMEOUT'); return chatReply() } })
  await w.open(); w.state.description = 'Hello'; await w.sendChat()
  assert.match(w.state.error, /超时/)
  assert.doesNotMatch(w.state.error, /private/)
  assert.equal(count, 1)
  await w.sendChat({ retry: true })
  assert.equal(count, 2)
  assert.deepEqual(w.state.messages.map(m => m.role), ['user', 'assistant'])
  assert.equal(calls.length, 0)
})

test('failed tool codes are rendered as failures and SAVED from chat cannot become a local save result', async () => {
  for (const tool of [ { toolName: 'get_task_status', result: { code: 'UNAVAILABLE', message: 'private diagnostic' } },
    { toolName: 'create_micro_task', result: { code: 'SAVED', task: { id: 70, status: 'TODO', stepCount: 2 } } } ]) {
    const { workspace: w, calls } = fixture({ chat: async () => chatReply([tool]) })
    await w.open(); w.state.description = 'Read'; await w.sendChat()
    assert.equal(w.state.messages[1].tools[0].kind, 'error')
    assert.doesNotMatch(JSON.stringify(w.state.messages[1].tools), /private diagnostic/)
    assert.equal(w.state.savedTask, null)
    assert.equal(calls.length, 0)
  }
})

test('chat blocks duplicate submission and ignores a disposed late response', async () => {
  const wait = deferred(); let count = 0
  const { workspace: w } = fixture({ chat: async () => { count++; return wait.promise } })
  await w.open(); w.state.description = 'Hello'
  const first = w.sendChat(); await new Promise(resolve => setImmediate(resolve))
  await w.sendChat(); assert.equal(count, 1)
  w.dispose(); wait.resolve(chatReply()); await first
  assert.equal(w.state.messages.filter(m => m.role === 'assistant').length, 0)
})

test('identity changes during chat discard the reply, transcript and candidate before display', async () => {
  const wait = deferred()
  const { workspace: w, api } = fixture({ chat: async () => wait.promise })
  await w.open(); w.state.description = 'Hello'
  const request = w.sendChat(); await new Promise(resolve => setImmediate(resolve))
  api.getMe = async () => ({ ...user, id: 8 })
  wait.resolve(chatReply([pendingTool()])); await request
  assert.equal(w.state.messages.length, 0)
  assert.equal(w.state.draft.title, '')
  assert.equal(w.state.user, null)
  assert.match(w.state.error, /身份.*变化/)
})

test('a restored unknown save cannot be replaced by chat or an old candidate', async () => {
  const { workspace: w, api, calls } = fixture({ chat: async () => chatReply([pendingTool()]) })
  await w.open(); w.state.description = 'Create'; await w.sendChat(); await w.useChatCandidate(candidateKey)
  api.createTask = async () => { throw new Error('lost response') }
  await w.confirm()
  const payload = JSON.stringify(w.state.pending)
  w.state.description = 'Other'; await w.sendChat(); await w.useChatCandidate(candidateKey)
  assert.equal(JSON.stringify(w.state.pending), payload)
  assert.equal(calls.length, 0)
})

test('agent category survives unknown-save reload and retry with the same request key', async () => {
  const storage = new Map()
  const first = fixture({ chat: async () => chatReply([pendingTool()]), createTask: async () => { throw new Error('lost') } }, storage)
  await first.workspace.open(); first.workspace.state.description = 'Create'; await first.workspace.sendChat()
  await first.workspace.useChatCandidate(candidateKey); await first.workspace.confirm()
  const second = fixture({}, storage); await second.workspace.open(); await second.workspace.confirm()
  assert.deepEqual(second.calls[0], ['create', { title: 'Agent task', category: 'study', steps: ['Open paper', 'Write a question'] }, key])
})

test('legacy generation after an identity change also clears the previous chat transcript', async () => {
  const { workspace: w, api } = fixture({ chat: async () => chatReply([pendingTool()]) })
  await w.open(); w.state.description = 'Create'; await w.sendChat()
  api.getMe = async () => ({ ...user, id: 8 })
  w.state.description = 'Generate'; await w.generate()
  assert.equal(w.state.messages.length, 0)
  assert.equal(w.state.conversationId, null)
  assert.equal(w.state.user, null)
})

test('candidate adoption rechecks identity and hides old chat when identity is no longer accessible', async () => {
  const { workspace: w, api, calls } = fixture({ chat: async () => chatReply([pendingTool()]) })
  await w.open(); w.state.description = 'Create'; await w.sendChat()
  api.getMe = async () => { throw failed(403, 'FORBIDDEN') }
  await w.useChatCandidate(candidateKey)
  assert.equal(w.state.messages.length, 0)
  assert.equal(w.state.draft.title, '')
  assert.equal(w.state.user, null)
  assert.equal(calls.length, 0)
})

test('a failed new suggestion clears the previous success notice and retains its candidate', async () => {
  const { workspace: w, api } = fixture()
  await w.open(); w.state.description = 'First'; await w.generate()
  assert.ok(w.state.notice)
  api.suggest = async () => { throw failed(503, 'MODEL_UNAVAILABLE') }
  w.state.description = 'Second'; await w.generate()
  assert.ok(w.state.error); assert.equal(w.state.notice, '')
  assert.equal(w.state.draft.title, candidate.title)
})

test('stream preview is provisional, cancellation aborts it, and retry reuses the user row', async () => {
  const entered = deferred()
  const late = deferred()
  let requests = 0
  const { workspace: w, calls } = fixture({
    chatStream: async (_, { onEvent, signal }) => {
      if (++requests === 1) {
        onEvent({ type: 'delta', data: { text: '<img src=x>' } })
        entered.resolve(signal)
        return late.promise
      }
      onEvent({ type: 'tool', data: { toolName: 'create_micro_task', phase: 'running', arguments: 'private' } })
      return chatReply([pendingTool()])
    }
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Create'
  const pending = w.sendChat()
  const signal = await entered.promise
  assert.equal(w.state.chatPreview.text, '<img src=x>')
  assert.equal(w.state.messages.length, 1)
  await w.sendChat()
  assert.equal(requests, 1)
  w.cancelChat()
  assert.equal(signal.aborted, true)
  assert.equal(w.state.chatPreview, null)
  assert.equal(w.state.messages[0].status, 'cancelled')
  late.resolve(chatReply())
  await pending
  assert.equal(w.state.messages.length, 1)
  await w.sendChat({ retry: true })
  assert.equal(w.state.messages.length, 2)
  assert.equal(w.state.messages[1].tools[0].kind, 'candidate')
  assert.equal(w.state.draft.title, '')
  assert.equal(calls.length, 0)
})

test('offline and interrupted streams clear provisional text and never auto-retry', async () => {
  const entered = deferred()
  let attempts = 0
  const { workspace: w } = fixture({
    chatStream: async (_, { signal, onEvent }) => {
      attempts++
      onEvent({ type: 'delta', data: { text: 'temporary' } })
      if (attempts === 1) await new Promise((_, reject) => {
        signal.addEventListener('abort', () => reject(new Error('cancelled')), { once: true })
        entered.resolve()
      })
      throw Object.assign(new Error('private'), { code: 'STREAM_INTERRUPTED' })
    }
  }, new Map(), { streamChat: true })
  await w.open(); w.state.description = 'Test'
  const pending = w.sendChat()
  await entered.promise
  w.setOnline(false)
  await pending
  assert.equal(w.state.chatPreview, null)
  assert.equal(w.state.messages[0].status, 'failed')
  w.setOnline(true)
  assert.equal(attempts, 1)
  await w.sendChat({ retry: true })
  assert.equal(w.state.messages.length, 1)
  assert.equal(w.state.chatPreview, null)
  assert.match(w.state.error, /连接中断/)
})

test('app_error after a delta never commits the preview to chat history', async () => {
  const { workspace: w } = fixture({
    chatStream: (_, { onEvent }) => readChatEvents(new ReadableStream({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('event: delta\ndata: {"text":"provisional"}\n\n'
          + 'event: app_error\ndata: {"code":"INVALID_EVIDENCE"}\n\n'))
        controller.close()
      }
    }), onEvent)
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Check my evidence'
  await w.sendChat()
  assert.equal(w.state.chatPreview, null)
  assert.deepEqual(w.state.messages.map(message => [message.role, message.status]), [['user', 'failed']])
})

const sseFrame = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`
const previewFrames = sseFrame('delta', { text: '临时' }) + sseFrame('delta', { text: '内容' })
const thinkingStage = { stage: 'THINKING', round: 1, code: null, elapsedMs: 0 }
const repairingStage = { stage: 'OUTPUT_REPAIRING', round: 2, code: 'REPAIR_INVALID_JSON', elapsedMs: 180 }
const readFixtureEvents = (source, onEvent) => readChatEvents(new ReadableStream({
  start(controller) {
    controller.enqueue(new TextEncoder().encode(source))
    controller.close()
  }
}), onEvent)

test('a stream with output repair delivers a verified reply', async t => {
  const provisional = '临时未核验草稿'
  const record = { event_id: '9223372036854775807', event_time: '2026-11-01T10:00:00Z', event_type: 'USER_REPORTED_NOT_STARTED',
    task_id: 70, task_title: 'Paper', current_task_status: 'TODO', reported_started: false }
  const frames = sseFrame('stage', thinkingStage) + sseFrame('delta', { text: provisional })
    + sseFrame('stage', { ...repairingStage, privateField: 'stage diagnostics' })
    + sseFrame('stage', { stage: 'FINALIZING', round: 2, code: 'EVIDENCE_VERIFIED', elapsedMs: 240 })
    + sseFrame('done', chatReply([], {
      reply: '服务端核验后的正式正文', evidence_status: 'VERIFIED_REFERENCES', evidence_record_ids: [record.event_id],
      evidence_records: [record], trace: { ...repairedTrace, privateField: 'trace diagnostics' }
    }))
  let draft
  let repairing
  const { workspace: w } = fixture({
    chatStream: (_, { onEvent }) => readFixtureEvents(frames, event => {
      onEvent(event)
      if (event.type === 'delta') draft = { ...w.state.chatPreview }
      if (event.data.stage === 'OUTPUT_REPAIRING') repairing = { ...w.state.chatPreview }
    })
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Check my evidence'
  await w.sendChat()

  await t.test('OUTPUT_REPAIRING immediately clears the draft and projects the stage', () => {
    assert.equal(draft.text, provisional)
    assert.equal(draft.stage.stage, 'THINKING')
    assert.equal(repairing.text, '')
    assert.deepEqual(repairing.stage, repairingStage)
  })

  await t.test('done commits the server-verified reply, evidence and projected trace', () => {
    assert.equal(w.state.chatPreview, null)
    assert.equal(w.state.messages.length, 2)
    const entry = w.state.messages[1]
    assert.equal(entry.role, 'assistant')
    assert.equal(entry.text, '服务端核验后的正式正文')
    assert.deepEqual(entry.evidence, [{ eventId: record.event_id, eventTime: record.event_time, taskId: 70, title: 'Paper',
      status: 'TODO', reportedStarted: false }])
    assert.deepEqual(entry.trace, repairedTrace)
  })
})

test('malformed stages preserve the preview and unknown codes are normalized to null', async () => {
  const snapshots = []
  const frames = sseFrame('stage', thinkingStage) + sseFrame('delta', { text: '草稿' })
    + sseFrame('stage', { ...repairingStage, stage: 'UNKNOWN' })
    + sseFrame('stage', { ...repairingStage, round: 0 })
    + sseFrame('stage', { ...repairingStage, elapsedMs: -1 })
    + sseFrame('stage', { ...thinkingStage, stage: 'OUTPUT_VALIDATING', code: 'private diagnostics' })
    + sseFrame('done', chatReply())
  const { workspace: w } = fixture({
    chatStream: (_, { onEvent }) => readFixtureEvents(frames, event => {
      onEvent(event)
      if (event.type === 'stage') snapshots.push({ text: w.state.chatPreview.text, stage: w.state.chatPreview.stage })
    })
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Fixture'
  await w.sendChat()
  assert.deepEqual(snapshots, [
    { text: '', stage: thinkingStage },
    ...Array.from({ length: 3 }, () => ({ text: '草稿', stage: thinkingStage })),
    { text: '草稿', stage: { ...thinkingStage, stage: 'OUTPUT_VALIDATING' } }
  ])
  assert.equal(w.state.messages[1].role, 'assistant')
})

test('agent budget errors preserve the input without suggesting a connection failure or resending', async () => {
  let sent = 0
  const { workspace: w } = fixture({
    chatStream: (_, { onEvent }) => {
      sent++
      return readFixtureEvents(sseFrame('app_error', { code: 'AGENT_LIMIT_REACHED' }), onEvent)
    }
  }, new Map(), { streamChat: true, assistantSession: true })
  await w.open()
  w.state.description = '准备论文分享'
  await w.sendChat()
  assert.match(w.state.error, /处理上限/)
  assert.equal(w.state.description, '准备论文分享')
  assert.equal(w.state.messages[0].status, 'failed')
  assert.equal(sent, 1)
})

test('app_error after OUTPUT_REPAIRING clears the preview and fails the user message', async () => {
  const { workspace: w } = fixture({
    chatStream: (_, { onEvent }) => readFixtureEvents(sseFrame('stage', thinkingStage) + previewFrames
      + sseFrame('stage', repairingStage) + sseFrame('app_error', { code: 'INVALID_EVIDENCE' }), onEvent)
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Check my evidence'
  await w.sendChat()
  assert.equal(w.state.error, 'AI 回复中的引用未通过校验，请手动重试。')
  assert.equal(w.state.chatPreview, null)
  assert.deepEqual(w.state.messages.map(message => [message.role, message.status]), [['user', 'failed']])
})

test('several deltas and duplicate done frames commit only the first validated reply', async () => {
  const { workspace: w, calls } = fixture({
    chatStream: (_, { onEvent }) => readFixtureEvents(previewFrames
      + sseFrame('done', chatReply([], { reply: '正式回答' }))
      + sseFrame('done', chatReply([pendingTool()], { reply: '重复的结束事件' })), onEvent)
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Fixture'
  await w.sendChat()
  assert.deepEqual(w.state.messages.map(message => message.text), ['Fixture', '正式回答'])
  assert.equal(w.state.chatPreview, null)
  assert.equal(w.state.messages[1].tools.length, 0)
  assert.deepEqual(calls, [])
})

test('several deltas are cleared after invalid evidence, model timeout, EOF or malformed done', async () => {
  for (const ending of [
    sseFrame('app_error', { code: 'INVALID_EVIDENCE' }),
    sseFrame('app_error', { code: 'MODEL_TIMEOUT' }),
    '',
    sseFrame('done', { reply: 'missing validated fields' })
  ]) {
    const { workspace: w, calls } = fixture({
      chatStream: (_, { onEvent }) => readFixtureEvents(previewFrames + ending, onEvent)
    }, new Map(), { streamChat: true })
    await w.open()
    w.state.description = 'Fixture'
    await w.sendChat()
    assert.equal(w.state.chatPreview, null)
    assert.deepEqual(w.state.messages.map(message => [message.role, message.status]), [['user', 'failed']])
    assert.equal(w.state.conversationId, null)
    assert.deepEqual(calls, [])
  }
})

test('late events from a cancelled request cannot change the active preview or its final reply', async () => {
  const entries = [deferred(), deferred()]
  const endings = [deferred(), deferred()]
  let count = 0
  const { workspace: w } = fixture({
    chatStream: (_, options) => {
      const index = count++
      entries[index].resolve(options)
      return endings[index].promise
    }
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Fixture'
  const old = w.sendChat()
  const oldStream = await entries[0].promise
  oldStream.onEvent({ type: 'stage', data: repairingStage })
  assert.deepEqual(w.state.chatPreview.stage, repairingStage)
  w.cancelChat()
  w.cancelChat()
  assert.equal(oldStream.signal.aborted, true)
  assert.equal(w.state.chatPreview, null)
  const next = w.sendChat({ retry: true })
  const nextStream = await entries[1].promise
  assert.equal(w.state.chatPreview.stage, null)
  nextStream.onEvent({ type: 'stage', data: thinkingStage })
  nextStream.onEvent({ type: 'delta', data: { text: '当前预览' } })
  oldStream.onEvent({ type: 'delta', data: { text: '过期预览' } })
  oldStream.onEvent({ type: 'stage', data: repairingStage })
  endings[0].resolve(chatReply([], { reply: '过期回答' }))
  await old
  assert.equal(w.state.chatPreview.text, '当前预览')
  assert.deepEqual(w.state.chatPreview.stage, thinkingStage)
  endings[1].resolve(chatReply([], { reply: '当前回答' }))
  await next
  assert.deepEqual(w.state.messages.map(message => message.text), ['Fixture', '当前回答'])
  assert.equal(w.state.chatPreview, null)
})

test('disposing a workspace aborts the stream and clears the preview before late completion', async () => {
  const entered = deferred()
  const done = deferred()
  const { workspace: w } = fixture({
    chatStream: (_, options) => {
      entered.resolve(options)
      return done.promise
    }
  }, new Map(), { streamChat: true })
  await w.open()
  w.state.description = 'Fixture'
  const pending = w.sendChat()
  const stream = await entered.promise
  stream.onEvent({ type: 'delta', data: { text: '卸载前预览' } })
  w.dispose()
  assert.equal(stream.signal.aborted, true)
  assert.equal(w.state.chatPreview, null)
  stream.onEvent({ type: 'delta', data: { text: '卸载后预览' } })
  done.resolve(chatReply([pendingTool()]))
  await pending
  assert.deepEqual(w.state.messages.map(message => [message.role, message.status]), [['user', 'cancelled']])
  assert.equal(w.state.busy, '')
})

const chatJobId = 'f07a7698-b485-4cc2-a259-9e1f23aa2bd3'
const pendingChatStorage = 'focusbuddy:pending-chat:v1:7'
const partialTrace = { ...repairedTrace, toolCalls: 1, repairAttempts: 0, disposition: 'PARTIALLY_SUCCEEDED' }

function partialChat(requestId) {
  return { requestId, jobId: chatJobId, conversationId: key, status: 'PARTIALLY_SUCCEEDED',
    reply: '任务已保存，AI 总结未完成。', evidence_record_ids: [], evidence_records: [], evidence_status: 'GENERAL_ADVICE',
    summaryFailure: { stage: 'AGENT_SUMMARY', code: 'GLOBAL_RATE_LIMITED' },
    trace: { ...partialTrace, privateField: 'trace diagnostics' },
    toolResults: [{ toolName: 'create_micro_task', result: { code: 'SAVED', task: { id: 70, stepCount: 2, status: 'TODO' } } }] }
}

for (const streamChat of [false, true]) {
  const channel = streamChat ? 'SSE' : 'HTTP'
  test(`${channel} idempotent replay preserves the projected trace`, async () => {
    const requests = []
    const queries = []
    const delivery = chatReply([], { requestId: key, jobId: chatJobId, status: 'SUCCEEDED',
      trace: { ...repairedTrace, privateField: 'trace diagnostics' } })
    const replay = async (body, { requestId, onEvent }) => {
      requests.push([body, requestId])
      if (requests.length === 1) throw new Error('network interrupted')
      return streamChat ? readFixtureEvents(sseFrame('done', delivery), onEvent) : delivery
    }
    const { workspace: w, storage } = fixture({
      [streamChat ? 'chatStream' : 'chat']: replay,
      getChatJob: async requestId => { queries.push(requestId); throw failed(404, 'NOT_FOUND') }
    }, new Map(), { streamChat, chatJobs: true })
    await w.open()
    w.state.description = 'Replay my request'
    await w.sendChat()
    assert.equal(storage.get(pendingChatStorage), key)
    await w.sendChat({ retry: true })
    assert.deepEqual(queries, [key])
    assert.deepEqual(requests, [[{ message: 'Replay my request' }, key], [{ message: 'Replay my request' }, key]])
    assert.equal(w.state.messages.length, 2)
    assert.deepEqual(w.state.messages[1].trace, repairedTrace)
    assert.equal(storage.has(pendingChatStorage), false)
  })

  test(`${channel} partial success keeps the saved tool, summary failure and trace`, async () => {
    const delivery = partialChat(key)
    const { workspace: w } = fixture({
      [streamChat ? 'chatStream' : 'chat']: async (_, { onEvent }) =>
        streamChat ? readFixtureEvents(sseFrame('done', delivery), onEvent) : delivery
    }, new Map(), { streamChat, chatJobs: true })
    await w.open()
    w.state.description = 'Save the task'
    await w.sendChat()
    const entry = w.state.messages[1]
    assert.equal(entry.tools[0].kind, 'saved')
    assert.match(entry.summaryFailure, /AI 请求较多/)
    assert.deepEqual(entry.trace, partialTrace)
  })
}

test('GET job recovery projects the trace from job.result', async () => {
  const result = chatReply([], { requestId: key, jobId: chatJobId, status: 'SUCCEEDED',
    trace: { ...repairedTrace, privateField: 'trace diagnostics' } })
  const queries = []
  const { workspace: w, storage } = fixture({
    getChatJob: async requestId => {
      queries.push(requestId)
      return { requestId, jobId: chatJobId, status: 'SUCCEEDED', resultAvailability: 'AVAILABLE', result }
    }
  }, new Map([[pendingChatStorage, key]]), { chatJobs: true })
  await w.open()
  assert.deepEqual(queries, [key])
  assert.equal(w.state.messages.length, 1)
  assert.deepEqual(w.state.messages[0].trace, repairedTrace)
  assert.equal(storage.has(pendingChatStorage), false)
})

test('legacy deliveries with omitted or null trace commit directly and from job.result', async () => {
  for (const extra of [{}, { trace: null }]) {
    const delivery = chatReply([], { requestId: key, jobId: chatJobId, status: 'SUCCEEDED', ...extra })
    const options = { chatJobs: true }
    const direct = fixture({ chat: async () => delivery }, new Map(), options).workspace
    const recovered = fixture({
      getChatJob: async requestId => ({ requestId, jobId: chatJobId, status: delivery.status, resultAvailability: 'AVAILABLE', result: delivery })
    }, new Map([[pendingChatStorage, key]]), options).workspace
    await direct.open()
    direct.state.description = 'Legacy result'
    await direct.sendChat()
    await recovered.open()
    for (const [workspace, index] of [[direct, 1], [recovered, 0]]) {
      const entry = workspace.state.messages[index]
      assert.equal(workspace.state.error, '')
      assert.equal(entry.role, 'assistant')
      assert.equal(entry.trace, undefined)
      assert.equal(Object.hasOwn(entry, 'trace'), false)
    }
  }
})

test('chat jobs freeze the request UUID and clear it when recovery returns a partial success', async () => {
  const requests = []
  const queries = []
  const result = partialChat(key)
  const { workspace: w, storage } = fixture({
    chatStream: async (body, options) => {
      requests.push([body, options.requestId])
      if (requests.length === 1) throw new Error('network interrupted')
      return { requestId: key, jobId: chatJobId, status: 'RUNNING' }
    },
    getChatJob: async requestId => {
      queries.push(requestId)
      if (queries.length === 1) throw failed(404, 'NOT_FOUND')
      return { requestId, jobId: chatJobId, status: result.status, resultAvailability: 'AVAILABLE', result }
    }
  }, new Map([['focusbuddy:pending-chat:v1:8', chatJobId]]), { streamChat: true, chatJobs: true })
  await w.open()
  w.state.description = 'Original idea'
  await w.sendChat()
  assert.equal(storage.get(pendingChatStorage), key)
  w.state.description = 'Edited independently'
  await w.sendChat({ retry: true })
  assert.deepEqual(requests, Array.from({ length: 2 }, () => [{ message: 'Original idea' }, key]))
  await w.sendChat({ retry: true })
  assert.deepEqual(queries, [key, key])
  assert.equal(w.state.chatRetry, null)
  assert.equal(storage.has(pendingChatStorage), false)
  assert.equal(storage.get('focusbuddy:pending-chat:v1:8'), chatJobId)
  assert.equal(w.state.messages.length, 2)
  assert.equal(w.state.messages[1].tools[0].kind, 'saved')
  assert.equal(w.state.messages[1].tools[0].task.id, 70)
  assert.match(w.state.messages[1].summaryFailure, /AI 请求较多/)
  assert.deepEqual(w.state.messages[1].trace, partialTrace)
  assert.equal(w.state.description, 'Edited independently')
  w.dispose()
})

test('410 expired and invalidated chat results clear the per-user key and stop retrying', async () => {
  for (const code of ['CHAT_RESULT_EXPIRED', 'CHAT_RESULT_UNAVAILABLE']) {
    const calls = []
    const { workspace: w, storage } = fixture({
      chatStream: async (_, { requestId }) => {
        calls.push(requestId)
        throw failed(410, code)
      }
    }, new Map(), { streamChat: true, chatJobs: true })
    await w.open()
    w.state.description = 'Pending'
    await w.sendChat()
    await w.sendChat({ retry: true })
    assert.deepEqual(calls, [key])
    assert.equal(w.state.chatRetry, null)
    assert.equal(storage.has(pendingChatStorage), false)
    w.dispose()
  }
})

test('a refreshed workspace queries only the saved UUID and renders its partial result once', async () => {
  const result = partialChat(key)
  const { workspace: w, storage } = fixture({
    chatStream: async () => assert.fail('refresh must not create a new job'),
    getChatJob: async requestId => ({ requestId, jobId: chatJobId, status: result.status, resultAvailability: 'AVAILABLE', result })
  }, new Map([[pendingChatStorage, key]]), { streamChat: true, chatJobs: true })
  await w.open()
  await w.sendChat({ retry: true })
  assert.equal(w.state.messages.length, 1)
  assert.equal(w.state.messages[0].tools[0].kind, 'saved')
  assert.match(w.state.messages[0].summaryFailure, /AI 请求较多/)
  assert.deepEqual(w.state.messages[0].trace, partialTrace)
  assert.equal(w.state.chatRetry, null)
  assert.equal(storage.has(pendingChatStorage), false)
  w.dispose()
})

const assistantStorageKey = 'focusbuddy:assistant-session:v1:7'
const pendingTaskStorageKey = 'focusbuddy:pending-task:v1:7'
const secondCandidateKey = '35235885-162c-4cdd-9a1a-e5d3867f3592'
const completionPaths = [
  { label: '  Outline  ', approach: '  Start with a short outline.  ', steps: ['List points', 'Write a heading'] },
  { label: 'Read', approach: 'Begin with the source.', title: 'Read the source', category: 'reading', steps: ['Read the abstract', 'Mark one sentence'] }
]

function pathTool(requestId, paths) {
  const tool = pendingTool(requestId)
  tool.result.pendingAction.paths = paths
  return tool
}

function assistantFixture(overrides = {}, storage = new Map(), options = {}) {
  return fixture(overrides, storage, {
    assistantSession: true,
    createRequestKey: () => crypto.randomUUID(),
    storage: {
      getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, v),
      removeItem: k => storage.delete(k), keys: () => storage.keys()
    },
    ...options
  })
}

test('assistant restores conversation, independent path drafts and checkboxes after reopening', async () => {
  const requests = []
  const outline = expandedPathQueueId(candidateKey, 0)
  const read = expandedPathQueueId(candidateKey, 1)
  const chat = async request => {
    requests.push(request)
    return chatReply([pathTool(candidateKey, completionPaths), pendingTool(secondCandidateKey)])
  }
  const { workspace: w, storage } = assistantFixture({ chat })
  await w.open()
  w.state.description = 'Help plan two tasks'
  await w.sendChat()
  assert.deepEqual(w.state.candidateQueue, [])
  assert.equal(w.state.activeQueueId, null)
  for (const [id, path] of [[candidateKey, 0], [candidateKey, 1], [secondCandidateKey, null]]) {
    assert.equal(w.isChatCandidateSelected(id, path), false)
    assert.equal(w.toggleChatCandidate(id, path), true)
    assert.equal(w.isChatCandidateSelected(id, path), true)
  }
  assert.deepEqual(w.state.candidateQueue.map(item => item.id), [outline, read, secondCandidateKey])
  assert.deepEqual(w.state.candidateQueue.map(item => item.checked), [true, true, true])
  assert.deepEqual(w.state.candidateQueue.map(item => item.paths[0].draft.title), ['Agent task · Outline', 'Read the source', 'Agent task'])
  assert.equal(w.state.activeQueueId, secondCandidateKey)
  w.selectQueueItem(outline)
  assert.deepEqual(w.state.messages[1].tools[0].paths[0], {
    label: 'Outline', approach: 'Start with a short outline.', title: 'Agent task', category: 'study', steps: ['List points', 'Write a heading']
  })
  w.state.draft.title = 'My outline'
  w.state.draft.deadlineAt = '2026-11-29T10:00:00.000Z'
  w.setDraftStepDeadline(1, '2026-11-29T09:30:00.000Z')
  await w.useChatCandidate(candidateKey, 1)
  assert.equal(w.state.activeQueueId, read)
  w.state.draft.steps[0] = 'Read the first section instead'
  w.toggleQueueChecked(read)
  w.toggleQueueChecked(secondCandidateKey)
  w.state.description = 'A follow-up draft'
  w.dispose()

  const { workspace: restored } = assistantFixture({ chat }, storage)
  await restored.open()
  assert.equal(restored.state.conversationId, conversation)
  assert.equal(restored.state.description, 'A follow-up draft')
  assert.deepEqual(restored.state.messages.map(entry => entry.role), ['user', 'assistant'])
  assert.deepEqual(restored.state.candidateQueue.map(item => item.checked), [true, false, false])
  assert.equal(restored.state.activeQueueId, read)
  assert.equal(restored.state.draft.steps[0], 'Read the first section instead')
  await restored.useChatCandidate(candidateKey, 0)
  assert.deepEqual(restored.state.draft, { title: 'My outline', category: 'study', steps: ['List points', 'Write a heading'],
    deadlineAt: '2026-11-29T10:00:00.000Z', stepDeadlines: [null, '2026-11-29T09:30:00.000Z'] })
  await restored.sendChat()
  assert.deepEqual(requests[1], { message: 'A follow-up draft', conversationId: conversation })
  assert.equal(restored.state.candidateQueue.length, 3)
  await restored.useChatCandidate(secondCandidateKey)
  assert.equal(restored.state.activeQueueId, secondCandidateKey)
})

test('reopening a missing path from the chat creates only that path card', async () => {
  const first = assistantFixture({ chat: async () => chatReply([pathTool(candidateKey, completionPaths)]) })
  await first.workspace.open()
  first.workspace.state.description = 'Plan two paths'
  await first.workspace.sendChat()
  first.workspace.dispose()
  const read = expandedPathQueueId(candidateKey, 1)

  const { workspace: w } = assistantFixture({}, first.storage)
  await w.open()
  assert.equal(w.state.candidateQueue.length, 0)
  await w.useChatCandidate(candidateKey, 1)
  assert.deepEqual(w.state.candidateQueue.map(item => [item.id, item.checked]), [[read, true]])
  assert.equal(w.state.activeQueueId, read)
  assert.equal(w.state.draft.title, 'Read the source')
  w.discardQueueItem(read)
  await w.useChatCandidate(candidateKey, 1)
  assert.deepEqual(w.state.candidateQueue.map(item => [item.status, item.checked]), [['pending', true]])
})

test('chat toggles restore discarded edits, retain unchecked edits and persist focus', async () => {
  const { workspace: w, storage } = assistantFixture({
    chat: async () => chatReply([pathTool(candidateKey, completionPaths), pendingTool(secondCandidateKey)])
  })
  await w.open()
  w.state.description = 'Compare approaches'
  await w.sendChat()
  w.toggleChatCandidate(candidateKey, 0)
  w.state.draft.title = 'My revised outline'
  w.toggleChatCandidate(candidateKey, 1)
  w.toggleChatCandidate(secondCandidateKey)
  w.discardQueueItem(expandedPathQueueId(candidateKey, 0))
  assert.equal(w.isChatCandidateSelected(candidateKey, 0), false)
  assert.equal(w.toggleChatCandidate(candidateKey, 0), true)
  assert.equal(w.state.draft.title, 'My revised outline')
  assert.deepEqual([w.state.candidateQueue[0].status, w.state.candidateQueue[0].checked], ['pending', true])
  assert.equal(w.toggleChatCandidate(secondCandidateKey), false)
  assert.equal(w.isChatCandidateSelected(secondCandidateKey), false)
  assert.equal(w.state.activeQueueId, expandedPathQueueId(candidateKey, 0))
  w.state.draft.title = ''
  await w.confirm()
  assert.equal(w.state.candidateQueue[0].status, 'error')
  assert.equal(w.toggleChatCandidate(candidateKey, 0), false)
  assert.equal(w.isChatCandidateSelected(candidateKey, 0), false)
  assert.equal(w.state.error, '')
  assert.equal(w.state.draft.title, '')
  const { workspace: restored } = assistantFixture({}, storage)
  await restored.open()
  assert.deepEqual(restored.state.candidateQueue.map(item => item.checked), [false, true, false])
  assert.equal(restored.isChatCandidateSelected(candidateKey, 1), true)
  assert.equal(restored.toggleChatCandidate(candidateKey, 1), false)
  assert.equal(restored.toggleChatCandidate(candidateKey, 0), true)
  assert.equal(restored.state.activeQueueId, expandedPathQueueId(candidateKey, 0))
  assert.equal(restored.state.draft.title, '')
  assert.equal(restored.state.candidateQueue[1].paths[0].draft.title, 'Read the source')
})

test('an unknown save outcome locks both adding and removing chat candidates, including after reload', async () => {
  const { workspace: w, storage } = assistantFixture({
    chat: async () => chatReply([pendingTool(), pendingTool(secondCandidateKey)]),
    createTask: async () => { throw new Error('response lost') }
  })
  await w.open()
  w.state.description = 'Plan two tasks'
  await w.sendChat()
  w.toggleChatCandidate(candidateKey)
  await w.confirm()
  const { workspace: restored } = assistantFixture({}, storage)
  await restored.open()
  for (const session of [w, restored]) {
    const pending = session.state.pending
    assert.ok(pending)
    assert.equal(session.toggleChatCandidate(candidateKey), false)
    assert.equal(session.toggleChatCandidate(secondCandidateKey), false)
    assert.equal(session.isChatCandidateSelected(candidateKey), true)
    assert.equal(session.isChatCandidateSelected(secondCandidateKey), false)
    assert.equal(session.state.activeQueueId, candidateKey)
    assert.equal(session.state.pending, pending)
  }
})

test('assistant restores legacy v1 queue items with their selected completion path', async () => {
  const paths = completionPaths.map(({ label, approach, ...path }) => ({ label: label.trim(), approach: approach.trim(),
    draft: { title: 'Agent task', category: 'study', ...path } }))
  const candidate = { title: 'Agent task', category: 'study', steps: ['Open paper', 'Write a question'] }
  const tool = { kind: 'candidate', name: '任务候选', summary: '等待确认', requestId: candidateKey, durable: true,
    candidate, paths: paths.map(({ label, approach, draft }) => ({ label, approach, ...draft })) }
  const storage = new Map([[assistantStorageKey, JSON.stringify({ version: 1, userId: '7', conversationId: conversation,
    description: '', messages: [{ role: 'assistant', text: '核对候选。', conversationId: conversation, tools: [tool], evidence: [] }],
    activeQueueId: candidateKey,
    candidateQueue: [{ id: candidateKey, requestId: candidateKey, source: 'agent', durable: true, checked: true,
      status: 'pending', selectedPathIndex: 1, paths }] })]])
  const { workspace: w } = assistantFixture({}, storage)

  await w.open()

  assert.equal(w.state.activeQueueId, candidateKey)
  const [item] = w.state.candidateQueue
  assert.equal(item.sourceRequestId, candidateKey)
  assert.equal(item.pathIndex, null)
  assert.equal(item.durable, true)
  assert.equal(item.checked, true)
  assert.equal(item.selectedPathIndex, 1)
  assert.deepEqual(item.paths, paths)
  assert.deepEqual(w.state.draft, paths[1].draft)
  w.selectQueuePath(candidateKey, 0)
  assert.deepEqual(w.state.draft, paths[0].draft)

  const legacySaved = JSON.parse(storage.get(assistantStorageKey))
  Object.assign(legacySaved.candidateQueue[0], { status: 'saved', savedTaskId: '70', checked: false, selectedPathIndex: 1 })
  legacySaved.messages[0].tools[0].savedTaskId = '70'
  storage.set(assistantStorageKey, JSON.stringify(legacySaved))
  const { workspace: restored } = assistantFixture({}, storage)
  await restored.open()
  assert.deepEqual(restored.state.messages[0].tools[0].paths.map(path => path.savedTaskId), [undefined, '70'])
})

test('path titles preserve distinct titles and labels and clamp combined Unicode titles', async () => {
  const baseTitle = '📝'.repeat(200)
  const existingLabel = '📝'
  const longTool = pathTool(candidateKey, [completionPaths[0], completionPaths[1], {
    ...completionPaths[0], label: existingLabel
  }])
  longTool.result.pendingAction.candidate.title = baseTitle
  const { workspace: w } = assistantFixture({ chat: async () => chatReply([longTool]) })
  await w.open()
  w.state.description = 'Plan three paths'
  await w.sendChat()
  for (const index of [0, 1, 2]) w.toggleChatCandidate(candidateKey, index)

  const [composed, distinct, alreadyLabeled] = w.state.candidateQueue.map(item => item.paths[0].draft.title)
  assert.equal(composed, `${'📝'.repeat(190)} · Outline`)
  assert.equal([...composed].length, 200)
  assert.equal(distinct, 'Read the source')
  assert.equal(alreadyLabeled, baseTitle)
})

test('invalid completion paths fall back to the validated primary candidate', async () => {
  const invalidPaths = [
    { ...completionPaths[0] },
    [],
    [...completionPaths, completionPaths[0], completionPaths[1]],
    [completionPaths[0], { ...completionPaths[1], label: 'outline' }],
    [null],
    [{ ...completionPaths[0], label: '😀'.repeat(41) }],
    [{ ...completionPaths[0], approach: '字'.repeat(201) }],
    [{ ...completionPaths[0], steps: ['Only one step'] }]
  ]
  for (const paths of invalidPaths) {
    const { workspace: w } = assistantFixture({ chat: async () => chatReply([pathTool(candidateKey, paths)]) })
    await w.open()
    w.state.description = 'Plan a task'
    await w.sendChat()
    assert.equal(w.state.messages[1].tools[0].paths, undefined)
    assert.equal(w.toggleChatCandidate(candidateKey), true)
    assert.deepEqual(w.state.candidateQueue[0].paths[0], {
      label: '', approach: '', draft: { title: 'Agent task', category: 'study', steps: ['Open paper', 'Write a question'] }
    })
  }
})

test('manual and suggested queue items can be edited, discarded and restored independently', async () => {
  const { workspace: w } = assistantFixture()
  await w.open()
  w.addManualQueueItem()
  const manual = w.state.activeQueueId
  w.state.draft.title = 'My manual task'
  w.state.description = 'Plan a meeting'
  await w.generate()
  const suggested = w.state.activeQueueId
  assert.notEqual(suggested, manual)
  assert.deepEqual(w.state.candidateQueue.map(item => item.source), ['manual', 'suggestion'])
  assert.equal(w.state.suggestion.reason, candidate.reason)
  w.discardQueueItem(suggested)
  assert.equal(w.state.candidateQueue[1].status, 'discarded')
  assert.equal(w.state.candidateQueue[1].checked, false)
  w.selectQueueItem(manual)
  assert.equal(w.state.draft.title, 'My manual task')
  w.restoreQueueItem(suggested)
  assert.equal(w.state.activeQueueId, suggested)
  assert.equal(w.state.draft.title, candidate.title)
  assert.equal(w.state.candidateQueue[1].checked, true)
})

test('new conversation and assistant session clearing preserve the separate task recovery records', async () => {
  const otherSession = 'focusbuddy:assistant-session:v1:8'
  const { workspace: w, storage } = assistantFixture({}, new Map([[pendingTaskStorageKey.replace(/7$/, '8'), 'unknown result']]))
  await w.open()
  w.addManualQueueItem()
  storage.set(otherSession, 'other user')
  storage.set(pendingChatStorage, key)
  assert.equal(w.resetConversation(), true)
  assert.equal(storage.has(assistantStorageKey), false)
  assert.equal(storage.has(pendingChatStorage), false)
  assert.equal(w.state.activeQueueId, null)
  assert.deepEqual(w.state.candidateQueue, [])
  w.persistAssistantSession()
  assert.equal(storage.has(assistantStorageKey), false)
  assert.equal(storage.has(otherSession), true)
  storage.set(assistantStorageKey, 'current user')
  clearAssistantSessions({
    get length() { return storage.size },
    key: index => [...storage.keys()][index],
    removeItem: key => storage.delete(key)
  })
  assert.deepEqual([...storage], [[pendingTaskStorageKey.replace(/7$/, '8'), 'unknown result']])
  const plain = { [assistantStorageKey]: 'draft', [pendingTaskStorageKey]: 'intent' }
  clearAssistantSessions(plain)
  assert.deepEqual(plain, { [pendingTaskStorageKey]: 'intent' })
  storage.set(assistantStorageKey, 'draft')
  clearAssistantSessions(storage)
  assert.equal(storage.has(assistantStorageKey), false)
})

test('assistant restoration isolates trusted users and ignores corrupt snapshots', async () => {
  const first = assistantFixture()
  await first.workspace.open()
  first.workspace.addManualQueueItem()
  first.workspace.state.draft.title = 'Private draft'
  first.workspace.dispose()
  const { workspace: other } = assistantFixture({ getMe: async () => ({ ...user, id: 8 }) }, first.storage)
  await other.open()
  assert.deepEqual(other.state.candidateQueue, [])
  assert.equal(other.state.draft.title, '')
  assert.equal(first.storage.has(assistantStorageKey), false)
  const malformed = [
    '{ broken JSON',
    JSON.stringify({ userId: '8', version: 1, conversationId: null, description: 'Wrong owner', messages: [], candidateQueue: [], activeQueueId: null }),
    JSON.stringify({ userId: '7', version: 1, conversationId: 'invalid', description: 'bad', messages: [], candidateQueue: [], activeQueueId: null })
  ]
  for (const raw of malformed) {
    first.storage.set(assistantStorageKey, raw)
    const { workspace: w } = assistantFixture({}, first.storage)
    await w.open()
    assert.equal(w.state.recoveryError, false)
    assert.equal(w.state.error, '')
    assert.equal(w.state.description, '')
    assert.equal(first.storage.has(assistantStorageKey), false)
  }
})

test('identity changes and 403/FORBIDDEN purge assistant history while preserving an unknown save intent', async () => {
  for (const subsequentIdentity of [
    async () => ({ ...user, id: 8 }),
    async () => { throw failed(403, 'CSRF') },
    async () => { throw Object.assign(new Error('denied'), { code: 'FORBIDDEN' }) }
  ]) {
    let getMe = async () => user
    const { workspace: w, storage } = assistantFixture({
      getMe: (...args) => getMe(...args),
      createTask: async () => { throw new Error('response lost') }
    })
    await w.open()
    w.addManualQueueItem()
    Object.assign(w.state.draft, { title: 'Private draft', steps: ['One', 'Two'] })
    await w.confirm()
    assert.equal(storage.has(assistantStorageKey), true)
    const pending = storage.get(pendingTaskStorageKey)
    assert.ok(pending)
    getMe = subsequentIdentity
    await w.confirm()
    assert.equal(w.state.user, null)
    assert.deepEqual(w.state.candidateQueue, [])
    assert.equal(storage.has(assistantStorageKey), false)
    assert.equal(storage.get(pendingTaskStorageKey), pending)
  }
})

test('single assistant save keeps the page active and focuses the next eligible task', async () => {
  const { workspace: w, saved, calls, storage } = assistantFixture({
    chat: async () => chatReply([pendingTool(), pendingTool(secondCandidateKey)])
  })
  await w.open()
  w.state.description = 'Plan two tasks'
  await w.sendChat()
  w.toggleChatCandidate(candidateKey)
  w.toggleChatCandidate(secondCandidateKey)
  w.selectQueueItem(candidateKey)
  w.state.draft.title = 'My first task'
  await w.confirm()
  assert.deepEqual(saved, ['70'])
  assert.equal(w.state.savedTask, null)
  assert.equal(w.state.savedCandidateTaskId, null)
  assert.equal(w.state.candidateQueue[0].status, 'saved')
  assert.equal(w.state.candidateQueue[0].checked, false)
  assert.equal(w.toggleChatCandidate(candidateKey), false)
  assert.equal(w.isChatCandidateSelected(candidateKey), true)
  assert.equal(w.state.messages[1].tools[0].savedTaskId, '70')
  assert.equal(w.state.activeQueueId, candidateKey)
  assert.equal(w.state.pending, null)
  assert.equal(storage.has(pendingTaskStorageKey), false)
  w.selectQueueItem(secondCandidateKey)
  await w.confirm()
  await w.confirm()
  assert.equal(calls.length, 2)
  const { workspace: reopened } = assistantFixture({}, storage)
  await reopened.open()
  assert.deepEqual(reopened.state.candidateQueue.map(item => item.savedTaskId), ['70', '70'])
  assert.equal(reopened.state.messages[1].tools[0].savedTaskId, '70')
  assert.equal(reopened.state.candidateQueue[0].paths[0].draft.title, 'My first task')
})

test('batch validation focuses the first invalid checked draft with zero HTTP calls', async () => {
  let identities = 0
  const { workspace: w, calls } = assistantFixture({ getMe: async () => { identities++; return user } })
  await w.open()
  w.addManualQueueItem()
  const valid = w.state.activeQueueId
  Object.assign(w.state.draft, { title: 'Ready', steps: ['One', 'Two'] })
  w.addManualQueueItem()
  const invalid = w.state.activeQueueId
  w.selectQueueItem(valid)
  await w.confirmSelected()
  assert.equal(identities, 1)
  assert.deepEqual(calls, [])
  assert.equal(w.state.activeQueueId, invalid)
  assert.equal(w.state.candidateQueue[1].status, 'error')
  assert.match(w.state.error, /请填写/)
  w.toggleQueueChecked(invalid)
  await w.confirmSelected()
  assert.equal(calls.length, 1)
  assert.equal(w.state.candidateQueue[0].status, 'saved')
})

test('batch waits for each response, stops after an unknown outcome and replays only unfinished tasks', async () => {
  const firstStarted = deferred()
  const releaseFirst = deferred()
  const savedInDatabase = new Map()
  const requests = []
  const api = { createTask: async (payload, requestKey) => {
    requests.push({ title: payload.title, payload: structuredClone(payload), requestKey })
    if (requests.length === 1) {
      firstStarted.resolve()
      await releaseFirst.promise
    }
    if (!savedInDatabase.has(requestKey)) savedInDatabase.set(requestKey, { ...task, id: 70 + savedInDatabase.size })
    if (requests.length === 2) throw new Error('response lost after commit')
    return savedInDatabase.get(requestKey)
  } }
  const { workspace: w, storage } = assistantFixture(api)
  await w.open()
  for (const title of ['First', 'Second', 'Third']) {
    w.addManualQueueItem()
    Object.assign(w.state.draft, { title, steps: ['Open notes', 'Write a line'] })
  }
  const batch = w.confirmSelected()
  await firstStarted.promise
  assert.deepEqual(w.state.batchSaveProgress, { current: 1, total: 3 })
  assert.deepEqual(requests.map(row => row.title), ['First'])
  await w.confirmSelected()
  assert.equal(requests.length, 1)
  releaseFirst.resolve()
  await batch
  assert.deepEqual(requests.map(row => row.title), ['First', 'Second'])
  assert.deepEqual(w.state.candidateQueue.map(item => item.status), ['saved', 'error', 'pending'])
  assert.equal(w.state.activeQueueId, w.state.candidateQueue[1].id)
  assert.match(w.state.notice, /1 \/ 3/)
  assert.equal(w.state.pending.key, requests[1].requestKey)
  assert.equal(w.state.batchSaveProgress, null)
  assert.equal(w.resetConversation(), false)
  w.dispose()

  const stale = JSON.parse(storage.get(assistantStorageKey))
  stale.activeQueueId = stale.candidateQueue[2].id
  stale.candidateQueue[1].paths[0].draft.title = 'Stale local edit'
  storage.set(assistantStorageKey, JSON.stringify(stale))
  const { workspace: reopened } = assistantFixture(api, storage)
  await reopened.open()
  assert.equal(reopened.state.activeQueueId, stale.candidateQueue[1].id)
  assert.equal(reopened.state.draft.title, 'Second')
  assert.equal(reopened.state.pending.key, requests[1].requestKey)
  await reopened.confirmSelected()
  assert.deepEqual(requests.map(row => row.title), ['First', 'Second', 'Second', 'Third'])
  assert.deepEqual(requests[2], requests[1])
  assert.equal(savedInDatabase.size, 3)
  assert.deepEqual(reopened.state.candidateQueue.map(item => item.savedTaskId), ['70', '71', '72'])
  assert.equal(storage.has(pendingTaskStorageKey), false)
})

test('an older pending-task record takes precedence over any unrelated focused draft', async () => {
  const first = assistantFixture()
  await first.workspace.open()
  first.workspace.addManualQueueItem()
  first.workspace.state.draft.title = 'Unrelated unfinished draft'
  first.workspace.dispose()
  const payload = { title: 'Original frozen intent', steps: ['One', 'Two'] }
  first.storage.set(pendingTaskStorageKey, JSON.stringify({ userId: '7', key, payload }))
  const { workspace: w, calls } = assistantFixture({}, first.storage)
  await w.open()
  assert.deepEqual(w.state.draft, payload)
  assert.equal(w.state.activeQueueId, key)
  assert.equal(w.state.candidateQueue.length, 2)
  assert.equal(Object.isFrozen(w.state.pending.payload.steps), true)
  await w.confirm()
  assert.deepEqual(calls, [['create', payload, key]])
  assert.equal(w.state.candidateQueue[0].status, 'pending')
  assert.equal(w.state.candidateQueue[1].savedTaskId, '70')
  assert.equal(w.state.activeQueueId, key)
  w.selectQueueItem(w.state.candidateQueue[0].id)
  assert.equal(w.state.draft.title, 'Unrelated unfinished draft')
})

test('assistant saves two checked paths with separate ordinary request keys even for durable chat jobs', async () => {
  const requests = []
  const thirdPath = { label: 'Rehearse', approach: 'Start with a rehearsal.', steps: ['Record a summary', 'Listen to the draft'] }
  const paths = [...completionPaths, thirdPath]
  const thirdKey = '35235885-162c-4cdd-9a1a-e5d3867f3593'
  const keys = [key, secondCandidateKey, thirdKey]
  const { workspace: w, storage } = assistantFixture({
    chat: async (_request, options) => chatReply([pathTool(candidateKey, paths)], {
      requestId: options.requestId, jobId: chatJobId, status: 'SUCCEEDED'
    }),
    createTask: async (payload, requestId, options) => {
      requests.push([structuredClone(payload), requestId, Object.hasOwn(options, 'candidate')])
      return { ...task, id: 70 + requests.length }
    }
  }, new Map(), { chatJobs: true, createRequestKey: () => keys.shift() })
  await w.open()
  w.state.description = 'Plan three durable paths'
  await w.sendChat()
  const [outline, read, rehearse] = paths.map((_, index) => expandedPathQueueId(candidateKey, index))
  for (const index of [0, 1, 2]) w.toggleChatCandidate(candidateKey, index)
  assert.deepEqual(w.state.candidateQueue.map(item => [item.id, item.requestId, item.durable, item.checked]),
    [outline, read, rehearse].map(id => [id, null, false, true]))
  w.toggleQueueChecked(read)
  w.state.draft.steps[1] = 'Listen and revise one point'
  await w.confirmSelected()

  assert.deepEqual(requests, [
    [{ title: 'Agent task · Outline', category: 'study', steps: ['List points', 'Write a heading'] }, secondCandidateKey, false],
    [{ title: 'Agent task · Rehearse', category: 'study', steps: ['Record a summary', 'Listen and revise one point'] }, thirdKey, false]
  ])
  assert.equal(w.state.messages[1].tools[0].savedTaskId, undefined)
  assert.deepEqual(w.state.messages[1].tools[0].paths.map(path => path.savedTaskId), ['71', undefined, '72'])
  assert.equal(storage.has(pendingTaskStorageKey), false)
  w.dispose()

  const { workspace: restored } = assistantFixture({}, storage, { chatJobs: true })
  await restored.open()
  assert.deepEqual(restored.state.candidateQueue.map(item => [item.id, item.status, item.savedTaskId, item.checked]), [
    [outline, 'saved', '71', false], [read, 'pending', null, false], [rehearse, 'saved', '72', false]
  ])
  assert.deepEqual(restored.state.messages[1].tools[0].paths.map(path => path.savedTaskId), ['71', undefined, '72'])
  assert.equal(restored.state.activeQueueId, rehearse)
  restored.selectQueueItem(read)
  assert.equal(restored.state.activeQueueId, read)
  assert.equal(restored.toggleChatCandidate(candidateKey, 0), false)
  assert.equal(restored.isChatCandidateSelected(candidateKey, 0), true)
})

test('single-path durable assistant candidates retain their confirmation request ID and saved link', async () => {
  const requests = []
  const { workspace: w } = assistantFixture({
    chat: async (_request, options) => chatReply([pathTool(candidateKey, completionPaths.slice(0, 1))], {
      requestId: options.requestId, jobId: chatJobId, status: 'SUCCEEDED'
    }),
    createTask: async (payload, requestId, options) => {
      requests.push([structuredClone(payload), requestId, options.candidate])
      return { ...confirmedToolResult, toolResult: {
        ...confirmedToolResult.toolResult, result: {
          code: 'SAVED', task: { id: 70 + requests.length, status: 'TODO', stepCount: 2 }
        }
      } }
    }
  }, new Map(), { chatJobs: true })
  await w.open()
  w.state.description = 'Plan one durable path'
  await w.sendChat()
  assert.equal(w.toggleChatCandidate(candidateKey), true)
  assert.deepEqual(w.state.candidateQueue.map(item => [item.id, item.requestId, item.durable, item.checked]),
    [[candidateKey, candidateKey, true, true]])
  await w.confirmSelected()
  assert.deepEqual(requests, [
    [{ title: 'Agent task', category: 'study', steps: ['List points', 'Write a heading'] }, candidateKey, true]
  ])
  assert.equal(w.state.messages[1].tools[0].savedTaskId, '71')
})

test('only a fresh workspace navigation marker can be claimed, once', () => {
  const stale = workspaceAutoSendState()
  const fresh = workspaceAutoSendState()
  assert.equal(claimWorkspaceAutoSend(null), false)
  assert.equal(claimWorkspaceAutoSend({ autoSend: true }), false)
  assert.equal(claimWorkspaceAutoSend(stale), false)
  assert.equal(claimWorkspaceAutoSend(fresh), true)
  assert.equal(claimWorkspaceAutoSend(fresh), false)
})

test('workspace entry sends once via the normal stream and preserves restored chat and unsaved drafts', async () => {
  const first = assistantFixture({ chat: async () => chatReply([pendingTool()]) })
  await first.workspace.open()
  first.workspace.state.description = 'Old task'
  await first.workspace.sendChat()
  first.workspace.toggleChatCandidate(candidateKey)
  first.workspace.state.draft.title = 'Unsaved edit'
  first.workspace.dispose()
  const requests = []
  const { workspace: w } = assistantFixture({ chatStream: async request => {
    requests.push(request)
    return chatReply([pathTool(secondCandidateKey, completionPaths)])
  } }, first.storage, { streamChat: true })
  await w.open()

  assert.equal(await w.consumeWorkspaceDescription('  New workspace task  ', { autoSend: true }), true)
  assert.deepEqual(requests, [{ message: 'New workspace task', conversationId: conversation }])
  assert.deepEqual(w.state.messages.filter(entry => entry.role === 'user').map(entry => entry.text), ['Old task', 'New workspace task'])
  assert.deepEqual(w.state.candidateQueue.map(item => item.id), [candidateKey])
  assert.equal(w.state.activeQueueId, candidateKey)
  assert.equal(w.isChatCandidateSelected(secondCandidateKey, 0), false)
  assert.equal(w.state.candidateQueue[0].paths[0].draft.title, 'Unsaved edit')
  assert.equal(w.state.description, '')
})

test('workspace entry prefills without a marker, while offline, or while an earlier operation is unresolved', async t => {
  const cases = [
    { name: 'prefill only', autoSend: false },
    { name: 'offline', offline: true, notice: /网络已断开.*手动发送/ },
    { name: 'save pending', pending: true, notice: /上次保存.*先处理保存/ },
    { name: 'chat recovery', chatJobs: true, notice: /上次对话仍在恢复中.*查询或重试/ }
  ]
  for (const { name, autoSend = true, offline, pending, chatJobs, notice } of cases) {
    await t.test(name, async () => {
      const storage = new Map()
      if (pending) storage.set(pendingTaskStorageKey, JSON.stringify({ userId: '7', key,
        payload: { title: 'Earlier save', steps: ['One', 'Two'] } }))
      if (chatJobs) storage.set(pendingChatStorage, key)
      const calls = []
      const { workspace: w } = assistantFixture({
        chat: async () => { calls.push('chat'); return chatReply() },
        chatStream: async () => { calls.push('stream'); return chatReply() },
        getChatJob: async () => ({ requestId: key, jobId: chatJobId, status: 'RUNNING' })
      }, storage, { chatJobs, streamChat: true, initiallyOnline: !offline })
      await w.open()

      assert.equal(await w.consumeWorkspaceDescription('Draft from workspace', { autoSend }), false)
      assert.equal(w.state.description, 'Draft from workspace')
      assert.equal(JSON.parse(storage.get(assistantStorageKey)).description, 'Draft from workspace')
      assert.deepEqual(calls, [])
      if (notice) assert.match(w.state.notice, notice)
      else assert.equal(w.state.notice, '')
    })
  }
})


test('thinking stream groups rounds and tools, supports manual control and restores its snapshot', async () => {
  const entered = deferred()
  const done = deferred()
  const first = assistantFixture({ chatStream: async (_, { onEvent }) => { entered.resolve(onEvent); return done.promise } }, new Map(), { streamChat: true })
  const w = first.workspace
  await w.open()
  w.state.description = 'Thinking'
  const pending = w.sendChat()
  const emit = await entered.promise
  emit({ type: 'reasoning', data: { round: 1, text: '第一' } })
  emit({ type: 'reasoning', data: { round: 1, text: '步' } })
  emit({ type: 'tool', data: { toolName: 'create_micro_task', phase: 'running' } })
  emit({ type: 'tool', data: { toolName: 'create_micro_task', phase: 'finished' } })
  emit({ type: 'reasoning', data: { round: 2, text: '第二步' } })
  assert.deepEqual(w.state.chatPreview.thinkingSteps.map(step => step.label || step.name), ['分析需求', '任务候选', '整理回复'])
  assert.equal(w.state.chatPreview.thinkingSteps[0].text, '第一步')
  assert.equal(w.state.chatPreview.thinkingSteps[1].phase, 'finished')
  emit({ type: 'delta', data: { text: '答' } })
  assert.equal(w.state.chatPreview.thinkingOpen, false)
  w.togglePreviewThinking()
  emit({ type: 'delta', data: { text: '复' } })
  assert.equal(w.state.chatPreview.thinkingOpen, true)
  done.resolve(chatReply())
  await pending
  const thinking = JSON.parse(JSON.stringify(w.state.messages[1].thinking))
  assert.deepEqual(thinking.map(step => step.label || step.name), ['分析需求', '任务候选', '整理回复'])
  w.dispose()
  const restored = assistantFixture({}, first.storage)
  await restored.workspace.open()
  assert.deepEqual(restored.workspace.state.messages[1].thinking, thinking)
  restored.workspace.dispose()
})

test('thinking truncates preview and persistence and rejects invalid events', async () => {
  const entered = deferred(); const done = deferred()
  const { workspace: w } = fixture({ chatStream: async (_, { onEvent }) => { entered.resolve(onEvent); return done.promise } }, new Map(), { streamChat: true })
  await w.open(); w.state.description = 'long'
  const pending = w.sendChat(); const emit = await entered.promise
  emit({ type: 'reasoning', data: { round: 1, text: 'x'.repeat(25000) } })
  assert.equal(w.state.chatPreview.thinkingSteps[0].text.length, 24000)
  done.resolve(chatReply()); await pending
  assert.equal(w.state.messages[1].thinking[0].text, 'x'.repeat(12000) + '…')
  for (const data of [{ round: 0, text: 'x' }, { round: 1, text: null }, {}]) {
    const f = fixture({ chatStream: async (_, { onEvent }) => { onEvent({ type: 'reasoning', data }); return chatReply() } }, new Map(), { streamChat: true })
    await f.workspace.open(); f.workspace.state.description = 'bad'; await f.workspace.sendChat()
    assert.equal(f.workspace.state.messages[0].status, 'failed')
    assert.equal(f.workspace.state.messages.length, 1)
  }
})

test('restores an older assistant snapshot without thinking', async () => {
  const first = assistantFixture({ chatStream: async () => chatReply() }, new Map(), { streamChat: true })
  await first.workspace.open(); first.workspace.state.description = 'old'; await first.workspace.sendChat()
  first.workspace.dispose()
  const next = assistantFixture({}, first.storage)
  await next.workspace.open()
  assert.equal(next.workspace.state.messages[1].thinking, undefined)
  next.workspace.dispose()
})

test('workspace conflict preserves both drafts through reload and sends only the selected one', async () => {
  const { workspace: first, storage } = assistantFixture()
  await first.open()
  first.state.description = 'A'
  assert.equal(await first.consumeWorkspaceDescription('B', { autoSend: true }), false)
  first.dispose()
  const calls = []
  const { workspace: w } = assistantFixture({ chat: async r => { calls.push(r.message); return chatReply() } }, storage)
  await w.open()
  assert.equal(w.state.description, 'A')
  assert.deepEqual(calls, [])
  await w.useInboxMessage(0, true)
  assert.deepEqual(calls, ['B'])
  assert.equal(w.state.inbox[0].message, 'A')
})

test('more than twenty editable drafts survive reload and quota failures are visible', async () => {
  const { workspace: w, storage } = assistantFixture()
  await w.open()
  for (let n = 0; n < 21; n++) {
    w.addManualQueueItem()
    w.state.draft.title = 'Draft ' + n
  }
  w.persistAssistantSession()
  const restored = assistantFixture({}, storage).workspace
  await restored.open()
  assert.equal(restored.state.candidateQueue.length, 21)
  assert.equal(restored.state.candidateQueue[0].paths[0].draft.title, 'Draft 0')
  storage.set = () => { throw new Error('quota') }
  restored.persistAssistantSession()
  assert.match(restored.state.storageWarning, /无法保存/)
})

test('copy keeps editable content and deadlines without ids, status or request metadata', () => {
  const deadlineAt = '2026-01-01T08:00:00.000Z'
  const source = { ...task, category: '阅读', deadlineAt, status: 'COMPLETED', requestId: key,
    steps: [{ ...task.steps[0], deadlineAt, status: 'COMPLETED' }, task.steps[1]] }
  const draft = copyTaskDraft(source)
  assert.deepEqual(draft, { title: task.title, category: '阅读', deadlineAt, steps: candidate.steps, stepDeadlines: [deadlineAt, null] })
  draft.steps[0] = 'changed'
  assert.equal(source.steps[0].description, 'Open notes')
  assert.throws(() => copyTaskDraft({ ...source, steps: source.steps.slice(1) }))
  assert.throws(() => copyTaskDraft({ ...source, title: '字'.repeat(201) }))
})

test('an editor opened earlier cannot overwrite a later unknown submission', async () => {
  const { workspace, storage, calls } = fixture()
  await workspace.open()
  workspace.state.draft = copyTaskDraft(task)
  storage.set('focusbuddy:pending-task:v1:7', 'unresolved')
  await workspace.confirm()
  assert.equal(storage.get('focusbuddy:pending-task:v1:7'), 'unresolved')
  assert.equal(calls.some(call => call[0] === 'create'), false)
  assert.ok(workspace.state.error)
})

test('candidate replacement unchecks replaced target while preserving its manual edits and unrelated candidates', async () => {
  const keys = [
    '35235885-162c-4cdd-9a1a-e5d3867f3590',
    '35235885-162c-4cdd-9a1a-e5d3867f3591',
    '35235885-162c-4cdd-9a1a-e5d3867f3592'
  ]
  let count = 0
  const { workspace: w } = fixture({
    suggest: async desc => {
      count++
      return {
        title: `Plan ${count}`,
        steps: [`Step ${count}A`, `Step ${count}B`],
        suggestedFirstStep: `Step ${count}A`,
        suggestedTimeboxSeconds: 120,
        reason: desc,
        evidenceRecordIds: []
      }
    }
  }, new Map(), { assistantSession: true, createRequestKey: () => keys.shift() })

  await w.open()
  w.state.description = 'Task one'
  await w.generate()
  const first = w.state.candidateQueue[0]
  w.state.draft.title = 'Manually edited plan 1'
  first.checked = true

  // Unrelated second task arrives without replaceTarget -> no decision prompt
  w.state.description = 'Independent task'
  await w.generate()
  const unrelated = w.state.candidateQueue[1]
  unrelated.checked = true
  assert.equal(w.state.candidateDecision, null)

  // Now explicitly replace first item
  w.selectQueueItem(first.id)
  w.setReplaceTarget(first.id)
  w.state.description = 'Refined task one'
  await w.generate()
  const incoming = w.state.candidateQueue[2]
  assert.equal(w.state.candidateDecision?.targetId, first.id)
  assert.equal(w.state.candidateDecision?.incomingId, incoming.id)

  w.applyReplaceCandidate(incoming.id, first.id)
  assert.equal(first.checked, false)
  assert.equal(first.paths[0].draft.title, 'Manually edited plan 1')
  assert.equal(unrelated.checked, true)
  assert.equal(incoming.checked, true)
  assert.equal(w.state.activeQueueId, incoming.id)
  assert.equal(w.state.candidateDecision, null)
  w.dispose()
})

test('keepBothCandidates keeps both options and confirm returns verified task details while clearing pending', async () => {
  const keys = [
    '35235885-162c-4cdd-9a1a-e5d3867f3590',
    '35235885-162c-4cdd-9a1a-e5d3867f3591',
    '35235885-162c-4cdd-9a1a-e5d3867f3592'
  ]
  const { workspace: w, calls } = fixture({}, new Map(), { assistantSession: true, createRequestKey: () => keys.shift() })
  await w.open()
  w.state.description = 'First'
  await w.generate()
  const first = w.state.candidateQueue[0]
  first.checked = true
  w.setReplaceTarget(first.id)
  w.state.description = 'Second'
  await w.generate()
  assert.ok(w.state.candidateDecision)
  w.keepBothCandidates()
  assert.equal(w.state.candidateDecision, null)
  assert.equal(first.checked, true)

  const confirmed = await w.confirm()
  assert.equal(confirmed?.savedId, String(task.id))
  assert.equal(confirmed?.task?.id, task.id)
  assert.equal(Array.isArray(confirmed?.task?.steps), true)
  assert.equal(w.state.pending, null)
  assert.equal(calls.filter(c => c[0] === 'create').length, 1)
  w.dispose()
})
