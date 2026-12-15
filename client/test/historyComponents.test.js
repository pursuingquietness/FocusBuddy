import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import api from '../src/api/focusbuddy.js'
registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return { format: 'module', source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content, shortCircuit: true }
} })
const TodaySchedule = (await import('../src/components/focusbuddy/TodaySchedule.vue')).default
const History = (await import('../src/views/focusbuddy/History.vue')).default
const TaskDetail = (await import('../src/views/focusbuddy/TaskDetail.vue')).default
const Focus = (await import('../src/views/focusbuddy/Focus.vue')).default
class FixtureDocument {
  activeElement = null
  hidden = false
  addEventListener() {}
  removeEventListener() {}
}
globalThis.Document = FixtureDocument
globalThis.ShadowRoot = class FixtureShadowRoot {}

const node = (tag, text = '') => ({ tag, tagName: tag.toUpperCase(), text, value: '', children: [], props: {}, parent: null, getRootNode() { return globalThis.document }, get options() { return this.children.filter(child => child.tag === 'option') }, addEventListener() {}, removeEventListener() {} })
const renderer = createRenderer({
  createElement: tag => node(tag), createText: text => node('text', text), createComment: text => node('comment', text),
  setText: (el, text) => { el.text = text }, setElementText: (el, text) => { el.text = text; el.children = [] },
  parentNode: el => el.parent, nextSibling: el => el.parent?.children[el.parent.children.indexOf(el) + 1] || null,
  insert(el, parent, anchor) { if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1); el.parent = parent; const i = anchor ? parent.children.indexOf(anchor) : -1; parent.children.splice(i < 0 ? parent.children.length : i, 0, el) },
  remove(el) { if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1); el.parent = null },
  patchProp: (el, key, before, after) => { el.props[key] = after }
})
const user = { id: 7, displayName: 'A', identityMode: 'LOCAL_DEVELOPMENT' }
const task = { id: 70, title: '真实任务', status: 'TODO', steps: [], createdAt: '2026-11-03T07:00:00Z' }
const feedback = { id: 21, taskId: 70, sessionId: null, reportedStarted: false, createdAt: '2026-11-03T07:00:00Z' }
const event = { event_id: '21', event_time: '2026-11-03T07:00:00Z', event_type: 'USER_REPORTED_NOT_STARTED', task_id: '70', task_title: '真实证据', current_task_status: 'TODO', session_id: null, payload: { schema_version: 1, reported_started: false, source: 'USER' } }
const flush = async () => { for (let i = 0; i < 5; i++) { await new Promise(resolve => setImmediate(resolve)); await nextTick() } }
const text = el => el.tag === 'comment' ? '' : [el.text, ...el.children.map(text)].join(' ')
const find = (el, predicate) => predicate(el) ? el : el.children.map(child => find(child, predicate)).find(Boolean)
const failed = status => Object.assign(new Error('PRIVATE'), { response: { status } })
async function mount(location, overrides = {}) {
  const originals = { ...api }, calls = [], listeners = new Map()
  globalThis.document = new FixtureDocument()
  globalThis.window = { setInterval: () => 1, clearInterval() {}, sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} }, addEventListener: (name, fn) => listeners.set(name, fn), removeEventListener: name => listeners.delete(name), location: { reload() {} } }
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } })
  Object.assign(api, {
    getMe: async () => user, getActiveSession: async () => null, listTasks: async ({ beforeId }) => { calls.push(['list', beforeId]); return { items: beforeId ? [{ ...task, id: 60 }] : [task], nextBeforeId: beforeId ? null : 70 } },
    getTask: async () => task, listFeedback: async () => ({ items: [feedback] }), listPreferences: async () => [],
    getStepOrder: async () => ({ version: 0, links: [], customIds: [], randomIds: [] }),
    getEvent: async id => { calls.push(['event', id]); return event },
    getStatistics: async range => { calls.push(['stats', range]); return { ...range, tasks: { completed_count: 1 }, sessions: { expired_count: 2, user_ended_count: 3 }, self_reports: { started_count: 4, not_started_count: 5 } } },
    ...overrides
  })
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/focusbuddy/focus', alias: '/focus', name: 'focusbuddy-focus', component: Focus }, { path: '/history', name: 'focusbuddy-history', component: History }, { path: '/tasks/:taskId', name: 'focusbuddy-task', component: TaskDetail }, { path: '/tasks', name: 'focusbuddy-tasks', component: { render: () => h('p', 'tasks') } }, { path: '/assistant', name: 'focusbuddy-assistant', component: { render: () => h('p', 'assistant') } }, { path: '/schedule', name: 'focusbuddy-schedule', component: { render: () => h('p', 'schedule') } }] })
  await router.push(location); await router.isReady()
  const root = node('root'), app = renderer.createApp({ render: () => h(RouterView) })
  app.use(router); app.mount(root); await flush()
  return { root, router, calls, listeners, cleanup: () => { app.unmount(); Object.assign(api, originals) } }
}

test('today schedule passes current confirmed blocks to home, independently of the four-row preview', async () => {
  const original = { ...api }
  const now = Date.now()
  const current = { startsAt: new Date(now - 60000).toISOString(), endsAt: new Date(now + 60000).toISOString(), ref: null }
  const confirmed = Array.from({ length: 5 }, (_, index) => ({
    ...current, startsAt: new Date(now - (5 - index) * 60000).toISOString()
  }))
  api.getMe = async () => user
  api.getSchedule = async () => ({ zone: 'UTC', tasks: [], confirmed, carryovers: [], draft: { blocks: [current] } })
  const root = node('root')
  let received
  const app = renderer.createApp(TodaySchedule, { owner: user.id, now, onLoaded: result => { received = result } })
  app.component('RouterLink', { render: () => h('a', this.$slots.default?.()) })
  try {
    app.mount(root)
    await flush()
    assert.equal(received.blocks.length, 5)
    assert.equal(text(root).match(/休息/g)?.length, 4)
  } finally { app.unmount(); Object.assign(api, original) }
})

test('real history component reads all three data sources and follows its server cursor', async () => {
  const f = await mount('/history?taskId=70&eventId=21')
  try {
    assert.ok(f.calls.some(call => call[0] === 'stats'))
    assert.ok(f.calls.some(call => call[0] === 'event' && call[1] === '21'))
    assert.match(text(f.root), /真实证据/)
    assert.match(text(f.root), /未启动/)
    assert.doesNotMatch(text(f.root), /合成数据|示例日期/)
    assert.doesNotMatch(text(f.root), /本机开发身份|Asia\/Shanghai|GMT\+|会话 #|事件 #|原始事件编号/)
    const more = find(f.root, el => el.tag === 'button' && text(el).includes('加载更多'))
    assert.ok(more); await more.props.onClick(); await flush()
    assert.deepEqual(f.calls.filter(call => call[0] === 'list'), [['list', undefined], ['list', 70]])
  } finally { f.cleanup() }
})

test('the raw event lookup is available only when debug=1', async () => {
  const f = await mount('/history?debug=1&eventId=21')
  try {
    assert.match(text(f.root), /原始事件编号/)
    assert.match(text(f.root), /真实证据/)
    await f.router.replace('/history?debug=0&eventId=21'); await flush()
    assert.doesNotMatch(text(f.root), /原始事件编号/)
    assert.match(text(f.root), /真实证据/)
  } finally { f.cleanup() }
})

test('refreshing a deleted evidence ID removes the formerly displayed evidence', async () => {
  const f = await mount('/history?eventId=21')
  try {
    assert.match(text(f.root), /真实证据/)
    api.getEvent = async () => { throw failed(404) }
    const refresh = find(f.root, el => el.tag === 'button' && text(el).includes('刷新详情'))
    assert.ok(refresh); await refresh.props.onClick(); await flush()
    assert.doesNotMatch(text(f.root), /真实证据/)
    assert.match(text(f.root), /不可见/)
  } finally { f.cleanup() }
})

test('a late prior event response cannot replace a newer invisible route and unmount aborts its read', async () => {
  let resolve, signal
  const wait = new Promise(done => { resolve = done })
  const f = await mount('/history?eventId=21', { getEvent: async (id, options) => { if (id === '21') { signal = options.signal; return wait }; throw failed(404) } })
  try {
    await f.router.replace('/history?eventId=22'); await flush()
    resolve(event); await flush()
    assert.match(text(f.root), /不可见/)
    assert.doesNotMatch(text(f.root), /真实证据/)
    assert.equal(signal.aborted, true)
  } finally { f.cleanup() }
  assert.equal(f.listeners.size, 0)
})

test('task detail reads real feedback and links each original event to history evidence', async () => {
  const f = await mount('/tasks/70')
  try {
    assert.match(text(f.root), /自述未启动/)
    const link = find(f.root, el => el.tag === 'a' && el.props.href?.includes('eventId=21'))
    assert.ok(link)
    assert.match(link.props.href, /taskId=70/)
  } finally { f.cleanup() }
})

test('all-zero responses remain real zero statistics and an empty task list stays empty', async () => {
  const f = await mount('/history', { listTasks: async () => ({ items: [], nextBeforeId: null }), getStatistics: async range => ({ ...range, tasks: { completed_count: 0 }, sessions: { expired_count: 0, user_ended_count: 0 }, self_reports: { started_count: 0, not_started_count: 0 } }) })
  try {
    assert.match(text(f.root), /还没有可读取的任务/)
    assert.match(text(f.root), /自然到期 0 次/)
    assert.match(text(f.root), /用户自述未启动 0 次/)
  } finally { f.cleanup() }
})

test('identity drift during an event read clears already displayed statistics and task data', async () => {
  const f = await mount('/history?taskId=70&eventId=21')
  try {
    let resolve
    const wait = new Promise(done => { resolve = done })
    api.getEvent = async () => wait
    const refresh = find(f.root, el => el.tag === 'button' && text(el).includes('刷新详情'))
    const reading = refresh.props.onClick(); await flush()
    api.getMe = async () => ({ ...user, id: 8 }); resolve(event)
    await reading; await flush()
    assert.match(text(f.root), /身份已变化/)
    assert.doesNotMatch(text(f.root), /真实证据|自然到期 2 次/)
    assert.equal(find(f.root, el => typeof el.props.class === 'string' && el.props.class.includes('fp-list-row')), undefined)
  } finally { f.cleanup() }
})

test('unmount aborts an in-flight event and removes this page network listeners', async () => {
  let resolve, signal
  const wait = new Promise(done => { resolve = done })
  const f = await mount('/history?eventId=21', { getEvent: async (id, options) => { signal = options.signal; return wait } })
  f.cleanup()
  assert.equal(signal.aborted, true)
  assert.equal(f.listeners.size, 0)
  resolve(event); await flush()
})

test('known invisible event also refreshes a matching feedback list so a deleted row is not retained', async () => {
  const f = await mount('/history?taskId=70&eventId=21')
  try {
    assert.ok(find(f.root, el => el.tag === 'button' && text(el).includes('查看详情')))
    api.getEvent = async () => { throw failed(404) }
    api.listFeedback = async () => ({ items: [] })
    const refresh = find(f.root, el => el.tag === 'button' && text(el).includes('刷新详情'))
    await refresh.props.onClick(); await flush()
    assert.equal(!!find(f.root, el => el.tag === 'button' && text(el).includes('查看详情')), false)
    assert.match(text(f.root), /此任务还没有用户自述反馈/)
  } finally { f.cleanup() }
})

test('focus shows the current arrangement without identity, time zone or session numbers', async () => {
  const f = await mount('/focusbuddy/focus', {
    getActiveSession: async () => ({ id: 1, taskId: 70, status: 'PAUSED', durationSeconds: 60,
      remainingSeconds: 45, serverTime: '2026-11-03T07:00:00Z' })
  })
  try {
    assert.match(text(f.root), /专注时长 · 1 分钟/)
    assert.doesNotMatch(text(f.root), /本机开发身份|Asia\/Shanghai|GMT\+|会话 #|任务 #|事件 #/)
  } finally { f.cleanup() }
})

test('task detail offers an explicit task-preserving link to focus without starting a timer', async () => {
 const f = await mount('/tasks/70')
 try {
   const link=find(f.root,el=>el.tag==='a'&&el.props.href==='/focusbuddy/focus?taskId=70')
   assert.equal(!!link,true)
 } finally { f.cleanup() }
})

test('focus honors an explicit task outside the first cursor page instead of silently selecting another', async () => {
 const reads=[]
 const f=await mount('/focusbuddy/focus?taskId=60',{getTask:async id=>{reads.push(String(id));return {...task,id:Number(id),title:'Requested task'}}})
 try {
  assert.equal(reads[0],'60')
  assert.match(text(f.root),/Requested task/)
  assert.doesNotMatch(text(f.root),/任务 #70/)
 } finally { f.cleanup() }
})

test('changing only the focus task query reads the requested task', async () => {
 const reads=[]
 const f=await mount('/focusbuddy/focus?taskId=70',{getTask:async id=>{reads.push(String(id));return {...task,id:Number(id)}}})
 try {await f.router.replace('/focusbuddy/focus?taskId=60');await flush();assert.equal(reads.at(-1),'60')} finally {f.cleanup()}
})
test('invalid explicit focus task does not fall back to an unrelated available task', async () => {
 const reads=[]
 const f=await mount('/focusbuddy/focus?taskId=invalid',{getTask:async id=>{reads.push(id);return task}})
 try {assert.equal(reads.length,0);assert.match(text(f.root),/任务编号/)} finally {f.cleanup()}
})

test('a terminal task supplied through a direct focus link cannot enable start', async () => {
 const f=await mount('/focusbuddy/focus?taskId=60',{getTask:async id=>({...task,id:Number(id),status:'COMPLETED'})})
 try {const start=find(f.root,el=>el.tag==='button'&&text(el).trim()==='开始 15 分钟专注');assert.equal(start.props.disabled,true)} finally {f.cleanup()}
})

test('explicit first pending step and source duration are prepared without an automatic start', async () => {
  const starts = []
  const f = await mount('/focusbuddy/focus?taskId=70&first=1&minutes=5', {
    getTask: async () => ({ ...task, steps: [
      { id: 71, description: 'already done', status: 'COMPLETED', stepOrder: 1 },
      { id: 72, description: 'next step', status: 'TODO', stepOrder: 2 }
    ] }),
    startSession: async (id, body) => { starts.push([id, body]); throw failed(409) }
  })
  try {
    assert.equal(find(f.root, el => el.props.id === 'focus-duration'), undefined)
    const button = find(f.root, el => el.tag === 'button' && text(el).includes('开始 5 分钟专注'))
    assert.equal(button.props.disabled, false)
    assert.equal(starts.length, 0)
    await button.props.onClick()
    assert.deepEqual(starts, [[70, { durationSeconds: 300, stepId: 72 }]])
  } finally { f.cleanup() }
})

test('a stale step link cannot silently start the entire task', async () => {
  const f = await mount('/focusbuddy/focus?taskId=70&stepId=72&minutes=121')
  try {
    assert.match(text(f.root), /微步骤已结束或不可用/)
    assert.match(text(f.root), /超过 120 分钟/)
    assert.equal(find(f.root, el => el.props.id === 'focus-duration').value, 120)
    assert.equal(find(f.root, el => el.tag === 'button' && text(el).includes('开始 120 分钟专注')).props.disabled, true)
  } finally { f.cleanup() }
})

test('step completion waits for inline confirmation and cancellation writes nothing', async () => {
  const writes = []
  const f = await mount('/tasks/70', {
    getTask: async () => ({ ...task, steps: [{ id: 71, description: 'step', status: 'TODO', stepOrder: 1 }] }),
    completeStep: async (...args) => writes.push(args)
  })
  try {
    find(f.root, el => el.props?.['aria-label'] === '完成步骤：step').props.onClick()
    await flush()
    assert.match(text(f.root), /完成后暂不能撤回/)
    find(f.root, el => el.tag === 'button' && text(el).trim() === '取消').props.onClick()
    await flush()
    assert.doesNotMatch(text(f.root), /完成后暂不能撤回/)
    assert.equal(writes.length, 0)
  } finally { f.cleanup() }
})
