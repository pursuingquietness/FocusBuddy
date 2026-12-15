import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createTaskFeedback } from '../src/composables/taskFeedback.js'

const user7 = { id: 7, displayName: 'User A', identityMode: 'AUTHENTICATED' }
const user8 = { id: 8, displayName: 'User B', identityMode: 'AUTHENTICATED' }
const failure = (status, code = 'ERROR') => Object.assign(new Error(code), { response: { status, data: { code } } })

function createStorage(seed = []) {
  const map = new Map(seed)
  return {
    getItem: key => map.get(key) ?? null,
    setItem: (key, value) => map.set(key, value),
    map
  }
}

test('taskFeedback omits sessionId, isolates parallel tasks, and recovers 404 without rotating key', async () => {
  const storage = createStorage()
  const keys = [
    '10000000-0000-4000-8000-000000000001',
    '10000000-0000-4000-8000-000000000002'
  ]
  const posts = []
  let supportsKeys = true
  let lookup404 = true

  const api = {
    getMe: async () => user7,
    listFeedback: async () => ({ items: [], supportsRequestKeys: supportsKeys }),
    getFeedbackRequest: async () => {
      if (lookup404) throw failure(404, 'NOT_FOUND')
      return { id: 91, taskId: 11, sessionId: null, reportedStarted: true }
    },
    reportFeedback: async (taskId, body, options) => {
      posts.push({ taskId, body, requestId: options?.requestId })
      if (posts.length <= 2) throw new Error('network timeout')
      return { id: 90 + posts.length, taskId, sessionId: null, ...body }
    }
  }

  const fb = createTaskFeedback(api, { storage, createRequestKey: () => keys.shift() })
  await fb.load(11, { owner: 7 })
  await fb.load(12, { owner: 7 })

  // Two parallel tasks fail with unknown outcomes -> both kept independently without sessionId
  await fb.submit(11, true)
  await fb.submit(12, false)
  assert.equal(posts.length, 2)
  assert.equal('sessionId' in posts[0].body, false)
  assert.equal('sessionId' in posts[1].body, false)
  assert.equal(fb.state.pending.length, 2)

  // Rehydrate in a new instance -> check 404 must not treat as not-written
  const fb2 = createTaskFeedback(api, { storage })
  await fb2.load(11, { owner: 7 })
  supportsKeys = false
  await fb2.check('10000000-0000-4000-8000-000000000001', true)
  assert.equal(posts.length, 2) // Retry blocked when server no longer declares FocusBuddy-Feedback-Keys
  assert.equal(fb2.state.retryKeys['10000000-0000-4000-8000-000000000001'], false)
  assert.match(fb2.state.notice, /不确定/)

  // When server declares FocusBuddy-Feedback-Keys: v1, retry uses exact same key & payload
  supportsKeys = true
  await fb2.check('10000000-0000-4000-8000-000000000002', true)
  assert.equal(posts.length, 3)
  assert.equal(posts[2].taskId, 12)
  assert.equal(posts[2].requestId, '10000000-0000-4000-8000-000000000002')
  assert.equal(posts[2].body.reportedStarted, false)
  assert.equal(fb2.state.pending.length, 1)

  // Task 11 resolves via getFeedbackRequest without reposting
  lookup404 = false
  const resolved = await fb2.check('10000000-0000-4000-8000-000000000001', false)
  assert.equal(resolved.id, 91)
  assert.equal(posts.length, 3)
  assert.equal(fb2.state.pending.length, 0)
})

test('taskFeedback clears new pending on terminal 409 and isolates accounts', async () => {
  const storage = createStorage([
    ['focusbuddy:task-feedback:v1:8', JSON.stringify([{ taskId: 88, reportedStarted: false, key: '20000000-0000-4000-8000-000000000008' }])]
  ])
  let activeUser = user7
  const fb = createTaskFeedback({
    getMe: async () => activeUser,
    listFeedback: async () => ({ items: [], supportsRequestKeys: true }),
    reportFeedback: async () => { throw failure(409, 'TASK_TERMINAL') }
  }, { storage, createRequestKey: () => '10000000-0000-4000-8000-000000000009' })

  await fb.load(21, { owner: 7 })
  assert.equal(fb.state.pending.length, 0)
  await fb.submit(21, true)
  assert.equal(fb.state.pending.length, 0)
  assert.match(fb.state.error, /已结束|冲突/)

  // Switching to user 8 triggers identity mismatch when expected owner is 7 or state.owner was 7
  activeUser = user8
  await fb.load(88, { owner: 7 })
  assert.equal(fb.accessLost, true)
  assert.equal(fb.state.pending.length, 0)
})
