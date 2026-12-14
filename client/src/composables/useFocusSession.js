import { inject, onMounted, onBeforeUnmount } from 'vue'
import api from '../api/focusbuddy.js'
import { createFocusSession } from './focusSession.js'

export const FOCUS_SESSION = Symbol('focus-session')

export function useFocusSession() {
  return inject(FOCUS_SESSION, createLiveFocus, true)
}

export function createLiveFocus(accountId) {
  const focus = createFocusSession(api, { accountId, storage: {
    getItem: key => window.sessionStorage.getItem(key),
    setItem: (key, value) => window.sessionStorage.setItem(key, value)
  } })
  let displayTimer
  let readTimer
  const networkChanged = () => {
    focus.setOnline(navigator.onLine)
    if (navigator.onLine) focus.refresh()
  }
  const foreground = () => { if (!document.hidden) focus.refresh({ quiet: true }) }
  onMounted(() => {
    networkChanged()
    // Local ticks only render elapsed time; reconciliation uses read-only HTTP.
    displayTimer = window.setInterval(focus.tick, 1000)
    readTimer = window.setInterval(foreground, 5000)
    window.addEventListener('online', networkChanged)
    window.addEventListener('offline', networkChanged)
    window.addEventListener('focus', foreground)
    document.addEventListener('visibilitychange', foreground)
  })
  onBeforeUnmount(() => {
    window.clearInterval(displayTimer)
    window.clearInterval(readTimer)
    window.removeEventListener('online', networkChanged)
    window.removeEventListener('offline', networkChanged)
    window.removeEventListener('focus', foreground)
    document.removeEventListener('visibilitychange', foreground)
    focus.dispose()
  })
  return focus
}
