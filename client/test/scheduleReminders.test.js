import test from 'node:test'
import assert from 'node:assert/strict'
import { createScheduleReminders } from '../src/composables/scheduleReminders.js'

const reminder = { id: 1, version: 0, taskId: 2, stepId: 3, taskTitle: 'Draft', stepTitle: 'Outline',
  startsAt: '2035-01-01T12:00:00Z', dueAt: '2035-01-01T12:00:00Z', zone: 'UTC' }
const snapshot = (due = null) => ({ due, leadMinutes: 0, serverNow: '2035-01-01T12:00:00Z', snoozeOptions: [5, 10, 15] })
const deferred = () => {
  let resolve
  const promise = new Promise(done => { resolve = done })
  return { promise, resolve }
}

test('leaving the foreground or going offline hides stale data and reconnect reads the server', async () => {
  const slow = deferred()
  let checks = 0
  const feed = createScheduleReminders({ getScheduleReminders: async () => ++checks === 1 ? slow.promise : snapshot() })
  const first = feed.setAvailable(true)
  feed.setAvailable(false)
  slow.resolve(snapshot(reminder))
  await first
  assert.equal(feed.state.due, null)
  await feed.setAvailable(true)
  assert.equal(checks, 2)
  assert.equal(feed.state.due, null)
  feed.dispose()
})

test('duplicate clicks send one versioned action and notify other tabs only after success', async () => {
  const saving = deferred()
  const sent = []
  let signals = 0
  const feed = createScheduleReminders({
    getScheduleReminders: async () => snapshot(reminder),
    changeScheduleReminder: async (...args) => { sent.push(args); return saving.promise }
  }, () => signals++)
  await feed.setAvailable(true)
  const first = feed.act('SNOOZE', 5)
  assert.equal(await feed.act('SKIP'), false)
  assert.equal(sent.length, 1)
  assert.equal(sent[0][0], 1)
  assert.deepEqual(sent[0][1], { action: 'SNOOZE', version: 0, minutes: 5 })
  assert.equal(signals, 0)
  saving.resolve(snapshot())
  assert.equal(await first, true)
  assert.equal(signals, 1)
  assert.equal(feed.state.due, null)
})

test('an unknown or stale write result checks current state without automatically repeating the action', async () => {
  let writes = 0
  let checks = 0
  const feed = createScheduleReminders({
    getScheduleReminders: async () => snapshot(++checks === 1 ? reminder : null),
    changeScheduleReminder: async () => { writes++; throw { response: { status: 409 } } }
  })
  await feed.setAvailable(true)
  assert.equal(await feed.act('OPEN'), false)
  assert.equal(writes, 1)
  assert.equal(checks, 2)
  assert.equal(feed.state.due, null)
})
