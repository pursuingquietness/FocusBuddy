import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createMemoryHistory, createRouter } from 'vue-router'
import { routes, accessFailure, legacyTaskRedirect, focusBuddyDestination } from '../src/router/routes.js'
const router = createRouter({ history: createMemoryHistory(), routes })
test('login return only accepts known protected FocusBuddy destinations', () => {
  const allowed = '/focusbuddy/history?taskId=70#feedback'
  assert.equal(focusBuddyDestination(router, allowed), allowed)
  assert.equal(router.resolve('/focusbuddy/login').meta.requiresAuth, undefined)
  assert.equal(router.resolve('/focusbuddy/account').meta.requiresAuth, true)
  for (const input of ['//foreign.test', 'https://foreign.test/focusbuddy', '/focusbuddy/unknown',
    '/focusbuddy/login', '/focusbuddy\\evil.test', ['/focusbuddy/history']]) {
    assert.equal(focusBuddyDestination(router, input), '/focusbuddy')
  }
})
test('one layout owns the six formal pages and real task detail', () => {
  for (const path of ['/focusbuddy', '/focusbuddy/assistant', '/focusbuddy/tasks', '/focusbuddy/focus', '/focusbuddy/history', '/focusbuddy/settings', '/focusbuddy/tasks/70']) {
    assert.equal(router.resolve(path).matched[0].name, 'focusbuddy')
  }
  assert.equal(router.resolve('/focusbuddy/tasks/70').name, 'focusbuddy-task')
  assert.equal(routes.find(route => route.path === '/').redirect({query: {}, hash: ''}).path, '/focusbuddy')
})
test('legacy task links preserve task identity, remaining query and hash', () => {
  const redirect = legacyTaskRedirect({ path: '/focusbuddy', query: { taskId: '70', from: 'bookmark' }, hash: '#steps' })
  assert.equal(router.resolve(redirect).fullPath, '/focusbuddy/tasks/70?from=bookmark#steps')
  assert.equal(redirect.replace, true)
  assert.equal(legacyTaskRedirect({ path: '/focusbuddy/assistant', query: {}, hash: '' }), undefined)
})
test('empty and repeated task IDs lead to an explicit invalid detail, never choose a user record', () => {
  for (const id of ['', null, ['70', '80']]) {
    const redirect = legacyTaskRedirect({ path: '/focusbuddy', query: { taskId: id }, hash: '' })
    assert.equal(redirect.params.taskId, 'invalid')
  }
})
test('settings resolves to the existing settings page, not the unknown-route fallback', () => {
  const matched = router.resolve('/focusbuddy/settings').matched.at(-1)
  assert.equal(matched.path, '/focusbuddy/settings')
  assert.equal(matched.meta.previewLabel, '偏好设置')
  assert.notEqual(matched.meta.demo, true)
})

test('removed preview and preferences paths use only the generic unknown-route rule', () => {
  assert.equal(router.getRoutes().some(route => route.path.includes('ui-preview')), false)
  for (const path of ['/focusbuddy/ui-preview', '/focusbuddy/ui-preview/assistant', '/focusbuddy/ui-preview/tasks/70', '/focusbuddy/ui-preview/settings', '/focusbuddy/preferences', '/unknown-page']) {
    const matched = router.resolve(path).matched.at(-1)
    assert.equal(matched.path, '/:pathMatch(.*)*', path)
    assert.equal(matched.redirect, '/focusbuddy')
  }
})

test('legacy task links accepted by Vue Router keep trailing slash and case compatibility', () => {
  for (const path of ['/focusbuddy/', '/FocusBuddy']) {
    const to = router.resolve({ path, query: { taskId: '70' } })
    assert.equal(to.matched.at(-1).name, 'focusbuddy-workspace')
    assert.equal(legacyTaskRedirect(to)?.params.taskId, '70')
  }
})


test('workspace, task list and focus are formal pages, not resettable demos', () => {
  for (const path of ['/focusbuddy', '/focusbuddy/tasks', '/focusbuddy/focus', '/focusbuddy/history']) {
    assert.notEqual(router.resolve(path).meta.demo, true)
  }
})

test('history has a named real route for original task and evidence deep links', () => {
  const target = router.resolve({ name: 'focusbuddy-history', query: { taskId: '70', eventId: '9223372036854775807' } })
  assert.equal(target.fullPath, '/focusbuddy/history?taskId=70&eventId=9223372036854775807')
  assert.notEqual(target.meta.demo, true)
})

test('only a missing session sends a protected route to login', () => {
  const next = '/focusbuddy/focus'
  assert.equal(accessFailure(401, next).name, 'focusbuddy-login')
  assert.equal(accessFailure(403, next).query.reason, 'forbidden')
  for (const status of [undefined, 502]) {
    assert.equal(accessFailure(status, next).name, 'focusbuddy-access')
    assert.equal(accessFailure(status, next).query.next, next)
  }
})
