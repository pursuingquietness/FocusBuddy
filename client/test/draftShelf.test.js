import test from 'node:test'
import assert from 'node:assert/strict'
import { createShelf } from '../src/composables/draftShelf.js'
import { createTaskWorkspace } from '../src/composables/taskWorkspace.js'
import { claimAlert } from '../src/composables/alerts.js'

function store() {
  const rows = new Map()
  return { rows, get length() { return rows.size }, key: i => [...rows.keys()][i],
    getItem: key => rows.get(key) ?? null, setItem: (key, value) => rows.set(key, value), removeItem: key => rows.delete(key) }
}
const locks = { request: async (_, run) => run() }
const key = '35235885-162c-4cdd-9a1a-e5d3867f3590'
const draft = { title: '编辑版', steps: ['第一步', '第二步'] }
const item = { id: key, requestId: key, source: 'agent', durable: true, status: 'pending',
  messages: ['PRIVATE'], paths: [{ label: 'PRIVATE', approach: 'PRIVATE', draft: { ...draft, history: 'PRIVATE' } }] }

test('device recovery is opt-in, account-scoped and projects only drafts with confirmation metadata', async () => {
  const local = store(), shelf = createShelf(7, local, locks)
  await shelf.write(item)
  assert.equal(local.length, 0)
  await shelf.configure(true)
  for (const status of ['saved', 'saving']) await shelf.write({ ...item, status })
  assert.equal(shelf.state.rows.length, 0)
  await shelf.write(item)
  assert.ok(![...local.rows.values()].join('').includes('PRIVATE'))
  const other = createShelf(8, local, locks)
  await other.configure(true)
  assert.deepEqual(other.state.rows, [])
  const restored = shelf.choose(shelf.state.rows[0])
  assert.deepEqual(restored.paths[0].draft, draft)
  assert.equal(restored.durable, true)
  assert.equal(restored.requestId, key)
})

test('version conflict requires a choice and revocation blocks stale writers', async () => {
  const local = store(), a = createShelf(7, local, locks)
  await a.configure(true)
  await a.write(item)
  const b = createShelf(7, local, locks)
  const old = b.choose(b.state.rows[0])
  await a.write({ ...item, paths: [{ draft: { ...draft, title: '新版' } }] })
  await b.write(old)
  assert.match(b.state.error, /另一标签页/)
  assert.equal(b.state.rows[0].item.paths[0].draft.title, '新版')
  await assert.rejects(b.beginSubmit(key, () => assert.fail('stale version')))
  await b.write(old, b.state.rows[0].version)
  await a.configure(false)
  await b.write(old)
  assert.equal(local.length, 0)
  b.refresh()
  assert.equal(b.state.revoked, true)
})

test('failed persistence keeps draft, and unknown submit removes recoverable copy before POST', async () => {
  const local = store(), session = store(), shelf = createShelf(7, local, locks)
  await shelf.configure(true)
  await shelf.write(item)
  const posts = []
  const workspace = createTaskWorkspace({
    getMe: async () => ({ id: 7, displayName: 'Test', identityMode: 'LOCAL_DEVELOPMENT' }),
    createTask: async (payload, id, options) => {
      posts.push({ candidate: options.candidate, id, copies: shelf.state.rows.length,
        stored: JSON.parse(session.getItem('focusbuddy:pending-task:v1:7'))?.key })
      throw new Error('lost response')
    }
  }, { storage: session, shelf, assistantSession: true })
  await workspace.open()
  workspace.recoverDraft(shelf.state.rows[0])
  const write = session.setItem
  session.setItem = (k, value) => {
    if (k.includes('pending-task')) throw new Error('quota')
    write(k, value)
  }
  await workspace.confirm()
  assert.equal(posts.length, 0)
  assert.equal(shelf.state.rows.length, 1)
  session.setItem = write
  const save = local.setItem
  local.setItem = () => { throw new Error('quota') }
  await workspace.confirm()
  assert.equal(posts.length, 0)
  assert.equal(session.getItem('focusbuddy:pending-task:v1:7'), null)
  assert.equal(shelf.state.rows.length, 1)
  local.setItem = save
  await workspace.confirm()
  assert.deepEqual(posts, [{ candidate: true, id: key, copies: 0, stored: key }])
  assert.equal(workspace.state.pending.key, key)
  assert.equal(shelf.state.rows.length, 0)
  await shelf.write(item)
  assert.equal(shelf.state.rows.length, 0)
  await workspace.confirm()
  assert.equal(posts.length, 2)
  assert.deepEqual(posts[1], posts[0])
  assert.ok(workspace.state.pending.candidate)
})

test('notification claims distinguish owner, session and reminder version', () => {
  const local = store()
  assert.equal(claimAlert(local, 7, 'schedule-3-1'), true)
  assert.equal(claimAlert(local, 7, 'schedule-3-1'), false)
  assert.equal(claimAlert(local, 7, 'schedule-3-2'), true)
  assert.equal(claimAlert(local, 8, 'schedule-3-1'), true)
  assert.equal(claimAlert(local, 7, 'focus-3'), true)
  assert.equal(claimAlert(local, 7, 'focus-3'), false)
})
