const conversationHome = () => import('../views/focusbuddy/Assistant.vue')
const base = '/focusbuddy'
export function legacyTaskRedirect(to) {
  if (to.path.replace(/\/+$/, '').toLowerCase() !== base || !Object.hasOwn(to.query, 'taskId')) return undefined
  const { taskId, ...query } = to.query
  const id = typeof taskId === 'string' && taskId ? taskId : 'invalid'
  return { name: 'focusbuddy-task', params: { taskId: id }, query, hash: to.hash, replace: true }
}
export function accessFailure(status, next) {
  if (status === 401) return { name: 'focusbuddy-login', query: { next }, replace: true }
  return { name: 'focusbuddy-access', query: { next, reason: status === 403 ? 'forbidden' : 'unavailable' }, replace: true }
}
export const routes = [
  { path: base + '/access', name: 'focusbuddy-access', component: () => import('../views/focusbuddy/Access.vue'), meta: { title: '验证登录状态 - FocusBuddy' } },
  { path: '/', redirect: to => ({ path: base, query: to.query, hash: to.hash }) },
  { path: base + '/login', name: 'focusbuddy-login', component: () => import('../views/focusbuddy/Login.vue'), meta: { title: '登录 - FocusBuddy' } },
  { path: base, name: 'focusbuddy', meta: { requiresAuth: true }, component: () => import('../layouts/FocusBuddyLayout.vue'), children: [
    { path: '', name: 'focusbuddy-workspace', component: conversationHome, meta: { previewLabel: '首页', title: '首页 - FocusBuddy', conversationHome: true } },
    { path: 'assistant', name: 'focusbuddy-assistant', component: conversationHome, meta: { previewLabel: '首页', title: '首页 - FocusBuddy', conversationHome: true } },
    { path: 'tasks', name: 'focusbuddy-tasks', component: () => import('../views/focusbuddy/Tasks.vue'), meta: { previewLabel: '我的任务', title: '我的任务 - FocusBuddy' } },
    { path: 'tasks/:taskId', name: 'focusbuddy-task', component: () => import('../views/focusbuddy/TaskDetail.vue'), meta: { previewLabel: '我的任务', title: '任务详情 - FocusBuddy' } },
    { path: 'schedule', name: 'focusbuddy-schedule', component: () => import('../views/focusbuddy/Schedule.vue'), meta: { previewLabel: '今日计划', title: '今日计划 - FocusBuddy' } },
    { path: 'focus', component: () => import('../views/focusbuddy/Focus.vue'), meta: { previewLabel: '专注模式', title: '专注模式 - FocusBuddy' } },
    { path: 'history', name: 'focusbuddy-history', component: () => import('../views/focusbuddy/History.vue'), meta: { previewLabel: '历史记录', title: '历史记录 - FocusBuddy' } },
    { path: 'settings', component: () => import('../views/focusbuddy/Preferences.vue'), meta: { previewLabel: '偏好设置', title: '偏好设置 - FocusBuddy' } },
    { path: 'account', component: () => import('../views/focusbuddy/Account.vue'), meta: { previewLabel: '我的账户', title: '我的账户 - FocusBuddy' } }
  ] },
  { path: '/:pathMatch(.*)*', redirect: base }
]

export function focusBuddyDestination(router, next) {
  if (typeof next !== 'string' || !next.toLowerCase().startsWith(base) || /[\\\u0000-\u001f]/.test(next)) return base
  const target = router.resolve(next)
  return target.meta.requiresAuth ? target.fullPath : base
}
