import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import api from '../src/api/focusbuddy.js'
import { FOCUS_SESSION } from '../src/composables/useFocusSession.js'
import {
  appendNextStep,
  focusLocationForStep,
  formatMinutes,
  formatShortDeadline,
  moveGroupOrder,
  parseTaskIdsQuery,
  removeGroupFromItems,
  removeStepFromGroup
} from '../src/constants/todayPlan.js'

registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return {
    format: 'module',
    source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content,
    shortCircuit: true
  }
} })

const Schedule = (await import('../src/views/focusbuddy/Schedule.vue')).default

test('todayPlan helper functions format deadlines, reorder groups/steps safely, and cap focus launch at 120m', () => {
  assert.equal(formatMinutes(45), '45 分钟')
  assert.equal(formatMinutes(120), '2 小时')
  assert.equal(formatMinutes(90), '1 小时 30 分钟')
  assert.equal(formatShortDeadline(null, 'Asia/Shanghai'), '')
  assert.match(formatShortDeadline('2035-06-16T09:00:00Z', 'Asia/Shanghai'), /^截止 6\/16 17:00$/)
  assert.deepEqual(parseTaskIdsQuery('12, 35, 12, bad, 0'), [12, 35])

  const groups = [
    { taskId: 1, steps: [{ ref: { taskId: 1, stepId: 11 } }, { ref: { taskId: 1, stepId: 12 } }] },
    { taskId: 2, steps: [{ ref: { taskId: 2, stepId: 21 } }] }
  ]
  assert.deepEqual(moveGroupOrder(groups, 1, -1).map(r => r.taskId), [2, 1, 1])
  assert.deepEqual(removeGroupFromItems(groups, 1).map(r => r.taskId), [2])
  // Removing step 11 also drops step 12 to preserve step order
  assert.deepEqual(removeStepFromGroup(groups, 1, 11), [{ taskId: 2, stepId: 21 }])
  assert.deepEqual(removeStepFromGroup(groups, 1, 12), [
    { taskId: 1, stepId: 11 },
    { taskId: 2, stepId: 21 }
  ])

  const taskOption = {
    taskId: 1,
    steps: [
      { ref: { taskId: 1, stepId: 11 }, eligible: true },
      { ref: { taskId: 1, stepId: 12 }, eligible: true }
    ]
  }
  assert.deepEqual(appendNextStep([groups[1]], taskOption), [
    { taskId: 2, stepId: 21 },
    { taskId: 1, stepId: 11 }
  ])
  assert.deepEqual(focusLocationForStep({ ref: { taskId: 1, stepId: 11 }, minutes: 180 }, 1), {
    path: '/focusbuddy/focus',
    query: { taskId: '1', minutes: '120', stepId: '11' }
  })
})

function setupDom() {
  globalThis.Document = class {}
  globalThis.ShadowRoot = class {}
  globalThis.document = { activeElement: null, hidden: false, getElementById: () => null, querySelector: () => null }
  globalThis.window = {
    innerWidth: 1440,
    setInterval: () => 1,
    clearInterval() {},
    matchMedia: () => ({ matches: false }),
    addEventListener() {},
    removeEventListener() {}
  }
  const node = (tag, text = '') => ({
    tag, tagName: tag.toUpperCase(), text, value: '', children: [], props: {}, parent: null,
    focus() {}, scrollIntoView() {}, querySelector: () => null, querySelectorAll: () => [],
    getRootNode() { return globalThis.document },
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
    remove(el) { if (el.parent) el.parent.children.splice(el.parent.children.indexOf(el), 1); el.parent = null },
    patchProp: (el, key, before, after) => { el.props[key] = after }
  })
  const flush = async () => { for (let i = 0; i < 8; i++) { await new Promise(r => setImmediate(r)); await nextTick() } }
  const text = el => el.tag === 'comment' ? '' : [el.text, ...el.children.map(text)].join(' ')
  const findAll = (el, pred, out = []) => { if (pred(el)) out.push(el); el.children.forEach(c => findAll(c, pred, out)); return out }
  const find = (el, pred) => findAll(el, pred)[0]
  const btn = (root, label) => find(root, el => el.tag === 'button' && text(el).trim().includes(label))
  return { node, renderer, flush, text, findAll, find, btn }
}

test('Schedule.vue renders 今日计划 flow without windows/timeline, supports conflict advice, progress preservation, reorder, adjust, estimate edit, and start focus', async () => {
  const originals = { ...api }
  const { node, renderer, flush, text, findAll, find, btn } = setupDom()
  const futureDate = '2035-06-15'
  const zone = 'Asia/Shanghai'

  const tasks = [
    {
      taskId: 10, title: 'Redis 缓存重构', minutes: 50, estimate: 50, estimatedDefaulted: false,
      deadlineAt: null, eligible: true, completed: false, completedStepCount: 0, totalStepCount: 2, remainingMinutes: 50,
      steps: [
        { ref: { taskId: 10, stepId: 101 }, label: '编写淘汰策略单测', stepOrder: 1, minutes: 20, estimate: 20, estimatedDefaulted: false, deadlineAt: null, eligible: true, completed: false },
        { ref: { taskId: 10, stepId: 102 }, label: '验证并发刷新', stepOrder: 2, minutes: 30, estimate: 30, estimatedDefaulted: false, deadlineAt: null, eligible: true, completed: false }
      ]
    },
    {
      taskId: 20, title: '整理周报', minutes: 20, estimate: null, estimatedDefaulted: true,
      deadlineAt: '2035-06-16T09:00:00Z', eligible: true, completed: false, completedStepCount: 1, totalStepCount: 2, remainingMinutes: 10,
      steps: [
        { ref: { taskId: 20, stepId: 201 }, label: '导出本周记录', stepOrder: 1, minutes: 10, estimate: null, estimatedDefaulted: true, deadlineAt: '2035-06-16T09:00:00Z', eligible: false, completed: true },
        { ref: { taskId: 20, stepId: 202 }, label: '发送周报邮件', stepOrder: 2, minutes: 10, estimate: null, estimatedDefaulted: true, deadlineAt: '2035-06-16T09:00:00Z', eligible: true, completed: false }
      ]
    }
  ]

  const baseConfirmed = {
    basis: 'b1', source: 'RULES', budgetMinutes: 60, preferenceText: '', adjustmentText: null,
    completedMinutes: 10, plannedRemainingMinutes: 30, totalPlannedMinutes: 40, remainingBudgetGapMinutes: 30,
    completedItems: [{ ref: { taskId: 20, stepId: 201 }, taskId: 20, taskTitle: '整理周报', label: '导出本周记录', minutes: 10 }],
    groups: [
      {
        taskId: 20, title: '整理周报', deadlineAt: '2035-06-16T09:00:00Z', plannedMinutes: 10, taskRemainingMinutes: 10,
        plannedStepCount: 1, taskRemainingStepCount: 1, taskCompletedStepCount: 1, taskTotalStepCount: 2,
        partial: false, preferredMatched: false,
        steps: [{ orderIndex: 1, ref: { taskId: 20, stepId: 202 }, label: '发送周报邮件', stepOrder: 2, minutes: 10, estimate: null, estimatedDefaulted: true, deadlineAt: '2035-06-16T09:00:00Z', inProgress: false }]
      },
      {
        taskId: 10, title: 'Redis 缓存重构', deadlineAt: null, plannedMinutes: 20, taskRemainingMinutes: 50,
        plannedStepCount: 1, taskRemainingStepCount: 2, taskCompletedStepCount: 0, taskTotalStepCount: 2,
        partial: true, preferredMatched: false,
        steps: [{ orderIndex: 2, ref: { taskId: 10, stepId: 101 }, label: '编写淘汰策略单测', stepOrder: 1, minutes: 20, estimate: 20, estimatedDefaulted: false, deadlineAt: null, inProgress: false }]
      }
    ],
    flatSteps: [
      { orderIndex: 1, ref: { taskId: 20, stepId: 202 }, label: '发送周报邮件', stepOrder: 2, minutes: 10, estimate: null, estimatedDefaulted: true, deadlineAt: '2035-06-16T09:00:00Z', inProgress: false },
      { orderIndex: 2, ref: { taskId: 10, stepId: 101 }, label: '编写淘汰策略单测', stepOrder: 1, minutes: 20, estimate: 20, estimatedDefaulted: false, deadlineAt: null, inProgress: false }
    ],
    unplanned: [], advices: [], summary: '已安排 2 个步骤，预计 30 分钟。'
  }

  let serverView = {
    date: futureDate, version: 1, zone, budgetMinutes: 60, preferenceText: '',
    tasks, confirmed: baseConfirmed, draft: null, basis: 'b1', aiAvailable: false
  }
  const calls = []
  Object.assign(api, {
    getMe: async () => ({ id: 7, displayName: 'Tester', status: 'ACTIVE', identityMode: 'AUTHENTICATED' }),
    getTodayPlan: async () => serverView,
    generateTodayPlan: async (d, body, key) => {
      calls.push(['generate', body, key])
      serverView = {
        ...serverView, version: 2,
        draft: {
          ...baseConfirmed,
          budgetMinutes: body.budgetMinutes,
          preferenceText: body.preferenceText,
          advices: [{ code: 'PREFERENCE_CONFLICT_BUDGET', level: 'warning', message: '当前 30 分钟预算不足以做完 Redis 缓存重构', suggestions: ['提高预算至 50 分钟'] }]
        }
      }
      return serverView
    },
    adjustTodayPlan: async (d, body, key) => {
      calls.push(['adjust', body, key])
      serverView = {
        ...serverView, version: 3,
        draft: {
          ...baseConfirmed,
          source: 'RULES',
          adjustmentText: body.instruction,
          groups: [baseConfirmed.groups[1], baseConfirmed.groups[0]],
          flatSteps: [baseConfirmed.flatSteps[1], baseConfirmed.flatSteps[0]]
        }
      }
      return serverView
    },
    confirmTodayPlan: async (d, body, key) => {
      calls.push(['confirm', body, key])
      serverView = { ...serverView, version: 4, confirmed: serverView.draft, draft: null }
      return serverView
    },
    setTodayPlanEstimate: async (d, z, body) => {
      calls.push(['estimate', body])
      return serverView
    }
  })

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/focusbuddy/schedule', name: 'focusbuddy-schedule', meta: { accountId: 7 }, component: Schedule },
      { path: '/focusbuddy/tasks/:taskId', component: { render: () => h('p', 'detail') } },
      { path: '/focusbuddy/focus', name: 'focusbuddy-focus', component: { render: () => h('p', 'focus') } }
    ]
  })
  await router.push(`/focusbuddy/schedule?date=${futureDate}&taskIds=10,20`)
  await router.isReady()

  const root = node('root')
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.provide(FOCUS_SESSION, { state: { session: null, pendingStart: false } })
  app.use(router)
  app.mount(root)
  await flush()

  try {
    const initialText = text(root)
    assert.match(initialText, /今日计划/)
    assert.match(initialText, /不会自动覆盖已有计划/)
    assert.match(initialText, /今日已完成进度/)
    assert.match(initialText, /导出本周记录/)
    assert.match(initialText, /今日先做 1\/2 步/)
    // Deadline shown for task 20; omitted for task 10
    const deadlines = findAll(root, el => el.props?.class === 'tp-deadline-muted')
    assert.equal(deadlines.length, 2) // task 20 group header + step 202
    assert.match(text(deadlines[0]), /截止/)
    // Must not render removed timeline / windows / drag-and-drop concepts
    assert.doesNotMatch(initialText, /可用时段|时间轴|工作起止时间/)

    // 1. Duration preset + preference conflict warning in draft
    await btn(root, '30 分钟').props.onClick()
    await btn(root, '重新生成今日计划').props.onClick()
    await flush()
    assert.match(text(root), /当前 30 分钟预算不足以做完 Redis 缓存重构/)
    assert.match(text(root), /确认今日计划/)

    // 2. Natural-language adjust keeps completed progress & requires confirmation
    await btn(root, '把 Redis 放前面').props.onClick()
    await flush()
    assert.match(text(root), /导出本周记录/)
    assert.equal(calls.some(([kind]) => kind === 'adjust'), true)

    await btn(root, '确认今日计划').props.onClick()
    await flush()
    assert.equal(calls.some(([kind]) => kind === 'confirm'), true)
    assert.doesNotMatch(text(root), /放弃草案/)

    // 3. Inline estimate edit sends previousMinutes
    await find(root, el => el.tag === 'button' && el.props['aria-label'] === '修改 发送周报邮件 估时').props.onClick()
    await flush()
    await btn(root, '保存').props.onClick()
    await flush()
    const estCall = calls.find(([kind]) => kind === 'estimate')
    assert.ok(estCall)
    assert.equal(estCall[1].previousMinutes, null)

    // 4. Start focus navigates directly to /focusbuddy/focus with taskId & stepId
    await btn(root, '开始专注').props.onClick()
    await flush()
    assert.equal(router.currentRoute.value.path, '/focusbuddy/focus')
    assert.equal(router.currentRoute.value.query.taskId, '10')
    assert.equal(router.currentRoute.value.query.stepId, '101')
    assert.equal(router.currentRoute.value.query.minutes, '20')
  } finally {
    app.unmount()
    Object.assign(api, originals)
  }
})

test('Schedule.vue reuses Idempotency-Key on transient retry and clears stale draft immediately on date switch', async () => {
  const originals = { ...api }
  const { node, renderer, flush, text, find, btn } = setupDom()
  const dayA = '2035-06-15'
  const dayB = '2035-06-16'
  let resolveDayBRead = null
  let failOnce = true
  const keys = []

  const draftView = {
    date: dayA, version: 1, zone: 'Asia/Shanghai', budgetMinutes: 60, preferenceText: '',
    tasks: [], confirmed: null,
    draft: {
      basis: 'b1', source: 'RULES', budgetMinutes: 60, preferenceText: '', adjustmentText: null,
      completedMinutes: 0, plannedRemainingMinutes: 20, totalPlannedMinutes: 20, remainingBudgetGapMinutes: 40,
      completedItems: [], groups: [], flatSteps: [], unplanned: [], advices: [], summary: 'Day A draft'
    },
    basis: 'b1', aiAvailable: false
  }

  Object.assign(api, {
    getMe: async () => ({ id: 7, displayName: 'Tester', status: 'ACTIVE', identityMode: 'AUTHENTICATED' }),
    getTodayPlan: async d => {
      if (d === dayB) {
        return new Promise(resolve => { resolveDayBRead = () => resolve({ ...draftView, date: dayB, draft: null }) })
      }
      return draftView
    },
    generateTodayPlan: async (d, body, key) => {
      keys.push(key)
      if (failOnce) {
        failOnce = false
        throw new Error('Temporary timeout')
      }
      return { ...draftView, version: 2 }
    }
  })

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/focusbuddy/schedule', name: 'focusbuddy-schedule', meta: { accountId: 7 }, component: Schedule },
      { path: '/focusbuddy/focus', name: 'focusbuddy-focus', component: { render: () => h('p', 'focus') } }
    ]
  })
  await router.push(`/focusbuddy/schedule?date=${dayA}`)
  await router.isReady()
  const root = node('root')
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.provide(FOCUS_SESSION, { state: { session: null, pendingStart: false } })
  app.use(router)
  app.mount(root)
  await flush()

  try {
    assert.match(text(root), /Day A draft/)
    // Retry after transient network failure reuses exact same Idempotency-Key
    await btn(root, '重新生成今日计划').props.onClick()
    await flush()
    await btn(root, '重新生成今日计划').props.onClick()
    await flush()
    assert.equal(keys.length, 2)
    assert.equal(keys[0], keys[1])

    // Subsequent intentional click after success uses a fresh key
    await btn(root, '重新生成今日计划').props.onClick()
    await flush()
    assert.equal(keys.length, 3)
    assert.notEqual(keys[2], keys[1])

    // Switching date clears previous day's draft immediately before Day B GET finishes
    await find(root, el => el.tag === 'button' && el.props['aria-label'] === '后一天').props.onClick()
    await flush()
    assert.doesNotMatch(text(root), /Day A draft/)
    assert.doesNotMatch(text(root), /确认今日计划/)
    resolveDayBRead?.()
    await flush()
    assert.match(text(root), /还没有今日计划/)
  } finally {
    app.unmount()
    Object.assign(api, originals)
  }
})
