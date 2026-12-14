import { onBeforeUnmount, onMounted, watch } from 'vue'
import api from '../api/focusbuddy.js'
import { createScheduleReminders } from './scheduleReminders.js'

export const SCHEDULE_REMINDERS = Symbol('schedule reminders')

export function useScheduleReminders(options) {
  let channel
  let timer
  const reminders = createScheduleReminders(api, () => channel?.postMessage('changed'))
  const poll = () => reminders.setAvailable(navigator.onLine && (!document.hidden || options.sound || options.desktop))
  function foreground() {
    window.clearInterval(timer)
    void poll()
    if (!document.hidden || options.sound || options.desktop) timer = window.setInterval(poll, document.hidden ? 30000 : 10000)
  }
  watch(() => options.sound || options.desktop, foreground)
  onMounted(() => {
    try {
      if (typeof BroadcastChannel === 'function') {
        channel = new BroadcastChannel('focusbuddy-schedule-reminders')
        channel.onmessage = event => { if (event.data === 'changed') void reminders.invalidate() }
      }
    } catch { /* Foreground polling still reconciles changes when broadcast is unavailable. */ }
    void foreground()
    for (const event of ['focus', 'online', 'offline']) window.addEventListener(event, foreground)
    document.addEventListener('visibilitychange', foreground)
  })
  onBeforeUnmount(() => {
    window.clearInterval(timer)
    for (const event of ['focus', 'online', 'offline']) window.removeEventListener(event, foreground)
    document.removeEventListener('visibilitychange', foreground)
    channel?.close()
    reminders.dispose()
  })
  return reminders
}
