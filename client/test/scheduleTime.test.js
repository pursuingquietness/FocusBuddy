import test from 'node:test'
import assert from 'node:assert/strict'
import { scheduleDiff, scheduleInstant, scheduleLocalTime } from '../src/constants/scheduleTime.js'

test('schedule dates use the saved time zone and preserve the next day across midnight', () => {
  assert.equal(scheduleInstant('2035-01-02T00:30', 'Asia/Shanghai'), '2035-01-01T16:30:00.000Z')
  assert.equal(scheduleLocalTime('2035-01-01T16:30:00Z', 'Asia/Shanghai'), '2035-01-02T00:30:00')
})

test('a wall time skipped or repeated by DST requires a different input time', () => {
  assert.throws(() => scheduleInstant('2026-03-08T02:30', 'America/New_York'), /时区切换/)
  assert.throws(() => scheduleInstant('2026-11-01T01:30', 'America/New_York'), /时区切换/)
  assert.equal(scheduleInstant('2026-11-01T03:30', 'America/New_York'), '2026-11-01T08:30:00.000Z')
})

test('the diff reports moved blocks and ignores alternative ISO formats for unchanged times', () => {
  const block = { ref: { taskId: 1, stepId: 2 }, startsAt: '2035-01-01T09:00:00Z', endsAt: '2035-01-01T09:10:00Z' }
  assert.deepEqual(scheduleDiff([block], [{ ...block, startsAt: '2035-01-01T09:00:00.000Z' }]), { removed: [], added: [] })
  const moved = { ...block, endsAt: '2035-01-01T09:15:00Z' }
  assert.deepEqual(scheduleDiff([block], [moved]), { removed: [block], added: [moved] })
})
