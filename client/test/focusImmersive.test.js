import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick, reactive } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import api from '../src/api/focusbuddy.js'
import { nextAction } from '../src/constants/home.js'

registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return {
    format: 'module',
    source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content,
    shortCircuit: true
  }
} })

const CompanionOrb = (await import('../src/components/focusbuddy/CompanionOrb.vue')).default
const Focus = (await import('../src/views/focusbuddy/Focus.vue')).default

class FixtureDocument {
  activeElement = null
  hidden = false
  fullscreenElement = null
  documentElement = { requestFullscreen: async () => { throw new Error('blocked') } }
  #listeners = new Map()
  getElementById() { return null }
  addEventListener(name, fn) {
    if (!this.#listeners.has(name)) this.#listeners.set(name, new Set())
    this.#listeners.get(name).add(fn)
  }
  removeEventListener(name, fn) { this.#listeners.get(name)?.delete(fn) }
  async exitFullscreen() { this.fullscreenElement = null }
  listenerCount(name) { return this.#listeners.get(name)?.size || 0 }
}

const node = (tag, text = '') => ({
  tag, tagName: tag.toUpperCase(), text, value: '', children: [], props: {}, parent: null,
  focus() {}, select() {},
  getRootNode() { return globalThis.document },
  get options() { return this.children.filter(child => child.tag === 'option') },
  addEventListener() {}, removeEventListener() {}
})

const renderer = createRenderer({
  createElement: tag => node(tag),
  createText: text => node('text', text),
  createComment: text => node('comment', text),
  setText: (el, text) => { el.text = text },
  setElementText: (el, text) => { el.text = text; el.children = [] },
  parentNode: el => el.parent,
  nextSibling: el => el.parent?.children[el.parent.children.indexOf(el) + 1] || null,
  insert(el, parent, anchor) {
    if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1)
    el.parent = parent
    const i = anchor ? parent.children.indexOf(anchor) : -1
    parent.children.splice(i < 0 ? parent.children.length : i, 0, el)
  },
  remove(el) {
    if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1)
    el.parent = null
  },
  patchProp: (el, key, before, after) => { el.props[key] = after }
})

const flush = async () => { for (let i = 0; i < 6; i++) { await new Promise(resolve => setImmediate(resolve)); await nextTick() } }
const text = el => el.tag === 'comment' ? '' : [el.text, ...el.children.map(text)].join(' ')
const find = (el, predicate) => predicate(el) ? el : el.children.map(child => find(child, predicate)).find(Boolean)
const button = (root, label) => find(root, el => el.tag === 'button' && text(el).includes(label))

const user = { id: 7, displayName: 'A', identityMode: 'LOCAL_DEVELOPMENT' }
const task = {
  id: 70, title: '写提纲', status: 'TODO', createdAt: '2026-12-15T08:00:00Z',
  steps: [{ id: 72, description: '列三个要点', status: 'TODO', stepOrder: 1 }]
}

async function mountFocus(location = '/focusbuddy/focus?taskId=70&stepId=72', overrides = {}) {
  const originals = { ...api }
  const winListeners = new Map()
  const doc = new FixtureDocument()
  globalThis.Document = FixtureDocument
  globalThis.ShadowRoot = class FixtureShadowRoot {}
  globalThis.document = doc
  globalThis.window = {
    setInterval: () => 1,
    clearInterval() {},
    sessionStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    addEventListener(name, fn) {
      if (!winListeners.has(name)) winListeners.set(name, new Set())
      winListeners.get(name).add(fn)
    },
    removeEventListener(name, fn) { winListeners.get(name)?.delete(fn) },
    location: { reload() {} }
  }
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } })
  Object.assign(api, {
    getMe: async () => user,
    getActiveSession: async () => null,
    getSession: async () => { throw Object.assign(new Error('404'), { response: { status: 404 } }) },
    listTasks: async () => ({ items: [task], nextBeforeId: null }),
    getTask: async () => task,
    listFeedback: async () => ({ items: [] }),
    listPreferences: async () => [],
    getSchedule: async () => ({ zone: 'UTC', confirmed: [], carryovers: [] }),
    ...overrides
  })
  const focusImmersive = reactive({ active: false, exitedSessionId: null })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/focusbuddy/focus', name: 'focusbuddy-focus', component: Focus },
      { path: '/focusbuddy', name: 'focusbuddy-assistant', component: { render: () => h('p', 'assistant') } },
      { path: '/focusbuddy/tasks', name: 'focusbuddy-tasks', component: { render: () => h('p', 'tasks') } },
      { path: '/focusbuddy/tasks/:taskId', name: 'focusbuddy-task', component: { render: () => h('p', 'detail') } },
      { path: '/focusbuddy/schedule', name: 'focusbuddy-schedule', component: { render: () => h('p', 'schedule') } }
    ]
  })
  await router.push(location)
  await router.isReady()
  const root = node('root')
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.provide('focusImmersive', focusImmersive)
  app.use(router)
  app.mount(root)
  await flush()
  const keyEscape = () => {
    for (const fn of winListeners.get('keydown') || []) {
      fn({ key: 'Escape', defaultPrevented: false, repeat: false, preventDefault() {} })
    }
  }
  return {
    root, doc, focusImmersive, winListeners, keyEscape,
    cleanup: () => { app.unmount(); Object.assign(api, originals) }
  }
}

test('CompanionOrb exposes all visual states safely without altering aria-hidden', () => {
  for (const state of [undefined, 'ready', 'running', 'paused', 'helping', 'celebrate', 'cancelled', 'resting']) {
    const root = node('root')
    const app = renderer.createApp({ render: () => h(CompanionOrb, state ? { state } : {}) })
    app.mount(root)
    const orb = find(root, el => el.tag === 'span' && el.props['data-state'])
    assert.equal(orb.props['aria-hidden'], 'true')
    assert.equal(orb.props['data-state'], state || 'ready')
    assert.match(orb.props.class, new RegExp('is-' + (state || 'ready')))
    app.unmount()
  }
})

test('nextAction marks confirmed break blocks with isBreak for companion orb resting state', () => {
  const now = Date.parse('2026-12-15T10:00:00Z')
  const block = { startsAt: '2026-12-15T09:50:00Z', endsAt: '2026-12-15T10:10:00Z', ref: null }
  const breakAction = nextAction({ blocks: [block], items: [] }, [], now)
  assert.equal(breakAction.scheduled, true)
  assert.equal(breakAction.isBreak, true)
  const taskRef = { taskId: 70, stepId: null }
  const taskAction = nextAction({ blocks: [{ ...block, ref: taskRef }], items: [{ ref: taskRef, eligible: true, label: '写提纲' }] }, [], now)
  assert.equal(taskAction.isBreak, undefined)
})

test('focus enters immersion on start, stays immersed on pause, and exits via button or Esc without timer calls', async () => {
  const calls = []
  let activeSession = null
  const f = await mountFocus('/focusbuddy/focus?taskId=70&stepId=72', {
    getActiveSession: async () => activeSession,
    startSession: async (id, body) => {
      calls.push(['start', id, body])
      activeSession = {
        id: 501, taskId: 70, stepId: 72, status: 'RUNNING', durationSeconds: 900, remainingSeconds: 900,
        serverTime: '2026-12-15T10:00:00Z', dueAt: '2026-12-15T10:15:00Z'
      }
      return activeSession
    },
    changeSession: async (id, action) => {
      calls.push(['change', id, action])
      if (action === 'pause') {
        activeSession = { ...activeSession, status: 'PAUSED', remainingSeconds: 850, dueAt: null }
      } else if (action === 'end') {
        activeSession = { ...activeSession, status: 'ENDED', endReason: 'USER_ENDED', remainingSeconds: 850, dueAt: null }
      } else if (action === 'cancel') {
        activeSession = { ...activeSession, status: 'CANCELLED', remainingSeconds: 850, dueAt: null }
      }
      return activeSession
    }
  })
  try {
    assert.equal(f.focusImmersive.active, false)
    assert.ok(find(f.root, el => el.props.class === 'fp-focus-settings'))

    await button(f.root, '开始 15 分钟专注').props.onClick()
    await flush()
    assert.equal(f.focusImmersive.active, true)
    assert.equal(find(f.root, el => el.props.class === 'fp-focus-settings'), undefined)
    assert.equal(find(f.root, el => el.props['data-state'])?.props['data-state'], 'running')
    assert.match(text(f.root), /列三个要点/)
    assert.match(text(f.root), /写提纲/)

    const helpLink = find(f.root, el => el.tag === 'a' && el.props.href?.includes('helpTask=70'))
    assert.ok(helpLink)
    assert.match(helpLink.props.href, /helpSession=501/)
    assert.match(helpLink.props.href, /helpStep=72/)

    // Pausing inside immersion keeps immersion active and opens eyes
    await button(f.root, '暂停').props.onClick()
    await flush()
    assert.equal(f.focusImmersive.active, true)
    assert.equal(find(f.root, el => el.props['data-state'])?.props['data-state'], 'paused')

    // Opening more and trying fullscreen failure must not send timer calls
    await button(f.root, '更多').props.onClick()
    await flush()
    assert.ok(button(f.root, '取消本次专注'))
    await button(f.root, '全屏显示').props.onClick()
    await flush()
    assert.match(text(f.root), /全屏/)
    assert.equal(calls.filter(c => c[0] === 'change').length, 1)

    // Esc closes more panel first, then exits immersion without timer calls
    f.keyEscape()
    await flush()
    assert.equal(button(f.root, '取消本次专注'), undefined)
    assert.equal(f.focusImmersive.active, true)

    f.keyEscape()
    await flush()
    assert.equal(f.focusImmersive.active, false)
    assert.equal(f.focusImmersive.exitedSessionId, 501)
    assert.ok(find(f.root, el => el.props.class === 'fp-focus-settings'))
    assert.equal(calls.filter(c => c[0] === 'change').length, 1)

    // Refreshing status does not force re-entry for the same exited session
    await button(f.root, '重新读取状态').props.onClick()
    await flush()
    assert.equal(f.focusImmersive.active, false)

    // Explicit re-entry works, and ending celebrates + exits immersion
    await button(f.root, '进入沉浸专注').props.onClick()
    await flush()
    assert.equal(f.focusImmersive.active, true)
    await button(f.root, '结束本次专注').props.onClick()
    await flush()
    assert.match(text(f.root), /确认结束本次专注/)
    await button(f.root, '确认结束').props.onClick()
    await flush()
    assert.equal(f.focusImmersive.active, false)
    assert.equal(find(f.root, el => el.props['data-state'])?.props['data-state'], 'celebrate')
    assert.match(text(f.root), /这次有开始行动吗/)
  } finally {
    f.cleanup()
    assert.equal(f.doc.listenerCount('fullscreenchange'), 0)
    assert.equal(f.winListeners.get('keydown')?.size || 0, 0)
  }
})

test('focus shows resting orb during confirmed break without blocking focus start and handles schedule failure silently', async () => {
  const now = Date.now()
  const f = await mountFocus('/focusbuddy/focus?taskId=70', {
    getSchedule: async () => ({
      zone: 'UTC',
      confirmed: [{ startsAt: new Date(now - 60000).toISOString(), endsAt: new Date(now + 120000).toISOString(), ref: null }],
      carryovers: []
    })
  })
  try {
    assert.equal(find(f.root, el => el.props['data-state'])?.props['data-state'], 'resting')
    assert.match(text(f.root), /当前为休息安排/)
    assert.equal(button(f.root, '开始 15 分钟专注').props.disabled, false)
  } finally { f.cleanup() }

  const errCase = await mountFocus('/focusbuddy/focus?taskId=70', {
    getSchedule: async () => { throw new Error('schedule unavailable') }
  })
  try {
    assert.equal(errCase.root && find(errCase.root, el => el.props['data-state'])?.props['data-state'], 'ready')
    assert.equal(find(errCase.root, el => el.props.role === 'alert'), undefined)
  } finally { errCase.cleanup() }
})

test('cancelled session resets orb calmly without celebrate state', async () => {
  const session = {
    id: 502, taskId: 70, stepId: null, status: 'CANCELLED', durationSeconds: 600, remainingSeconds: 300,
    serverTime: '2026-12-15T10:00:00Z'
  }
  const f = await mountFocus('/focusbuddy/focus', {
    getActiveSession: async () => session
  })
  try {
    assert.equal(find(f.root, el => el.props['data-state'])?.props['data-state'], 'cancelled')
    assert.match(text(f.root), /已取消/)
    assert.doesNotMatch(text(f.root), /这次有开始行动吗/)
  } finally { f.cleanup() }
})

test('ended session supports one-click feedback, local skip without writing, and differentiated follow-ups', async () => {
  const feedbackPosts = []
  const ended = {
    id: 503, taskId: 70, stepId: 72, status: 'ENDED', endReason: 'USER_ENDED', durationSeconds: 600,
    remainingSeconds: 120, serverTime: '2026-12-15T10:00:00Z'
  }
  const f = await mountFocus('/focusbuddy/focus', {
    getActiveSession: async () => ended,
    listFeedback: async () => ({ items: [], supportsRequestKeys: true }),
    reportFeedback: async (id, body) => {
      feedbackPosts.push({ id, body })
      return { id: 88, taskId: id, sessionId: ended.id, ...body, createdAt: '2026-12-15T10:02:00Z' }
    }
  })
  try {
    assert.ok(button(f.root, '有开始'))
    assert.ok(button(f.root, '还没有'))
    assert.ok(button(f.root, '跳过'))
    assert.equal(button(f.root, '提交行动反馈'), undefined)

    // Skip hides feedback locally with zero API posts and can be reopened
    await button(f.root, '跳过').props.onClick()
    await flush()
    assert.equal(feedbackPosts.length, 0)
    assert.ok(button(f.root, '已跳过，重新填写反馈'))
    await button(f.root, '已跳过，重新填写反馈').props.onClick()
    await flush()

    // One-click "还没有" sends feedback and unlocks reschedule + 2-min retry
    await button(f.root, '还没有').props.onClick()
    await flush()
    assert.equal(feedbackPosts.length, 1)
    assert.equal(feedbackPosts[0].body.reportedStarted, false)
    assert.match(text(f.root), /按这次反馈补排/)
    assert.match(text(f.root), /再试 2 分钟/)
  } finally { f.cleanup() }
})
