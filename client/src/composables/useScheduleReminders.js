import { onBeforeUnmount, onMounted } from 'vue'
import api from '../api/focusbuddy.js'
import { createScheduleReminders } from './scheduleReminders.js'

export const SCHEDULE_REMINDERS = Symbol('schedule reminders')

export function useScheduleReminders() {
  let channel
  let timer
  const reminders = createScheduleReminders(api, () => channel?.postMessage('changed'))
  const foreground = () => reminders.setAvailable(!document.hidden && navigator.onLine)
  onMounted(() => {
    try {
      if (typeof BroadcastChannel === 'function') {
        channel = new BroadcastChannel('focusbuddy-schedule-reminders')
        channel.onmessage = event => { if (event.data === 'changed') void reminders.invalidate() }
      }
    } catch { /* Foreground polling still reconciles changes when broadcast is unavailable. */ }
    void foreground()
    timer = window.setInterval(foreground, 10000)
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
