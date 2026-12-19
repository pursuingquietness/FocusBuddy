import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { h } from 'vue'
import { renderToString } from 'vue/server-renderer'
import {
  computePresetWindow, mergeWindowSources, togglePresetSource, previewCustomOverlap,
  addCustomSource, editMergedSegment, removeMergedSegment, findDisplacedBlocks,
  loadWindowSources, saveWindowSources, windowFingerprint, totalWindowMinutes,
  computeRemainingAvailableMinutes, findPrimaryFocusBlock
} from '../src/constants/scheduleWindows.js'
import { createScheduleSaveQueue } from '../src/composables/scheduleSaveQueue.js'
import { createScheduleJobs } from '../src/composables/scheduleJobs.js'
import { scheduleBlockKey } from '../src/constants/scheduleTime.js'

registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return {
    format: 'module',
    source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content,
    shortCircuit: true
  }
} })

const ScheduleIssues = (await import('../src/components/focusbuddy/ScheduleIssues.vue')).default

test('日程提示默认收起，摘要按任务和冲突分别计数，保留时段设置入口', async () => {
  const view = {
    tasks: [],
    unplanned: [1, 2].map(stepId => ({ ref: { taskId: 1, stepId }, reason: 'NO_WINDOW' })),
    conflicts: [{ ref: null, reason: 'OVERLAP' }]
  }
  const html = await renderToString(h(ScheduleIssues, { view }))
  assert.match(html, /^<details\b(?![^>]*\bopen\b)[^>]*>/)
  const summary = html.split('</summary>')[0]
  assert.match(summary, /未安排 1 个任务/)
  assert.match(summary, /时间冲突 1 项/)
  assert.match(html, /设置可用时段/)
})

const date = '2035-06-15'
const zone = 'Asia/Shanghai'
const utc = shanghai => new Date(shanghai + '+08:00').toISOString()

function memoryStorage() {
  const map = new Map()
  return {
    getItem: k => map.has(k) ? map.get(k) : null,
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: k => map.delete(k)
  }
}

test('Section 3.1 multi-select presets: order independence, example table, overlap merge, adjacent boundary, and undo/storage', () => {
  const now1220 = Date.parse(utc('2035-06-15T12:20:00'))
  const nextPreset = computePresetWindow(date, zone, 'next', now1220)
  const afternoon = computePresetWindow(date, zone, 'afternoon', now1220)
  const evening = computePresetWindow(date, zone, 'evening', now1220)
  assert.equal(nextPreset.startsAt, utc('2035-06-15T12:30:00'))
  assert.equal(nextPreset.endsAt, utc('2035-06-15T14:30:00'))

  // Order independence: evening + afternoon === afternoon + evening (5h)
  const ea = togglePresetSource(togglePresetSource([], evening, date, zone).sources, afternoon, date, zone)
  const ae = togglePresetSource(togglePresetSource([], afternoon, date, zone).sources, evening, date, zone)
  assert.deepEqual(ea.windows, ae.windows)
  assert.equal(totalWindowMinutes(ea.windows), 300)

  // Add next (12:30-14:30) -> merges with 14:00-17:00 into 12:30-17:00 + 19:00-21:00 = 6h30m (390m)
  const step3 = togglePresetSource(ea.sources, nextPreset, date, zone)
  assert.equal(step3.windows.length, 2)
  assert.equal(step3.windows[0].startsAt, utc('2035-06-15T12:30:00'))
  assert.equal(step3.windows[0].endsAt, utc('2035-06-15T17:00:00'))
  assert.equal(totalWindowMinutes(step3.windows), 390)

  // Uncheck afternoon -> 12:30-14:30 + 19:00-21:00 = 4h (240m)
  const step4 = togglePresetSource(step3.sources, afternoon, date, zone)
  assert.equal(step4.windows.length, 2)
  assert.equal(step4.windows[0].endsAt, utc('2035-06-15T14:30:00'))
  assert.equal(totalWindowMinutes(step4.windows), 240)

  // Uncheck evening -> 12:30-14:30 = 2h (120m)
  const step5 = togglePresetSource(step4.sources, evening, date, zone)
  assert.equal(step5.windows.length, 1)
  assert.equal(totalWindowMinutes(step5.windows), 120)

  // Remove last segment -> 0m
  const step6 = removeMergedSegment(step5.sources, step5.segments[0], date, zone)
  assert.equal(step6.windows.length, 0)
  assert.equal(totalWindowMinutes(step6.windows), 0)

  // Adjacent non-overlapping intervals preserve boundary
  const adj = mergeWindowSources([
    { id: 'c1', kind: 'custom', startsAt: utc('2035-06-15T12:00:00'), endsAt: utc('2035-06-15T14:00:00') },
    { id: 'c2', kind: 'custom', startsAt: utc('2035-06-15T14:00:00'), endsAt: utc('2035-06-15T16:00:00') }
  ], date, zone)
  assert.equal(adj.windows.length, 2)

  // Partially elapsed & fully past presets
  const partialAft = computePresetWindow(date, zone, 'afternoon', Date.parse(utc('2035-06-15T15:10:00')))
  assert.equal(partialAft.disabled, false)
  assert.equal(partialAft.partial, true)
  assert.equal(partialAft.startsAt, utc('2035-06-15T15:15:00'))
  const pastAft = computePresetWindow(date, zone, 'afternoon', Date.parse(utc('2035-06-15T17:05:00')))
  assert.equal(pastAft.disabled, true)

  // Custom overlap preview & edit clears replaced presets
  const preview = previewCustomOverlap(step3.sources, { startsAt: utc('2035-06-15T16:30:00'), endsAt: utc('2035-06-15T19:30:00') }, date, zone)
  assert.equal(preview.overlaps.length, 2)
  assert.equal(preview.merged.windows.length, 1)
  const edited = editMergedSegment(step3.sources, step3.segments[0], { startsAt: utc('2035-06-15T13:00:00'), endsAt: utc('2035-06-15T16:00:00') }, date, zone)
  assert.ok(!edited.sources.some(s => s.preset === 'next' || s.preset === 'afternoon'))

  // SessionStorage fingerprint restore & mismatch fallback to custom
  const store = memoryStorage()
  saveWindowSources(store, 42, date, zone, step3.sources, step3.windows)
  const restored = loadWindowSources(store, 42, date, zone, step3.windows)
  assert.equal(restored.filter(s => s.kind === 'preset').length, 3)
  const mismatched = loadWindowSources(store, 42, date, zone, [{ startsAt: utc('2035-06-15T12:30:00'), endsAt: utc('2035-06-15T17:00:00') }])
  assert.equal(mismatched.every(s => s.kind === 'custom'), true)
  assert.equal(loadWindowSources(store, 99, date, zone, step3.windows).every(s => s.kind === 'custom'), true)

  // Displaced block detection ignores carryovers
  const blockIn = { ref: { taskId: 1, stepId: null }, startsAt: utc('2035-06-15T19:00:00'), endsAt: utc('2035-06-15T20:00:00') }
  const carryOut = { ref: { taskId: 2, stepId: null }, startsAt: utc('2035-06-15T08:00:00'), endsAt: utc('2035-06-15T09:00:00') }
  assert.equal(findDisplacedBlocks(step4.windows, [blockIn], [carryOut]).length, 0)
  assert.equal(findDisplacedBlocks(step5.windows, [blockIn], [carryOut]).length, 1)
})

test('Remaining available minutes & primary focus block respect occupancy, active session, and date', () => {
  const win = [{ startsAt: utc('2035-06-15T14:00:00'), endsAt: utc('2035-06-15T16:00:00') }]
  const locked = { ref: { taskId: 1, stepId: null }, startsAt: utc('2035-06-15T14:00:00'), endsAt: utc('2035-06-15T14:30:00'), manual: false }
  const carry = { ref: { taskId: 2, stepId: null }, startsAt: utc('2035-06-15T14:15:00'), endsAt: utc('2035-06-15T15:00:00'), manual: false }
  const key = scheduleBlockKey(locked)
  const rem = computeRemainingAvailableMinutes(win, [locked], new Set([key]), [carry], Date.parse(utc('2035-06-15T13:00:00')))
  assert.equal(rem, 60) // 14:00-16:00 (120m) minus union(14:00-14:30, 14:15-15:00) = 60m

  const items = [
    { ref: { taskId: 1, stepId: null }, eligible: true },
    { ref: { taskId: 3, stepId: null }, eligible: false }
  ]
  const pastBlock = { ref: { taskId: 1, stepId: null }, startsAt: utc('2035-06-15T09:00:00'), endsAt: utc('2035-06-15T09:30:00') }
  const brk = { ref: null, startsAt: utc('2035-06-15T14:00:00'), endsAt: utc('2035-06-15T14:10:00') }
  const nextTask = { ref: { taskId: 1, stepId: null }, startsAt: utc('2035-06-15T14:30:00'), endsAt: utc('2035-06-15T15:00:00') }
  const now1300 = Date.parse(utc('2035-06-15T13:00:00'))
  assert.equal(findPrimaryFocusBlock([pastBlock, brk, nextTask], [], items, now1300, date, zone, false), scheduleBlockKey(nextTask))
  assert.equal(findPrimaryFocusBlock([pastBlock, brk, nextTask], [], items, now1300, date, zone, true), null)
  assert.equal(findPrimaryFocusBlock([nextTask], [], items, Date.parse(utc('2035-06-16T10:00:00')), date, zone, false), null)
})

test('scheduleSaveQueue serializes WINDOWS before EDIT, protects against stale responses, and pauses on 409/network loss', async () => {
  const calls = []
  const committed = []
  const conflicts = []
  let resolveFirstWin
  let winCount = 0
  let failEdit = false

  const queue = createScheduleSaveQueue({
    saveWindows: async w => {
      winCount++
      calls.push(['WINDOWS', winCount, w.length])
      if (winCount === 1) await new Promise(r => { resolveFirstWin = r })
      return { version: winCount + 1, windows: w }
    },
    saveEdit: async b => {
      calls.push(['EDIT', b.length])
      if (failEdit) throw Object.assign(new Error('409'), { response: { status: 409 } })
      return { version: 99, draft: { source: 'MANUAL', blocks: b } }
    },
    revalidateBlocks: () => true,
    onCommitted: info => committed.push(info),
    onConflict: c => conflicts.push(c),
    onError: e => { throw e.error }
  })

  queue.enqueueWindows([{ startsAt: 'a', endsAt: 'b' }])
  queue.enqueueEdit([{ startsAt: 'a', endsAt: 'b' }])
  // Second windows update arrives while first is in flight
  queue.enqueueWindows([{ startsAt: 'a', endsAt: 'b' }, { startsAt: 'c', endsAt: 'd' }])
  await Promise.resolve()
  resolveFirstWin()
  await queue.flush()

  // First WINDOWS committed with isLatest=false (newer edit/windows pending); second WINDOWS ran BEFORE EDIT!
  assert.deepEqual(calls.map(c => c[0]), ['WINDOWS', 'WINDOWS', 'EDIT'])
  assert.equal(committed[0].isLatest, false)
  assert.equal(committed[2].isLatest, true)
  assert.equal(queue.getState().saveState, 'saved')

  // 409 pauses queue and passes pending payload for diff recovery
  failEdit = true
  queue.enqueueEdit([{ startsAt: 'x', endsAt: 'y' }])
  await queue.flush()
  assert.equal(queue.getState().saveState, 'uncertain')
  assert.equal(conflicts.length, 1)
  assert.equal(conflicts[0].status, 409)
  assert.equal(conflicts[0].pending.blocks.length, 1)
})

test('scheduleJobs preserves selectedTaskIds and blocks silent overwrite of pending job', async () => {
  let resolveSubmit
  const jobs = createScheduleJobs({
    submitScheduleGeneration: () => new Promise(r => { resolveSubmit = r })
  }, { requestKey: () => 'req-1' })

  const first = jobs.run(date, { action: 'GENERATE', ai: true, selectedTaskIds: [10, 20], version: 1, basis: 'b1', zone }, { signal: new AbortController().signal })
  await Promise.resolve()
  assert.equal(jobs.pending(date), true)
  await assert.rejects(
    jobs.run(date, { action: 'GENERATE', ai: true, selectedTaskIds: [30], version: 1, basis: 'b1', zone }, { signal: new AbortController().signal }),
    err => err.code === 'SCHEDULE_JOB_PENDING'
  )
  resolveSubmit({ status: 200, data: { date, version: 2 } })
  assert.deepEqual(await first, { version: 2 })
})
