import { test } from 'node:test'
import assert from 'node:assert/strict'
import { canApplyScheduleView, createScheduleJobs } from '../src/composables/scheduleJobs.js'

const date = '2035-05-01'
const input = { action: 'GENERATE', ai: true, zone: 'UTC', version: 2, basis: 'fixture' }
const failed = (status, code) => Object.assign(new Error(code), { response: { status, data: { code } } })

test('unknown failures retry the exact schedule snapshot, and deliberate regeneration starts with a new key', async () => {
  const requests = []
  let sequence = 0
  const jobs = createScheduleJobs({
    submitScheduleGeneration: async (day, change, id) => {
      requests.push([day, change, id])
      if (requests.length === 1) throw failed(503, 'STORAGE_UNAVAILABLE')
      return { status: 200, data: { date: day, version: change.version + 1 } }
    }
  }, { requestKey: () => String(++sequence) })
  const { signal } = new AbortController()
  await assert.rejects(jobs.run(date, input, { signal }), /STORAGE_UNAVAILABLE/)
  assert.equal(jobs.pending(date), true)
  assert.deepEqual(await jobs.run(date, { ...input, version: 99 }, { retry: true, signal }), { version: 3 })
  await jobs.run(date, { ...input, version: 3, forceNew: true }, { signal })
  assert.deepEqual(requests, [[date, input, '1'], [date, input, '1'], [date, { ...input, version: 3, forceNew: true }, '2']])
})

test('a known 410 clears retry state and refresh applies only the current day and version', async () => {
  const jobs = createScheduleJobs({
    submitScheduleGeneration: async () => { throw failed(410, 'RESULT_UNAVAILABLE') }
  })
  await assert.rejects(jobs.run(date, input, { signal: new AbortController().signal }), /RESULT_UNAVAILABLE/)
  assert.equal(jobs.pending(date), false)
  assert.equal(canApplyScheduleView({ date, version: 3, draft: null }, date, 3, 3), true)
  assert.equal(canApplyScheduleView({ date, version: 3 }, date, 4, 3), false)
  assert.equal(canApplyScheduleView({ date: '2035-05-02', version: 5 }, date, 3, 3), false)
  assert.equal(canApplyScheduleView({ date, version: 2 }, date, 2, 3), false)
})

test('polling is bounded and cancellation leaves no in-flight timer', async () => {
  const running = { requestId: 'x', jobId: 'job', status: 'RUNNING' }
  let polls = 0
  const api = {
    submitScheduleGeneration: async () => ({ status: 202, data: running }),
    getScheduleGeneration: async () => { polls++; return running }
  }
  const bounded = createScheduleJobs(api, { requestKey: () => 'x', pollLimit: 2, pollInterval: 0 })
  assert.equal(await bounded.run(date, input, { signal: new AbortController().signal }), null)
  assert.equal(polls, 2)
  const aborted = createScheduleJobs(api, { requestKey: () => 'x', pollInterval: 60000 })
  const controller = new AbortController()
  const pending = aborted.run(date, input, { signal: controller.signal })
  await Promise.resolve()
  controller.abort()
  await assert.rejects(pending, { name: 'AbortError' })
  assert.equal(polls, 2)
})
