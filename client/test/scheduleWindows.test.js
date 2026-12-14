import test from 'node:test'
import assert from 'node:assert/strict'
import { suggestWindow, makeTemplate, checkWindows, blockFocus, previewTemplate } from '../src/constants/scheduleWindows.js'

const date = '2026-12-31'
const zone = 'Asia/Shanghai'
const now = Date.parse('2026-12-31T02:15:01Z')
test('rounds in schedule zone and keeps later end, including cross-year slots', () => {
  assert.equal(suggestWindow(date, zone, [], 'next', now).starts, date + 'T10:30:00')
  const row = suggestWindow(date, zone, [{ endsAt: date + 'T15:10:00Z' }], 'next', now)
  assert.equal(row.ends, '2027-01-01T01:10:00')
  assert.throws(() => suggestWindow(date, zone, [], 'next', Date.parse(date + 'T15:50:00Z')), /次日/)
  assert.equal(suggestWindow(date, zone, [], 'afternoon', now).ends, date + 'T17:00:00')
})
test('template is date independent, overlapping, excess and DST overlong slots fail', () => {
  const slot = { startsAt: date + 'T15:00:00Z', endsAt: date + 'T17:00:00Z' }
  assert.equal(previewTemplate(makeTemplate([slot], date, zone), '2027-02-28')[0].ends, '2027-03-01T01:00:00')
  assert.throws(() => checkWindows([slot, slot], date, zone), /重叠/)
  assert.throws(() => checkWindows(Array(13).fill(slot), date, zone), /12/)
  assert.throws(() => checkWindows([{ startsAt: '2026-11-01T04:00Z', endsAt: '2026-11-02T05:00Z' }], '2026-11-01', 'America/New_York'), /24/)
})
test('only actionable references yield an explicit target, retaining long duration for the warning', () => {
  const ref = { taskId: 1, stepId: 2 }
  const block = { ref, startsAt: date + 'T10:00Z', endsAt: date + 'T13:00Z' }
  assert.equal(blockFocus({ ...block, ref: null }, []), null)
  assert.equal(blockFocus(block, [{ ref, eligible: false }]), null)
  assert.deepEqual(blockFocus(block, [{ ref, eligible: true }]).query, { taskId: '1', stepId: '2', minutes: '180' })
})
