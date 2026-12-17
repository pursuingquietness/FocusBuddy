import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, defineComponent, h, inject, nextTick } from 'vue'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'
import api from '../src/api/focusbuddy.js'
import { DEFAULT_ICP_RECORD, ICP_RECORD_URL, icpRecord, resolveIcpRecord } from '../src/constants/focusbuddy.js'

registerHooks({ load(url, context, next) {
  if (!url.endsWith('.vue')) return next(url, context)
  const { descriptor } = parse(fs.readFileSync(new URL(url), 'utf8'), { filename: url })
  return {
    format: 'module',
    source: compileScript(descriptor, {
      id: url,
      inlineTemplate: true,
      templateOptions: { compilerOptions: { hoistStatic: false } }
    }).content,
    shortCircuit: true
  }
} })

const IcpFooter = (await import('../src/components/focusbuddy/IcpFooter.vue')).default
const AuthLayout = (await import('../src/components/focusbuddy/AuthLayout.vue')).default
const FocusBuddyLayout = (await import('../src/layouts/FocusBuddyLayout.vue')).default

const node = (tag, text = '') => ({
  tag, tagName: tag.toUpperCase(), text, children: [], props: {}, parent: null,
  focus() {}, scrollTo() {}, querySelector() { return null }, querySelectorAll() { return [] }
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

const text = el => el.tag === 'comment' ? '' : [el.text, ...el.children.map(text)].join(' ').replace(/\s+/g, ' ').trim()
const find = (el, predicate) => predicate(el) ? el : el.children.map(child => find(child, predicate)).find(Boolean)
const flush = async () => { for (let i = 0; i < 6; i++) { await new Promise(resolve => setImmediate(resolve)); await nextTick() } }

function createMemoryStorage() {
  const store = new Map()
  return {
    get length() { return store.size },
    key: i => [...store.keys()][i] ?? null,
    getItem: k => store.has(k) ? store.get(k) : null,
    setItem: (k, v) => { store.set(k, String(v)) },
    removeItem: k => { store.delete(k) }
  }
}

test('resolveIcpRecord defaults to the built-in ICP record and supports env overrides or blank hiding', () => {
  assert.equal(DEFAULT_ICP_RECORD, '沪ICP备2026069627号')
  assert.equal(ICP_RECORD_URL, 'https://beian.miit.gov.cn/')
  assert.equal(resolveIcpRecord(undefined), DEFAULT_ICP_RECORD)
  assert.equal(resolveIcpRecord({}), DEFAULT_ICP_RECORD)
  assert.equal(resolveIcpRecord({ VITE_FOCUSBUDDY_ICP_RECORD: undefined }), DEFAULT_ICP_RECORD)
  assert.equal(resolveIcpRecord({ VITE_FOCUSBUDDY_ICP_RECORD: '  京ICP备12345678号  ' }), '京ICP备12345678号')
  assert.equal(resolveIcpRecord({ VITE_FOCUSBUDDY_ICP_RECORD: '' }), '')
  assert.equal(resolveIcpRecord({ VITE_FOCUSBUDDY_ICP_RECORD: '   \t\n ' }), '')
  assert.equal(resolveIcpRecord({ VITE_FOCUSBUDDY_ICP_RECORD: null }), '')
  assert.equal(icpRecord, DEFAULT_ICP_RECORD)
})

test('IcpFooter renders accessible external MIIT link by default and hides when blank', () => {
  const root = node('root')
  const app = renderer.createApp({ render: () => h(IcpFooter) })
  app.mount(root)
  const footer = find(root, el => el.tag === 'footer')
  assert.ok(footer)
  assert.match(footer.props.class, /\bfb-icp-footer\b/)
  const link = find(footer, el => el.tag === 'a')
  assert.ok(link)
  assert.equal(text(link), '沪ICP备2026069627号')
  assert.equal(link.props.href, 'https://beian.miit.gov.cn/')
  assert.equal(link.props.target, '_blank')
  assert.equal(link.props.rel, 'noopener noreferrer')
  app.unmount()

  for (const blank of ['', '   ']) {
    const emptyRoot = node('root')
    const hiddenApp = renderer.createApp({ render: () => h(IcpFooter, { record: blank }) })
    hiddenApp.mount(emptyRoot)
    assert.equal(find(emptyRoot, el => el.tag === 'footer'), undefined)
    hiddenApp.unmount()
  }
})

test('AuthLayout places IcpFooter outside main.fb-login inside .fb-auth-shell', () => {
  const root = node('root')
  const app = renderer.createApp({ render: () => h(AuthLayout, null, { default: () => h('section', { class: 'fb-auth-card' }, 'login') }) })
  app.mount(root)
  const shell = find(root, el => el.tag === 'div' && el.props.class === 'fb-auth-shell')
  assert.ok(shell)
  const main = find(shell, el => el.tag === 'main' && el.props.class === 'fb-login')
  const footer = find(shell, el => el.tag === 'footer' && el.props.class === 'fb-icp-footer')
  assert.ok(main && footer)
  assert.equal(find(main, el => el.tag === 'footer'), undefined)
  assert.equal(find(footer, el => el.tag === 'a')?.props.href, 'https://beian.miit.gov.cn/')
  app.unmount()
})

test('FocusBuddyLayout renders IcpFooter at bottom of .fb-page-scroll and hides it in focus immersive mode', async () => {
  const originals = {
    api: { ...api },
    document: globalThis.document,
    window: globalThis.window,
    localStorage: globalThis.localStorage,
    navigator: Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  }
  const storage = createMemoryStorage()
  const doc = {
    title: '',
    hidden: false,
    activeElement: null,
    getElementById: () => null,
    addEventListener() {},
    removeEventListener() {}
  }
  globalThis.document = doc
  globalThis.localStorage = storage
  globalThis.window = {
    innerWidth: 1280,
    localStorage: storage,
    sessionStorage: createMemoryStorage(),
    setInterval: () => 1,
    clearInterval() {},
    addEventListener() {},
    removeEventListener() {}
  }
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } })
  Object.assign(api, {
    getMe: async () => ({ id: 7, displayName: 'A' }),
    getActiveSession: async () => null,
    getSchedule: async () => ({ zone: 'UTC', confirmed: [], carryovers: [] })
  })

  let immersiveHandle = null
  const ChildStub = defineComponent({
    setup() {
      immersiveHandle = inject('focusImmersive')
      return () => h('div', { class: 'fp-page' }, 'child')
    }
  })

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      {
        path: '/focusbuddy',
        component: FocusBuddyLayout,
        meta: { requiresAuth: true, accountId: 7 },
        children: [
          { path: '', name: 'focusbuddy-workspace', component: ChildStub, meta: { title: '首页 - FocusBuddy', conversationHome: true } },
          { path: 'focus', name: 'focusbuddy-focus', component: ChildStub, meta: { title: '专注模式 - FocusBuddy' } }
        ]
      }
    ]
  })
  await router.push('/focusbuddy')
  await router.isReady()

  const root = node('root')
  const app = renderer.createApp({ render: () => h(RouterView) })
  app.use(router)
  app.mount(root)
  try {
    await flush()
    const scrollBox = find(root, el => el.tag === 'div' && el.props.class === 'fb-page-scroll')
    assert.ok(scrollBox)
    const footerHome = find(scrollBox, el => el.tag === 'footer' && el.props.class === 'fb-icp-footer')
    assert.ok(footerHome)
    assert.equal(text(find(footerHome, el => el.tag === 'a')), '沪ICP备2026069627号')

    await router.push('/focusbuddy/focus')
    await flush()
    assert.ok(find(scrollBox, el => el.tag === 'footer' && el.props.class === 'fb-icp-footer'))

    assert.ok(immersiveHandle)
    immersiveHandle.active = true
    await flush()
    assert.equal(find(scrollBox, el => el.tag === 'footer' && el.props.class === 'fb-icp-footer'), undefined)

    immersiveHandle.active = false
    await flush()
    assert.ok(find(scrollBox, el => el.tag === 'footer' && el.props.class === 'fb-icp-footer'))
  } finally {
    app.unmount()
    Object.assign(api, originals.api)
    globalThis.document = originals.document
    globalThis.window = originals.window
    globalThis.localStorage = originals.localStorage
    if (originals.navigator) Object.defineProperty(globalThis, 'navigator', originals.navigator)
  }
})
