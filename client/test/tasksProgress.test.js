import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick, reactive } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'

registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return {
    format: 'module',
    source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content,
    shortCircuit: true
  }
} })

const TaskProgress = (await import('../src/components/focusbuddy/TaskProgress.vue')).default
const TaskRows = (await import('../src/components/focusbuddy/TaskRows.vue')).default

const node = (tag, text = '') => ({ tag, text, children: [], props: {}, parent: null })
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
const text = el => el.tag === 'comment' ? '' : [el.text, ...el.children.map(text)].join(' ')

test('TaskProgress renders compact counts and hides missing legacy counts', async () => {
  const root = node('div')
  const props = reactive({ completed: 1, total: 4, compact: true })
  const app = renderer.createApp({ render: () => h(TaskProgress, props) })
  app.mount(root)
  await nextTick()
  assert.match(text(root), /已完成 1\/4 步/)

  props.completed = undefined
  props.total = undefined
  await nextTick()
  assert.equal(text(root).trim(), '')

  props.completed = 0
  props.total = 0
  await nextTick()
  assert.equal(text(root).trim(), '')
  app.unmount()
})

test('TaskRows renders completedStepCount and totalStepCount without hiding legacy rows', async () => {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/focusbuddy/tasks', component: { render: () => null } },
      { path: '/focusbuddy/tasks/:taskId', name: 'focusbuddy-task', component: { render: () => null } },
      { path: '/focusbuddy/assistant', name: 'focusbuddy-assistant', component: { render: () => null } },
      { path: '/focusbuddy/schedule', name: 'focusbuddy-schedule', component: { render: () => null } },
      { path: '/focusbuddy/focus', component: { render: () => null } }
    ]
  })
  await router.push('/focusbuddy/tasks')
  await router.isReady()

  const workspace = reactive({
    state: {
      listLoaded: true, busy: '', online: true, orderMode: 'deadline', deadlineOrder: 'asc',
      taskOrderVersion: 0, nextCursor: null,
      items: [
        { id: 1, title: '新格式任务', status: 'IN_PROGRESS', completedStepCount: 1, totalStepCount: 4, createdAt: '2026-12-15T08:00:00Z' },
        { id: 2, title: '旧响应任务', status: 'TODO', createdAt: '2026-12-15T08:00:00Z' }
      ]
    },
    loadTasks: async () => {},
    setSort: async () => {},
    reorder: async () => {}
  })

  const root = node('div')
  const app = renderer.createApp({ render: () => h(RouterView) })
  const mountRows = {
    render: () => h(TaskRows, { workspace, filter: '待推进', wide: true, selectedId: null })
  }
  const container = node('div')
  const rowsApp = renderer.createApp(mountRows)
  rowsApp.use(router)
  rowsApp.mount(container)
  await nextTick()
  const rendered = text(container)
  assert.match(rendered, /新格式任务/)
  assert.match(rendered, /已完成 1\/4 步/)
  assert.match(rendered, /旧响应任务/)
  assert.doesNotMatch(rendered, /0 \/ 0/)
  rowsApp.unmount()
  void app
  void root
})
