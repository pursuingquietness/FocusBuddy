import { createRouter, createWebHistory } from 'vue-router'
import { routes, legacyTaskRedirect, focusBuddyDestination } from './routes.js'
import api, { isTrustedUser } from '../api/focusbuddy.js'
const router = createRouter({ history: createWebHistory(), routes })
router.beforeEach(async to => {
  const redirect = legacyTaskRedirect(to)
  if (redirect) return redirect
  const login = to.name === 'focusbuddy-login'
  if (to.meta.requiresAuth || login) {
    let signedIn = false
    try {
      signedIn = isTrustedUser(await api.getMe({ suppressSessionRedirect: true }))
    } catch { /* Protected routes fail closed when the session cannot be checked. */ }
    if (login && signedIn) return focusBuddyDestination(router, to.query.next)
    if (to.meta.requiresAuth && !signedIn) {
      return { name: 'focusbuddy-login', query: { next: to.fullPath }, replace: true }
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
