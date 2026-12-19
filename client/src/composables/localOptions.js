import { reactive, onBeforeUnmount } from 'vue'

export const LOCAL_OPTIONS = Symbol('local options')
export function localOptions(owner) {
  const prefix = 'focusbuddy:options:v1:' + owner + ':'
  const key = name => name === 'minutes' ? 'focusbuddy:focus-minutes:v1:' + owner : prefix + name
  const defaults = { minutes: 15, sound: false, desktop: false, enter: false, template: [],
    scheduleMode: 'board', scheduleTaskId: null }
  const state = reactive({ ...defaults, limited: false })
  function read(name) {
    try {
      const value = JSON.parse(window.localStorage.getItem(key(name)))
      const valid = name === 'minutes' ? Number.isInteger(value) && value >= 1 && value <= 120
        : name === 'scheduleMode' ? value === 'board' || value === 'list'
        : name === 'scheduleTaskId' ? value === null || (Number.isSafeInteger(value) && value > 0)
        : name === 'template' ? Array.isArray(value) && value.length <= 12 && value.every(row =>
          /^[0-9]{2}:[0-9]{2}:[0-9]{2}$/.test(row?.start) && /^[0-9]{2}:[0-9]{2}:[0-9]{2}$/.test(row.end) && [0, 1, 2].includes(row.days))
          : typeof value === 'boolean'
      state[name] = valid ? value : defaults[name]
    } catch { state.limited = true }
  }
  function save(name, value) {
    state[name] = value
    try { window.localStorage.setItem(key(name), JSON.stringify(value)) }
    catch { state.limited = true }
  }
  const names = Object.keys(defaults)
  names.forEach(read)
  function update(event) {
    for (const name of names) if (!event.key || event.key === key(name)) read(name)
  }
  window.addEventListener('storage', update)
  onBeforeUnmount(() => window.removeEventListener('storage', update))
  return { state, save }
}
