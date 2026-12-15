import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import api from '../src/api/focusbuddy.js'
import { DRAFT_SHELF } from '../src/composables/draftShelf.js'

registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return {
    format: 'module',
    source: compileScript(descriptor, { id: url, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } } }).content,
    shortCircuit: true
  }
} })

const Account = (await import('../src/views/focusbuddy/Account.vue')).default

const node = (tag, text = '') => ({
  tag, tagName: tag.toUpperCase(), text, value: '', children: [], props: {}, parent: null,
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
const flush = async () => { for (let i = 0; i < 5; i++) { await new Promise(resolve => setImmediate(resolve)); await nextTick() } }
const text = el => el.tag === 'comment' ? '' : [el.text, ...el.children.map(text)].join(' ')
const find = (el, predicate) => predicate(el) ? el : el.children.map(child => find(child, predicate)).find(Boolean)

test('Account renders separated sections, clear logout notice, and aborts pending read on unmount', async () => {
  const originals = { ...api }
  let signal
  let resolveMe
  api.getMe = async options => {
    signal = options.signal
    return new Promise(resolve => { resolveMe = resolve })
  }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/focusbuddy/account', component: Account },
      { path: '/focusbuddy/login', name: 'focusbuddy-login', component: { render: () => h('p', 'login') } }
    ]
  })
  await router.push('/focusbuddy/account')
  await router.isReady()
  const root = node('root')
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.provide(DRAFT_SHELF, { state: { enabled: false }, configure: async () => true })
  app.use(router)
  app.mount(root)
  await flush()

  assert.equal(signal.aborted, false)
  resolveMe({ id: 7, displayName: 'Tester', identityMode: 'AUTHENTICATED', passwordEnabled: true, wechatBound: false })
  await flush()

  assert.ok(find(root, el => el.props.id === 'account-profile'))
  assert.ok(find(root, el => el.props.id === 'account-security'))
  assert.ok(find(root, el => el.props.id === 'account-logout'))
  assert.match(text(root), /退出成功后将关闭并清除此账号的本机草稿，待核对的提交请求仍保留/)

  app.unmount()
  const slowRouter = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/focusbuddy/account', component: Account },
      { path: '/focusbuddy/login', name: 'focusbuddy-login', component: { render: () => h('p', 'login') } }
    ]
  })
  await slowRouter.push('/focusbuddy/account')
  await slowRouter.isReady()
  const slow = renderer.createApp({ render: () => h(RouterView) })
  slow.provide(DRAFT_SHELF, { state: { enabled: false }, configure: async () => true })
  slow.use(slowRouter)
  api.getMe = async options => {
    signal = options.signal
    return new Promise(() => {})
  }
  const slowRoot = node('root')
  slow.mount(slowRoot)
  await flush()
  assert.equal(signal.aborted, false)
  slow.unmount()
  assert.equal(signal.aborted, true)
  Object.assign(api, originals)
})
