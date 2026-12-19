import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick, ref } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import api from '../src/api/focusbuddy.js'
registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return { format: 'module', source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content, shortCircuit: true }
} })
const TodaySchedule = (await import('../src/components/focusbuddy/TodaySchedule.vue')).default
const History = (await import('../src/views/focusbuddy/History.vue')).default
const TaskPreview = (await import('../src/components/focusbuddy/TaskPreview.vue')).default
const TaskRows = (await import('../src/components/focusbuddy/TaskRows.vue')).default
const Tasks = (await import('../src/views/focusbuddy/Tasks.vue')).default
const TaskDetail = (await import('../src/views/focusbuddy/TaskDetail.vue')).default
const Focus = (await import('../src/views/focusbuddy/Focus.vue')).default
class FixtureDocument {
  activeElement = null
  hidden = false
  getElementById() { return null }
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

test('today schedule passes current confirmed today plan to home, independently of the four-row preview', async () => {
  const original = { ...api }
  const now = Date.now()
  const flatSteps = Array.from({ length: 5 }, (_, index) => ({
    orderIndex: index + 1,
    ref: { taskId: 10, stepId: 101 + index },
    label: `今日步骤 ${index + 1}`,
    stepOrder: index + 1,
    minutes: 15,
    estimate: 15,
    estimatedDefaulted: false,
    deadlineAt: null,
    inProgress: false
  }))
  api.getMe = async () => user
  api.getTodayPlan = async () => ({
    date: '2026-12-17',
    version: 1,
    zone: 'UTC',
    budgetMinutes: 90,
    preferenceText: '',
    tasks: [],
    confirmed: {
      basis: 'b1',
      source: 'RULES',
      budgetMinutes: 90,
      preferenceText: '',
      adjustmentText: null,
      completedMinutes: 0,
      plannedRemainingMinutes: 75,
      totalPlannedMinutes: 75,
      remainingBudgetGapMinutes: 15,
      completedItems: [],
      groups: [],
      flatSteps,
      unplanned: [],
      advices: [],
      summary: ''
    },
    draft: null,
    basis: 'b1',
    aiAvailable: false
  })
  const root = node('root')
  let received
  const app = renderer.createApp(TodaySchedule, { owner: user.id, now, onLoaded: result => { received = result } })
  app.component('RouterLink', { render: () => h('a', this.$slots.default?.()) })
  try {
    app.mount(root)
    await flush()
    assert.equal(received.todayPlan.confirmed.flatSteps.length, 5)
    assert.equal(text(root).match(/今日步骤/g)?.length, 4)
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
    assert.doesNotMatch(text(f.root), /本机开发身份|GMT\+|会话 #|事件 #|原始事件编号/)
    assert.match(text(f.root), /浏览器时区/)
    assert.match(text(f.root), /你记录了 4 次开始行动/)
    assert.match(text(f.root), /2026-11-03/)
    assert.match(text(f.root), /独立于上方统计时间范围/)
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
    assert.match(text(f.root), /这段时间暂无相关记录/)
    assert.match(text(f.root), /还没有可读取的任务/)
    assert.match(text(f.root), /自然到期 0 次/)
    assert.match(text(f.root), /用户自述未启动 0 次/)
  } finally { f.cleanup() }
})

test('history presets fetch once per selection and failed statistics offer retry', async () => {
  let failStats = true
  let statsCalls = 0
  const f = await mount('/history', {
    getStatistics: async range => {
      statsCalls++
      if (failStats) throw failed(503)
      return { ...range, tasks: { completed_count: 1 }, sessions: { expired_count: 0, user_ended_count: 1 }, self_reports: { started_count: 2, not_started_count: 0 } }
    }
  })
  try {
    assert.match(text(f.root), /暂时无法读取/)
    const retry = find(f.root, el => el.tag === 'button' && text(el).trim() === '重试')
    assert.ok(retry)
    failStats = false
    await retry.props.onClick()
    await flush()
    assert.match(text(f.root), /你记录了 2 次开始行动，完成了 1 项任务，手动结束专注 1 次。/)
    const before = statsCalls
    await find(f.root, el => el.tag === 'button' && text(el).trim() === '本周').props.onClick()
    await flush()
    assert.equal(statsCalls, before + 1)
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

function mountPreview(getTask, initialOnline = true) {
  const originals = { ...api }
  api.getMe = async () => user
  api.getTask = getTask
  const root = node('root')
  const id = ref(70)
  const online = ref(initialOnline)
  const app = renderer.createApp({ render: () => h(TaskPreview, { task: { id: id.value }, owner: user.id, online: online.value }) })
  app.component('RouterLink', { props: ['to'], render() { return h('a', { targetRoute: this.to }, this.$slots.default?.()) } })
  app.mount(root)
  const show = value => { id.value = value }
  const setOnline = value => { online.value = value }
  const cleanup = () => { app.unmount(); Object.assign(api, originals) }
  return { root, show, setOnline, cleanup }
}

test('preview cancels obsolete reads and links the first unfinished step in original order', async () => {
  let finish, firstSignal
  const f = mountPreview(async (id, { signal }) => {
    if (id === '70') {
      firstSignal = signal
      return new Promise(resolve => { finish = resolve })
    }
    return { ...task, id: 71, title: '当前选择', steps: [
      { id: 8, stepOrder: 3, description: '第三步', status: 'TODO' },
      { id: 9, stepOrder: 1, description: '第一步', status: 'COMPLETED' },
      { id: 7, stepOrder: 2, description: '第二步', status: 'TODO' }
    ] }
  })
  try {
    await flush()
    f.show(71)
    await flush()
    assert.equal(firstSignal.aborted, true)
    finish(task)
    await flush()
    assert.match(text(f.root), /当前选择/)
    assert.doesNotMatch(text(f.root), /真实任务/)
    assert.match(text(f.root), /已完成 1 \/ 3 步/)
    assert.match(text(f.root), /第二步/)
    assert.deepEqual(find(f.root, el => el.props.targetRoute?.path === '/focusbuddy/focus').props.targetRoute.query,
      { taskId: '71', stepId: '7' })
  } finally { f.cleanup() }
})

test('all steps complete leaves the task actionable, while terminal tasks offer no focus action', async () => {
  const f = mountPreview(async id => ({ ...task, id: Number(id), status: id === '70' ? 'TODO' : 'CANCELLED',
    steps: [{ id: 1, status: 'COMPLETED', stepOrder: 1 }] }))
  try {
    await flush()
    assert.match(text(f.root), /单独确认完成/)
    assert.match(text(f.root), /专注整个任务/)
    f.show(71)
    await flush()
    assert.match(text(f.root), /已取消/)
    assert.equal(find(f.root, el => el.props.targetRoute?.path === '/focusbuddy/focus'), undefined)
  } finally { f.cleanup() }
})

test('preview rejects mismatched tasks and does not render responses after identity changes', async () => {
  const f = mountPreview(async id => {
    if (id === '71') api.getMe = async () => ({ ...user, id: user.id + 1 })
    return { ...task, id: 71 }
  })
  try {
    await flush()
    assert.match(text(f.root), /暂时无法读取任务/)
    f.show(71)
    await flush()
    assert.match(text(f.root), /账号或访问权限已变化/)
    assert.doesNotMatch(text(f.root), /真实任务/)
  } finally { f.cleanup() }
})

test('preview skips reads while offline, recovers from 404 on retry, and aborts in-flight read on unmount', async () => {
  const calls = []
  let inFlightSignal, finishInFlight
  const f = mountPreview(async (id, { signal }) => {
    calls.push(id)
    if (calls.length === 1) throw failed(404)
    if (id === '71') {
      inFlightSignal = signal
      return new Promise(resolve => { finishInFlight = resolve })
    }
    return { ...task, id: Number(id), title: '恢复的任务' }
  }, false)
  try {
    await flush()
    assert.equal(calls.length, 0)
    assert.match(text(f.root), /网络已断开/)
    f.setOnline(true)
    await flush()
    assert.deepEqual(calls, ['70'])
    assert.match(text(f.root), /任务不可用，请刷新任务列表/)
    find(f.root, el => el.tag === 'button' && text(el).trim() === '重试').props.onClick()
    await flush()
    assert.match(text(f.root), /恢复的任务/)
    f.show(71)
    await flush()
    assert.equal(inFlightSignal.aborted, false)
    f.cleanup()
    assert.equal(inFlightSignal.aborted, true)
    finishInFlight?.({ ...task, id: 71 })
    await flush()
  } finally { f.cleanup() }
})

test('task rows intercept plain clicks in wide mode, allow modifier or narrow navigation, and clear missing selection', async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/tasks', name: 'focusbuddy-tasks', component: { render: () => h('p', 'tasks') } },
      { path: '/tasks/:taskId', name: 'focusbuddy-task', component: { render: () => h('p', 'detail') } },
      { path: '/assistant', name: 'focusbuddy-assistant', component: { render: () => h('p', 'assistant') } },
      { path: '/schedule', name: 'focusbuddy-schedule', component: { render: () => h('p', 'schedule') } },
      { path: '/focusbuddy/focus', component: { render: () => h('p', 'focus') } }
    ]
  })
  await router.push('/tasks'); await router.isReady()
  const { reactive } = await import('vue')
  const workspace = {
    state: reactive({ items: [{ ...task, id: 70, status: 'TODO' }], listLoaded: true, orderMode: 'deadline', deadlineOrder: 'asc', nextCursor: null, taskOrderVersion: 1, online: true, busy: '' }),
    loadTasks() {}, setSort() {}, reorder() {}
  }
  const wide = ref(true), filter = ref('待推进'), selectedId = ref(null), selectedEvents = []
  const root = node('root')
  const app = renderer.createApp({
    render: () => h(TaskRows, {
      workspace, filter: filter.value, wide: wide.value, selectedId: selectedId.value,
      onSelect: id => { selectedEvents.push(id); selectedId.value = id },
      onFilter: value => { filter.value = value }
    })
  })
  app.use(router); app.mount(root)
  try {
    await flush()
    const rowLink = () => find(root, el => el.tag === 'a' && el.props.id === 'task-row-70')
    let plainPrevented = false
    rowLink().props.onClick({ button: 0, preventDefault() { plainPrevented = true } })
    await flush()
    assert.equal(plainPrevented, true)
    assert.deepEqual(selectedEvents, [70])
    assert.equal(router.currentRoute.value.path, '/tasks')

    let ctrlPrevented = false
    rowLink().props.onClick({ button: 0, ctrlKey: true, preventDefault() { ctrlPrevented = true } })
    await flush()
    assert.equal(ctrlPrevented, false)
    assert.deepEqual(selectedEvents, [70])

    workspace.state.items[0].status = 'COMPLETED'
    await flush()
    assert.deepEqual(selectedEvents, [70, null])
    assert.equal(selectedId.value, null)

    filter.value = '全部'
    wide.value = false
    await flush()
    let narrowPrevented = false
    rowLink().props.onClick({ button: 0, preventDefault() { narrowPrevented = true } })
    await flush()
    assert.equal(narrowPrevented, true)
    assert.deepEqual(selectedEvents, [70, null])
    assert.equal(router.currentRoute.value.path, '/tasks/70')
  } finally { app.unmount() }
})

test('tasks page restores return snapshot pages, selection, and scroll only for the same owner', async () => {
  async function mountTasks(snapshot) {
    const originals = { ...api }, listCalls = [], taskReads = []
    globalThis.document = new FixtureDocument()
    globalThis.window = {
      setInterval: () => 1, clearInterval() {},
      sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
      addEventListener() {}, removeEventListener() {},
      matchMedia: () => ({ matches: true, addEventListener() {}, removeEventListener() {} }),
      location: { reload() {} }
    }
    Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } })
    Object.assign(api, {
      getMe: async () => user,
      listPreferences: async () => [],
      listTasks: async query => {
        listCalls.push(query.cursor ?? null)
        if (!query.cursor) return { items: [{ ...task, id: 70 }], nextCursor: 'page2', orderVersion: 1 }
        return { items: [{ ...task, id: 72, title: '第二页任务' }], nextCursor: null, orderVersion: 1 }
      },
      getTask: async id => {
        taskReads.push(id)
        return { ...task, id: Number(id), title: '第二页预览', steps: [{ id: 1, stepOrder: 1, description: '第一步', status: 'TODO' }] }
      }
    })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/tasks', name: 'focusbuddy-tasks', component: Tasks },
        { path: '/tasks/:taskId', name: 'focusbuddy-task', component: { render: () => h('p', 'detail') } },
        { path: '/assistant', name: 'focusbuddy-assistant', component: { render: () => h('p', 'assistant') } },
        { path: '/schedule', name: 'focusbuddy-schedule', component: { render: () => h('p', 'schedule') } },
        { path: '/focusbuddy/focus', component: { render: () => h('p', 'focus') } }
      ]
    })
    await router.push('/tasks'); await router.isReady()
    const memory = { pageScroll: ref({ scrollTop: 0 }), snapshot }
    const root = node('root'), app = renderer.createApp({ render: () => h(RouterView) })
    app.provide('taskListReturn', memory)
    app.use(router); app.mount(root); await flush()
    return { root, memory, listCalls, taskReads, cleanup: () => { app.unmount(); Object.assign(api, originals) } }
  }

  const sameOwner = await mountTasks({ filter: '全部', top: 640, count: 2, id: 72, owner: user.id })
  try {
    assert.equal(sameOwner.memory.snapshot, null)
    assert.deepEqual(sameOwner.listCalls, [null, 'page2'])
    assert.deepEqual(sameOwner.taskReads, ['72'])
    assert.match(text(sameOwner.root), /第二页预览/)
    assert.equal(sameOwner.memory.pageScroll.value.scrollTop, 640)
  } finally { sameOwner.cleanup() }

  const otherOwner = await mountTasks({ filter: '全部', top: 640, count: 2, id: 72, owner: user.id + 1 })
  try {
    assert.equal(otherOwner.memory.snapshot, null)
    assert.deepEqual(otherOwner.listCalls, [null])
    assert.deepEqual(otherOwner.taskReads, [])
    assert.doesNotMatch(text(otherOwner.root), /第二页预览/)
    assert.equal(otherOwner.memory.pageScroll.value.scrollTop, 0)
  } finally { otherOwner.cleanup() }
})

test('task detail renders step progress, compact deadline trigger, and mutually exclusive confirmations cleared on navigation', async () => {
  const f = await mount('/tasks/70', {
    getTask: async id => id === '70'
      ? { ...task, id: 70, steps: [
        { id: 71, description: '第一步', status: 'COMPLETED', stepOrder: 1 },
        { id: 72, description: '第二步', status: 'TODO', stepOrder: 2 }
      ] }
      : { ...task, id: 71, title: '另一个任务', steps: [{ id: 81, description: '子步', status: 'TODO', stepOrder: 1 }] }
  })
  try {
    assert.match(text(f.root), /已完成 1 \/ 2 步/)
    const deadlineTrigger = find(f.root, el => el.tag === 'button' && el.props['aria-label'] === '编辑第 1 步截止时间')
    assert.ok(deadlineTrigger)
    assert.match(text(deadlineTrigger), /截止时间/)

    find(f.root, el => el.tag === 'button' && text(el).trim() === '标记任务完成').props.onClick()
    await flush()
    assert.match(text(f.root), /确认完成这项任务/)

    find(f.root, el => el.props?.['aria-label'] === '完成步骤：第二步').props.onClick()
    await flush()
    assert.doesNotMatch(text(f.root), /确认完成这项任务/)
    assert.match(text(f.root), /完成后暂不能撤回/)

    await f.router.push('/tasks/71')
    await flush()
    assert.match(text(f.root), /另一个任务/)
    assert.doesNotMatch(text(f.root), /完成后暂不能撤回|确认完成这项任务/)
  } finally { f.cleanup() }
})
