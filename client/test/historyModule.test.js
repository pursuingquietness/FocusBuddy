import { test } from 'node:test'
import assert from 'node:assert/strict'
import * as view from '../src/constants/focusbuddy.js'
import * as apiModule from '../src/api/focusbuddy.js'
const { createFocusBuddyApi, readCurrentUser } = apiModule
process.env.TZ = 'Asia/Shanghai'
const user = { id: 7, identityMode: 'LOCAL_DEVELOPMENT' }
const event = (extra = {}) => ({ event_id: '9223372036854775807', event_time: '2026-11-03T07:00:00Z', event_type: 'USER_REPORTED_NOT_STARTED', task_id: '70', task_title: '真实任务', category: 'study', current_task_status: 'TODO', session_id: null, payload: { schema_version: 1, reported_started: false, source: 'USER' }, ...extra })
const stats = (extra = {}) => ({ from: '2026-11-02T16:00:00Z', to: '2026-11-03T16:00:00Z', tasks: { completed_count: 1 }, sessions: { expired_count: 2, user_ended_count: 3 }, self_reports: { started_count: 4, not_started_count: 5 }, ...extra })

test('history API uses only actual GET endpoints, original event IDs and from/to query parameters', async () => {
  const calls = []
  const api = createFocusBuddyApi({ get: async (...args) => { calls.push(args); return { data: {} } } })
  const signal = new AbortController().signal
  await api.getEvent('9223372036854775807', { signal })
  await api.getStatistics({ from: '2026-11-02T16:00:00.000Z', to: '2026-11-03T16:00:00.000Z', limit: 99, userId: 8 }, { signal })
  assert.deepEqual(calls, [['/focusbuddy/events/9223372036854775807', { signal }], ['/focusbuddy/stats/overview', { signal, params: { from: '2026-11-02T16:00:00.000Z', to: '2026-11-03T16:00:00.000Z' } }]])
})

test('date inputs become local midnights expressed as an explicit UTC half-open window', () => {
  assert.deepEqual(view.historyTimeWindow('2026-11-03', '2026-11-03'), { from: '2026-11-02T16:00:00.000Z', to: '2026-11-03T16:00:00.000Z' })
  assert.deepEqual(view.historyTimeWindow('2024-01-01', '2024-12-31'), { from: '2023-12-31T16:00:00.000Z', to: '2024-12-31T16:00:00.000Z' })
})

test('invalid dates, reversed endpoints and more than 366 actual days never reach statistics reads', () => {
  for (const pair of [['2026-02-30', '2026-03-02'], ['', '2026-11-04'], ['2026-11-04', '2026-11-03'], ['2024-01-01', '2025-01-01'], ['9999-12-31', '9999-12-31']]) assert.throws(() => view.historyTimeWindow(...pair))
})

test('statistics preserve the five independent server counts and confirm the returned time window', () => {
  assert.deepEqual(view.statisticsView(stats(), view.historyTimeWindow('2026-11-03', '2026-11-03')), { from: '2026-11-02T16:00:00Z', to: '2026-11-03T16:00:00Z', completed: 1, expired: 2, userEnded: 3, started: 4, notStarted: 5 })
  assert.equal(view.statisticsView(stats({ tasks: { completed_count: 0 } }), view.historyTimeWindow('2026-11-03', '2026-11-03')).completed, 0)
  for (const bad of [stats({ from: '2026-01-01T00:00:00Z' }), stats({ tasks: { completed_count: -1 } }), stats({ self_reports: { started_count: '4', not_started_count: 0 } }), stats({ sessions: null })]) assert.throws(() => view.statisticsView(bad, view.historyTimeWindow('2026-11-03', '2026-11-03')))
})

test('event projection preserves exact decimal IDs, false self-report and drops private/unknown payload', () => {
  const data = event({ payload: { schema_version: 1, reported_started: false, source: 'USER', private_token: 'PRIVATE' } })
  const result = view.eventView(data, '9223372036854775807')
  assert.equal(result.id, '9223372036854775807')
  assert.equal(result.taskId, '70')
  assert.ok(result.facts.some(row => row.value === '未启动'))
  assert.doesNotMatch(JSON.stringify(result), /PRIVATE|private_token/)
  assert.match(result.label, /自述/)
})

test('schedule selection requires the exact visible not-started feedback and a pending task', () => {
  const id = '9223372036854775807'
  assert.equal(view.scheduleFeedbackSource(event(), id).title, '真实任务')
  assert.equal(view.scheduleFeedbackSource(event({ current_task_status: 'IN_PROGRESS' }), id).id, id)
  for (const status of ['COMPLETED', 'CANCELLED']) {
    assert.throws(() => view.scheduleFeedbackSource(event({ current_task_status: status }), id), { code: 'FEEDBACK_TASK_INACTIVE' })
  }
  const started = event({ event_type: 'USER_REPORTED_STARTED', payload: { schema_version: 1, reported_started: true, source: 'USER' } })
  assert.throws(() => view.scheduleFeedbackSource(started, id), { code: 'NOT_STARTED_FEEDBACK_REQUIRED' })
  assert.throws(() => view.scheduleFeedbackSource(event({ event_id: '8' }), id), { code: 'INVALID_HISTORY_DATA' })
})

test('schedule generation posts one exact feedback ID and retains version, basis and ordinary request behavior', async () => {
  const calls = []
  const api = createFocusBuddyApi({ post: async (...args) => { calls.push(args); return { data: {} } } })
  const change = { action: 'GENERATE', version: 2, basis: 'current', zone: 'UTC' }
  const signal = new AbortController().signal
  await api.changeSchedule('2035-02-01', change, { signal })
  await api.changeSchedule('2035-02-01', { ...change, feedbackEventId: '9223372036854775807' }, { signal })
  await assert.rejects(() => api.changeSchedule('2035-02-01', { ...change, feedbackEventId: '8.5' }), /INVALID_FEEDBACK_EVENT_ID/)
  assert.deepEqual(calls, [
    ['/focusbuddy/schedule/2035-02-01', change, { signal, timeout: 35000 }],
    ['/focusbuddy/schedule/2035-02-01', '{"action":"GENERATE","version":2,"basis":"current","zone":"UTC","feedbackEventId":9223372036854775807}',
      { signal, timeout: 35000, headers: { 'Content-Type': 'application/json' } }]
  ])
})

test('mismatched IDs, malformed facts and unknown events cannot be displayed as valid evidence', () => {
  for (const data of [event({ event_id: '8' }), event({ event_type: 'UNKNOWN' }), event({ event_time: 'not a date' }), event({ task_id: '0' }), event({ payload: { schema_version: 1, reported_started: true, source: 'USER' } }), event({ payload: { schema_version: 2 } })]) assert.throws(() => view.eventView(data, '9223372036854775807'))
})

test('ended timer distinguishes expiry from manual end and allows an absent current deadline', () => {
  const result = view.eventView(event({ event_type: 'SESSION_ENDED', session_id: '9', payload: { schema_version: 1, remaining_seconds: 25, end_reason: 'USER_ENDED', scheduled_due_at: null, processed_at: '2026-11-03T07:00:00Z' } }), '9223372036854775807')
  assert.ok(result.facts.some(row => row.value === '0 分 25 秒'))
  assert.ok(result.facts.some(row => row.value === '用户手动结束'))
  assert.ok(result.facts.some(row => row.value === '无当前截止时间'))
  assert.throws(() => view.eventView(event({ event_type: 'SESSION_ENDED', session_id: '9', payload: { schema_version: 1, remaining_seconds: 1, end_reason: 'EXPIRED', scheduled_due_at: null, processed_at: '2026-11-03T07:00:00Z' } }), '9223372036854775807'))
})

test('feedback retains server order and false values, rejects foreign task rows and unsafe numeric IDs', () => {
  const row = { id: 21, taskId: 70, sessionId: null, reportedStarted: false, createdAt: '2026-11-03T07:00:00Z' }
  const result = view.feedbackView({ items: [row] }, '70')
  assert.equal(result[0].id, '21')
  assert.equal(result[0].reportedStarted, false)
  for (const bad of [{ ...row, taskId: 71 }, { ...row, reportedStarted: 'false' }, { ...row, id: 9007199254740992 }]) assert.throws(() => view.feedbackView({ items: [bad] }, '70'))
  assert.deepEqual(view.feedbackView({ items: [] }, '70'), [])
})

test('invisible and storage failures have separate sanitized messages', () => {
  assert.match(view.historyError({ response: { status: 404, data: { message: 'PRIVATE' } } }, 'event'), /不可见/)
  assert.match(view.historyError({ response: { status: 503 } }, 'event'), /稍后|重试/)
  assert.doesNotMatch(view.historyError(new Error('PRIVATE'), 'event'), /PRIVATE/)
})

test('read scope checks the current owner before and after reading and cannot transfer old data', async () => {
  let calls = 0
  const api = { getMe: async () => ++calls === 1 ? user : { ...user, id: 8 } }
  await assert.rejects(() => readCurrentUser(api, async () => ({ title: 'old owner data' }), '7'), error => error.code === 'IDENTITY_CHANGED')
  let read = false
  await assert.rejects(() => readCurrentUser({ getMe: async () => ({ ...user, id: 8 }) }, async () => { read = true }, '7'), error => error.code === 'IDENTITY_CHANGED')
  assert.equal(read, false)
  assert.deepEqual(await readCurrentUser({ getMe: async () => user }, async () => 0, '7'), { user, data: 0 })
})

test('invalid time display and invalid event IDs never invent a timestamp or reference', () => {
  assert.equal(view.formatHistoryTime(null), '—')
  assert.equal(view.formatHistoryTime('bad'), '—')
  for (const id of ['0', '01', '-1', '9223372036854775808', ['21']]) assert.equal(view.isBusinessId(id), false)
  assert.equal(view.isBusinessId('9223372036854775807'), true)
})

test('inclusive local dates cross month, year and daylight saving boundaries', () => {
  const zone = process.env.TZ
  try {
    process.env.TZ = 'America/New_York'
    for (const [date, hours] of [['2026-03-08', 23], ['2026-11-01', 25]]) {
      const { from, to } = view.historyTimeWindow(date, date)
      assert.equal((Date.parse(to) - Date.parse(from)) / 3600000, hours)
    }
    assert.equal(view.historyTimeWindow('2026-12-31', '2027-01-01').to, '2027-01-02T05:00:00.000Z')
  } finally { process.env.TZ = zone }
})
