import { test } from 'node:test'
import assert from 'node:assert/strict'
import { canApplyScheduleView, createScheduleJobs, scheduleFallbackMessage } from '../src/composables/scheduleJobs.js'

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

test('429 USER_RATE_LIMITED (direct or polled) clears pending state and uses a fresh key next time', async () => {
  const keys = []
  let sequence = 0
  const api = {
    submitScheduleGeneration: async (day, change, id) => {
      keys.push(id)
      if (keys.length === 1) throw failed(429, 'USER_RATE_LIMITED')
      if (keys.length === 2) return { status: 202, data: { requestId: id, jobId: 'job-2', status: 'PENDING' } }
      return { status: 200, data: { date: day, version: change.version + 1 } }
    },
    getScheduleGeneration: async id => ({ requestId: id, jobId: 'job-2', status: 'REJECTED', errorCode: 'USER_RATE_LIMITED' })
  }
  const jobs = createScheduleJobs(api, { requestKey: () => `req-${++sequence}`, pollInterval: 0 })
  const { signal } = new AbortController()
  await assert.rejects(jobs.run(date, input, { signal }), err => err.response?.status === 429 && err.response?.data?.code === 'USER_RATE_LIMITED')
  assert.equal(jobs.pending(date), false)
  await assert.rejects(jobs.run(date, input, { signal }), err => err.response?.status === 429 && err.response?.data?.code === 'USER_RATE_LIMITED')
  assert.equal(jobs.pending(date), false)
  assert.deepEqual(await jobs.run(date, input, { signal }), { version: 3 })
  assert.deepEqual(keys, ['req-1', 'req-2', 'req-3'])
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

for (const [code, status] of [
  ['GLOBAL_RATE_LIMITED', 429], ['GLOBAL_LIMITER_UNAVAILABLE', 503], ['GLOBAL_PERMIT_EXPIRED', 503]
]) {
  test(`${code} clears the schedule UUID for both direct and polled failures`, async () => {
    const ids = []
    let sequence = 0
    const jobs = createScheduleJobs({
      submitScheduleGeneration: async (_, __, id) => {
        ids.push(id)
        if (ids.length === 1) throw failed(status, code)
        if (ids.length === 2) return { status: 202, data: { requestId: id, jobId: 'job', status: 'RUNNING' } }
        return { status: 200, data: { requestId: id, jobId: 'job', status: 'SUCCEEDED',
          result: { date, version: 3, fallbackReason: code } } }
      },
      getScheduleGeneration: async id => ({ requestId: id, jobId: 'job', status: 'FAILED', errorCode: code })
    }, { requestKey: () => String(++sequence), pollInterval: 0 })
    const { signal } = new AbortController()
    await assert.rejects(jobs.run(date, input, { signal }), { message: code })
    assert.equal(jobs.pending(date), false)
    assert.equal(await jobs.run(date, input, { signal, retry: true }), null)
    await assert.rejects(jobs.run(date, input, { signal }), error =>
      error.response.status === status && error.response.data.code === code && !!error.response.data.message)
    assert.equal(jobs.pending(date), false)
    const result = await jobs.run(date, input, { signal })
    assert.equal(result.version, 3)
    assert.ok(result.fallback)
    assert.deepEqual(ids, ['1', '2', '3'])
  })
}

test('scheduleFallbackMessage covers disabled, request failure, validation, unknown and empty reasons', () => {
  assert.equal(scheduleFallbackMessage(null), undefined)
  assert.equal(scheduleFallbackMessage(''), undefined)
  assert.match(scheduleFallbackMessage('AI_DISABLED'), /未启用/)
  assert.match(scheduleFallbackMessage('API_KEY_MISSING'), /未启用/)
  assert.match(scheduleFallbackMessage('MODEL_BUSY'), /繁忙/)
  assert.match(scheduleFallbackMessage('MODEL_TIMEOUT'), /超时/)
  assert.match(scheduleFallbackMessage('MODEL_INTERRUPTED'), /中断/)
  assert.match(scheduleFallbackMessage('MODEL_REQUEST_FAILED'), /失败/)
  assert.match(scheduleFallbackMessage('JSON_PARSE_FAILED'), /格式/)
  assert.match(scheduleFallbackMessage('FIELD_VALIDATION_FAILED'), /格式/)
  assert.match(scheduleFallbackMessage('OUTPUT_LIMIT'), /格式/)
  assert.match(scheduleFallbackMessage('SCHEDULE_CONSTRAINT_REJECTED'), /约束/)
  assert.match(scheduleFallbackMessage('UNEXPECTED_CODE'), /未能采用 AI 结果/)
})

test('createScheduleJobs returns draftSource and fallbackReason on succeeded AI job', async () => {
  const jobs = createScheduleJobs({
    submitScheduleGeneration: async (_, __, id) => ({
      status: 200,
      data: {
        requestId: id,
        jobId: 'job-ok',
        status: 'SUCCEEDED',
        result: {
          date,
          version: 5,
          draft: { source: 'RULES', blocks: [] },
          fallbackReason: 'SCHEDULE_CONSTRAINT_REJECTED'
        }
      }
    })
  }, { requestKey: () => 'req-ok' })
  const out = await jobs.run(date, input, { signal: new AbortController().signal })
  assert.equal(out.version, 5)
  assert.equal(out.draftSource, 'RULES')
  assert.equal(out.fallbackReason, 'SCHEDULE_CONSTRAINT_REJECTED')
  assert.match(out.fallback, /约束/)
})
