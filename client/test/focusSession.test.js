import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createFocusSession } from '../src/composables/focusSession.js'

const user = { id: 7, displayName: 'Local test', identityMode: 'LOCAL_DEVELOPMENT' }
const serverTime = '2026-11-03T08:00:00Z'
const running = (id = 2) => ({ id, taskId: 70, stepId: null, status: 'RUNNING', durationSeconds: 60,
  remainingSeconds: 60, serverTime, dueAt: '2026-11-03T08:01:00Z', endReason: null })
const failure = status => ({ response: { status, data: { code: status === 404 ? 'NOT_FOUND' : 'CONFLICT' } } })
function fixture(overrides = {}, storage = new Map()) {
  let session = null
  let clock = 0
  let keys = 0
  const calls = []
  const feedback = []
  const api = {
    getMe: async () => user,
    getTask: async id => ({ id: Number(id), title: 'Focus task', status: 'TODO', steps: [{ id: 71, description: 'Open notes', status: 'TODO' }] }),
    getActiveSession: async () => { if (!session || !['RUNNING', 'PAUSED'].includes(session.status)) throw failure(404); return { ...session } },
    getSession: async () => ({ ...session }),
    startSession: async (id, body, key) => { calls.push(['start', id, structuredClone(body), key]); session = { ...running(2 + keys), taskId: id, stepId: body.stepId ?? null }; return { ...session } },
    changeSession: async (id, action) => {
      calls.push([action, id])
      session = { ...session, status: { pause: 'PAUSED', resume: 'RUNNING', end: 'ENDED', cancel: 'CANCELLED' }[action],
        remainingSeconds: 55, dueAt: action === 'resume' ? '2026-11-03T08:00:55Z' : null,
        endReason: action === 'end' ? 'USER_ENDED' : action === 'cancel' ? 'USER_CANCELLED' : null }
      return { ...session }
    },
    reportFeedback: async (id, body) => { calls.push(['feedback', id, body]); const row = { id: feedback.length + 1, taskId: id, ...body }; feedback.unshift(row); return row },
    listFeedback: async () => ({ items: [...feedback] }), ...overrides
  }
  const persistence = { getItem: k => storage.get(k) ?? null, setItem: (k, v) => storage.set(k, v), removeItem: k => storage.delete(k) }
  const make = () => createFocusSession(api, { storage: persistence, now: () => clock,
    createRequestKey: () => `00000000-0000-4000-8000-${String(++keys).padStart(12, '0')}` })
  return { engine: make(), make, calls, api, feedback, storage, persistence,
    setSession: value => { session = value }, advance: value => { clock += value } }
}

test('restores authoritative active state and derives time from server timestamps and elapsed monotonic time', async () => {
  const f = fixture(); f.setSession(running())
  await f.engine.refresh()
  assert.equal(f.engine.state.remainingSeconds, 60)
  f.advance(10200); f.engine.tick()
  assert.equal(f.engine.state.remainingSeconds, 50)
  assert.equal(f.calls.length, 0)
})

test('pause freezes the server snapshot; resume and end are explicit requests with no automatic feedback', async () => {
  const f = fixture(); f.setSession(running()); await f.engine.refresh()
  await f.engine.act('pause'); f.advance(30000); f.engine.tick()
  assert.equal(f.engine.state.remainingSeconds, 55)
  await f.engine.act('resume'); await f.engine.act('end')
  assert.deepEqual(f.calls.map(c => c[0]), ['pause', 'resume', 'end'])
  assert.equal(f.engine.state.session.status, 'ENDED')
  assert.equal(f.engine.state.feedback, null)
})

test('a quiet read after synchronization keeps controls available, including after a temporary network failure', async () => {
  const f = fixture()
  f.setSession(running())
  await f.engine.refresh()
  let rejectRead
  f.api.getActiveSession = () => new Promise((_, reject) => { rejectRead = reject })
  const reading = f.engine.refresh({ quiet: true })
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(f.engine.state.busy, '')
  assert.equal(f.engine.state.synchronized, true)
  rejectRead(new Error('connection lost'))
  await reading
  assert.equal(f.engine.state.busy, '')
  assert.equal(f.engine.state.synchronized, true)
  assert.equal(f.engine.state.error, '')
  assert.equal(f.engine.state.session.status, 'RUNNING')
})

test('pause takes priority over a quiet read and ignores its late running snapshot', async () => {
  const f = fixture()
  f.setSession(running())
  await f.engine.refresh()
  const readActive = f.api.getActiveSession
  let resolveRead, backgroundSignal
  f.api.getActiveSession = ({ signal }) => {
    if (backgroundSignal) return readActive()
    backgroundSignal = signal
    return new Promise(resolve => { resolveRead = resolve })
  }
  const reading = f.engine.refresh({ quiet: true })
  await new Promise(resolve => setImmediate(resolve))
  await f.engine.act('pause')
  assert.equal(backgroundSignal.aborted, true)
  assert.deepEqual(f.calls, [['pause', 2]])
  assert.equal(f.engine.state.session.status, 'PAUSED')
  resolveRead(running())
  await reading
  assert.equal(f.engine.state.session.status, 'PAUSED')
  assert.equal(f.engine.state.remainingSeconds, 55)
  assert.equal(f.engine.state.synchronized, true)
})

test('start sends only duration and optional step ID; a new confirmed intent receives a new key', async () => {
  const f = fixture(); await f.engine.refresh()
  await f.engine.start({ taskId: 70, durationSeconds: 60, stepId: 71 })
  assert.deepEqual(f.calls[0][2], { durationSeconds: 60, stepId: 71 })
  await f.engine.act('cancel'); f.engine.prepareNext()
  await f.engine.start({ taskId: 70, durationSeconds: 60 })
  const starts = f.calls.filter(c => c[0] === 'start')
  assert.notEqual(starts[0][3], starts[1][3])
  assert.deepEqual(starts[1][2], { durationSeconds: 60 })
})

test('lost start response survives reload and manual retry retains the original key and content', async () => {
  const f = fixture(); const send = f.api.startSession
  let lost = true
  f.api.startSession = async (...args) => { const result = await send(...args); if (lost) { lost = false; throw new Error('lost response') }; return result }
  await f.engine.refresh(); await f.engine.start({ taskId: 70, durationSeconds: 60 })
  const restored = f.make(); await restored.refresh()
  assert.equal(f.calls.length, 1)
  assert.ok(restored.state.pendingStart)
  await restored.start({ taskId: 99, durationSeconds: 120 })
  assert.deepEqual(f.calls[0], f.calls[1])
  assert.equal(restored.state.pendingStart, null)
})

test('duplicate start clicks send one request while the first is in flight', async () => {
  let resolve
  const f = fixture({ startSession: async () => { f.calls.push(['start']); return new Promise(done => { resolve = done }) } })
  await f.engine.refresh()
  const first = f.engine.start({ taskId: 70, durationSeconds: 60 })
  await new Promise(done => setImmediate(done))
  await f.engine.start({ taskId: 70, durationSeconds: 60 })
  assert.equal(f.calls.length, 1)
  resolve(running()); await first
})

test('invalid duration and missing storage cannot send a start request', async () => {
  const f = fixture(); await f.engine.refresh()
  for (const seconds of [0, 59, 7201, 60.5]) await f.engine.start({ taskId: 70, durationSeconds: seconds })
  assert.equal(f.calls.length, 0)
  f.persistence.setItem = () => { throw new Error('blocked') }
  await f.engine.start({ taskId: 70, durationSeconds: 60 })
  assert.equal(f.calls.length, 0)
})

test('new-start 409 restores the existing active session without a retry or false success', async () => {
  const f = fixture(); await f.engine.refresh()
  f.api.startSession = async () => { f.calls.push(['start']); f.setSession(running(99)); throw failure(409) }
  await f.engine.start({ taskId: 70, durationSeconds: 60 })
  assert.equal(f.engine.state.session.id, 99)
  assert.match(f.engine.state.error, /活跃|专注/)
  assert.equal(f.engine.state.pendingStart, null)
  assert.equal(f.calls.length, 1)
})

test('display reaching zero never changes server status or calls a write endpoint', async () => {
  const f = fixture(); f.setSession(running()); await f.engine.refresh()
  f.advance(61000); f.engine.tick()
  assert.equal(f.engine.state.remainingSeconds, 0)
  assert.equal(f.engine.state.session.status, 'RUNNING')
  assert.equal(f.engine.state.atDeadline, true)
  assert.equal(f.calls.length, 0)
  f.setSession({ ...running(), status: 'ENDED', endReason: 'EXPIRED', remainingSeconds: 0, dueAt: null })
  await f.engine.refresh()
  assert.equal(f.engine.state.session.endReason, 'EXPIRED')
})

test('refresh reads last terminal session by ID and restores its explicit false feedback', async () => {
  const f = fixture(); await f.engine.refresh(); await f.engine.start({ taskId: 70, durationSeconds: 60 })
  await f.engine.act('end'); await f.engine.submitFeedback(false)
  const restored = f.make(); await restored.refresh()
  assert.equal(restored.state.session.status, 'ENDED')
  assert.equal(restored.state.feedback.reportedStarted, false)
  assert.equal(f.calls.filter(c => c[0] === 'feedback').length, 1)
})

test('feedback is never inferred and requires a boolean after end or cancellation', async () => {
  const f = fixture(); f.setSession(running()); await f.engine.refresh()
  await f.engine.submitFeedback(true)
  assert.equal(f.calls.length, 0)
  await f.engine.act('cancel'); await f.engine.submitFeedback('false')
  assert.equal(f.calls.length, 1)
  await f.engine.submitFeedback(false); await f.engine.submitFeedback(false)
  assert.equal(f.calls.filter(c => c[0] === 'feedback').length, 1)
  assert.equal(f.calls.at(-1)[2].reportedStarted, false)
})

test('lost feedback response is reconciled by reading records, never by automatic reposting', async () => {
  const f = fixture(); const send = f.api.reportFeedback
  f.api.reportFeedback = async (...args) => { await send(...args); throw new Error('lost acknowledgement') }
  await f.engine.refresh(); await f.engine.start({ taskId: 70, durationSeconds: 60 }); await f.engine.act('end')
  await f.engine.submitFeedback(true)
  const restored = f.make(); await restored.refresh(); await restored.submitFeedback(true)
  assert.equal(restored.state.feedback.reportedStarted, true)
  assert.equal(f.calls.filter(c => c[0] === 'feedback').length, 1)
})

test('offline actions are blocked and reconnection reads the server before enabling controls', async () => {
  const f = fixture(); f.setSession(running()); await f.engine.refresh()
  f.engine.setOnline(false); await f.engine.act('pause')
  assert.equal(f.calls.length, 0)
  f.setSession({ ...running(), status: 'PAUSED', dueAt: null, remainingSeconds: 20 })
  f.engine.setOnline(true)
  assert.equal(f.engine.state.synchronized, false)
  await f.engine.refresh()
  assert.equal(f.engine.state.session.status, 'PAUSED')
  assert.equal(f.engine.state.remainingSeconds, 20)
  assert.equal(f.engine.state.synchronized, true)
})

test('identity changes discard previous session context and block writes', async () => {
  const f = fixture(); f.setSession(running()); await f.engine.refresh()
  f.api.getMe = async () => ({ ...user, id: 8 })
  await f.engine.act('pause')
  assert.equal(f.calls.length, 0)
  assert.equal(f.engine.state.session, null)
  assert.match(f.engine.state.error, /身份/)
})

test('disposal prevents late reads from restoring state', async () => {
  let resolve
  const f = fixture({ getActiveSession: async () => new Promise(done => { resolve = done }) })
  const pending = f.engine.refresh(); await new Promise(done => setImmediate(done))
  f.engine.dispose(); resolve(running()); await pending
  assert.equal(f.engine.state.session, null)
})


test('corrupt request records remain blocked across repeated reads instead of being silently replaced', async () => {
  const f = fixture()
  f.storage.set('focusbuddy:focus:v1:7', 'broken JSON')
  await f.engine.refresh(); await f.engine.refresh()
  await f.engine.start({ taskId: 70, durationSeconds: 60 })
  assert.equal(f.calls.length, 0)
  assert.equal(f.engine.state.recoveryError, true)
})


test('malformed server duration is rejected before a running timer can be shown', async () => {
  const f = fixture({ getActiveSession: async () => ({ ...running(), durationSeconds: undefined }) })
  await f.engine.refresh()
  assert.equal(f.engine.state.session, null)
  assert.match(f.engine.state.error, /无法识别/)
})

test('an unconfirmed feedback attempt remains locked after refresh when no server record is found', async () => {
  const f = fixture({ reportFeedback: async () => { f.calls.push(['feedback']); throw new Error('unknown result') } })
  await f.engine.refresh(); await f.engine.start({ taskId: 70, durationSeconds: 60 }); await f.engine.act('end')
  await f.engine.submitFeedback(false)
  const restored = f.make(); await restored.refresh(); await restored.submitFeedback(false)
  assert.ok(restored.state.pendingFeedback)
  assert.equal(restored.state.feedback, null)
  assert.equal(f.calls.filter(c => c[0] === 'feedback').length, 1)
})

test('an unknown start and a legacy feedback do not block another active session or its feedback', async () => {
  const record = { userId: '7', pendingStart: { taskId: 80, body: { durationSeconds: 60 },
    key: '00000000-0000-4000-8000-000000000001' },
    pendingFeedback: { sessionId: 1, taskId: 80, reportedStarted: false } }
  const f = fixture({ listFeedback: async id => {
    if (id === 80) throw new Error('offline')
    return { items: [] }
  } }, new Map([['focusbuddy:focus:v1:7', JSON.stringify(record)]]))
  f.setSession(running())
  await f.engine.refresh()
  await f.engine.act('pause')
  await f.engine.act('resume')
  await f.engine.act('end')
  await f.engine.checkFeedback(1)
  assert.equal(f.engine.state.synchronized, true)
  await f.engine.checkFeedback(1, true)
  await f.engine.submitFeedback(false)
  assert.deepEqual(f.calls.map(call => call[0]), ['pause', 'resume', 'end', 'feedback'])
  assert.equal(f.engine.state.feedback.sessionId, 2)
  assert.deepEqual(f.engine.state.feedbackQueue, [record.pendingFeedback])
  assert.deepEqual(f.engine.state.pendingStart, record.pendingStart)
})

test('unknown keyed feedback survives reload and only explicit retry reuses its exact request', async () => {
  const attempts = []
  let supported = true
  const f = fixture({
    listFeedback: async () => ({ items: [], supportsRequestKeys: supported }),
    getFeedbackRequest: async () => { throw failure(404) },
    reportFeedback: async (id, body, { requestId }) => {
      attempts.push({ id, body, requestId })
      if (attempts.length === 1) throw failure(503)
      return { id: 12, taskId: id, ...body }
    }
  })
  f.setSession(running())
  await f.engine.refresh()
  await f.engine.act('end')
  await f.engine.submitFeedback(false)
  const w = f.make()
  await w.refresh()
  assert.ok(w.state.pendingFeedback.key)
  supported = false
  await w.checkFeedback(2, true)
  assert.equal(w.state.retrySession, null)
  supported = true
  await w.checkFeedback(2)
  assert.equal(attempts.length, 1)
  assert.equal(w.state.retrySession, 2)
  await Promise.all([w.checkFeedback(2, true), w.checkFeedback(2, true)])
  assert.equal(attempts.length, 2)
  assert.deepEqual(attempts[0], attempts[1])
  assert.equal(w.state.feedback.id, 12)
  assert.equal(w.state.feedbackQueue.length, 0)
})

test('exact lookup recovers a lost response without relying on the recent page', async () => {
  const key = '00000000-0000-4000-8000-000000000003'
  const entry = { sessionId: 2, taskId: 70, reportedStarted: false, key }
  const f = fixture({ getFeedbackRequest: async (id, requested) => {
    assert.equal(requested, key)
    return { id: 42, taskId: id, sessionId: 2, reportedStarted: false }
  } }, new Map([['focusbuddy:focus:v1:7', JSON.stringify({ userId: '7', lastSessionId: 2, feedbackQueue: [entry] })]]))
  f.setSession({ ...running(), status: 'ENDED' })
  await f.engine.refresh()
  assert.equal(f.engine.state.feedback.id, 42)
  assert.equal(f.engine.state.feedbackQueue.length, 0)
  assert.deepEqual(f.calls, [])
})

test('a mounted timer never restores another account even after repeated refreshes', async () => {
  const f = fixture()
  const focus = createFocusSession(f.api, { storage: f.persistence, accountId: 7 })
  f.setSession(running())
  await focus.refresh()
  assert.equal(focus.state.session.id, 2)
  f.api.getMe = async () => ({ ...user, id: 8 })
  await focus.refresh({ quiet: true })
  await focus.refresh()
  assert.equal(focus.state.accountChanged, true)
  assert.equal(focus.state.session, null)
  assert.equal(focus.state.task, null)
  assert.equal(focus.state.user, null)
  assert.equal(f.storage.has('focusbuddy:focus:v1:8'), false)
})

test('failed request lookup leaves terminal feedback pending but allows preparing the next session', async () => {
  const entry = { sessionId: 2, taskId: 70, reportedStarted: false, key: '00000000-0000-4000-8000-000000000003' }
  const f = fixture({ getFeedbackRequest: async () => { throw failure(503) } },
    new Map([['focusbuddy:focus:v1:7', JSON.stringify({ userId: '7', lastSessionId: 2, feedbackQueue: [entry] })]]))
  f.setSession({ ...running(), status: 'ENDED' })
  await f.engine.refresh()
  assert.equal(f.engine.state.synchronized, true)
  assert.deepEqual(f.engine.state.pendingFeedback, entry)
  f.engine.prepareNext()
  assert.equal(f.engine.state.session, null)
  assert.deepEqual(f.engine.state.feedbackQueue, [entry])
  assert.deepEqual(f.calls, [])
})

test('a forbidden identity check clears previous session details before a write', async () => {
  const f = fixture()
  f.setSession(running())
  await f.engine.refresh()
  f.api.getMe = async () => { throw failure(403) }
  await f.engine.act('pause')
  assert.equal(f.engine.state.session, null)
  assert.equal(f.engine.state.task, null)
  assert.deepEqual(f.calls, [])
})
