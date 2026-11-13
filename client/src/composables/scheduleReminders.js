import { reactive } from 'vue'

export function createScheduleReminders(api, announceChange = () => {}) {
  const state = reactive({
    available: false, leadMinutes: null, due: null, snoozeOptions: [], busy: false, readFailed: false, error: ''
  })
  const writes = new AbortController()
  let read = null
  let disposed = false

  function cancelRead() {
    const pending = read
    read = null
    pending?.abort()
  }
  function apply(result) {
    if (![0, 5, 10, 15].includes(result?.leadMinutes)) throw new Error('Invalid reminder response')
    state.leadMinutes = result.leadMinutes
    state.due = state.available ? result.due : null
    state.snoozeOptions = result.snoozeOptions
    state.readFailed = false
  }
  async function refresh() {
    if (!state.available || state.busy || read || disposed) return
    const request = new AbortController()
    read = request
    try {
      const result = await api.getScheduleReminders({ signal: request.signal })
      if (read === request) apply(result)
    } catch {
      if (read === request) {
        state.due = null
        state.readFailed = true
      }
    } finally {
      if (read === request) read = null
    }
  }
  function setAvailable(available) {
    state.available = available
    if (available) return refresh()
    cancelRead()
    state.due = null
  }
  function invalidate() {
    cancelRead()
    state.due = null
    return refresh()
  }
  async function mutate(send) {
    if (!state.available || state.busy || disposed) return false
    cancelRead()
    state.busy = true
    state.error = ''
    try {
      const result = await send({ signal: writes.signal })
      if (disposed) return false
      apply(result)
      announceChange()
      return true
    } catch (error) {
      if (!disposed) {
        state.due = null
        state.error = error.response?.status === 409 ? '这条提醒已变化，请核对当前状态。'
          : '提醒操作暂未确认，正在重新核对。'
      }
    } finally {
      state.busy = false
    }
    await refresh()
    return false
  }
  function act(action, minutes) {
    const reminder = state.due
    if (!reminder) return Promise.resolve(false)
    return mutate(options => api.changeScheduleReminder(reminder.id,
      { action, version: reminder.version, ...(action === 'SNOOZE' ? { minutes } : {}) }, options))
  }
  function setLead(minutes) {
    return mutate(options => api.setScheduleReminderLead(minutes, options))
  }
  function changed() {
    announceChange()
    return invalidate()
  }
  function dispose() {
    disposed = true
    cancelRead()
    writes.abort()
    state.due = null
  }
  return { state, refresh, setAvailable, invalidate, act, setLead, changed, dispose }
}
