import { createRouter, createWebHistory } from 'vue-router'
import { routes, accessFailure, legacyTaskRedirect, focusBuddyDestination } from './routes.js'
import api, { isTrustedUser } from '../api/focusbuddy.js'
const router = createRouter({ history: createWebHistory(), routes })
router.beforeEach(async to => {
  const redirect = legacyTaskRedirect(to)
  if (redirect) return redirect
  const login = to.name === 'focusbuddy-login'
  if (to.meta.requiresAuth || login) {
    try {
      const user = await api.getMe({ suppressSessionRedirect: true })
      if (!isTrustedUser(user)) return accessFailure(403, to.fullPath)
      to.meta.accountId = user.id
      if (login) return focusBuddyDestination(router, to.query.next)
    } catch (error) {
      const status = error.response?.status
      if (!login || status !== 401) return accessFailure(status, login ? focusBuddyDestination(router, to.query.next) : to.fullPath)
    }
  }
  if (to.meta.title) document.title = to.meta.title
})
window.addEventListener('focusbuddy-session-expired', () => {
  const from = router.currentRoute.value
  if (from.meta.requiresAuth) {
    router.replace({ name: 'focusbuddy-login', query: { next: from.fullPath } })
  }
})
export default router
