import { watch, onBeforeUnmount, ref } from 'vue'

export async function playTone() {
  const audio = new AudioContext()
  try {
    if (audio.state !== 'running') throw new Error('audio blocked')
    const tone = audio.createOscillator(), gain = audio.createGain()
    tone.frequency.value = 660
    gain.gain.value = 0.09
    gain.gain.exponentialRampToValueAtTime(0.001, audio.currentTime + 0.45)
    tone.connect(gain).connect(audio.destination)
    tone.start()
    tone.stop(audio.currentTime + 0.45)
    await new Promise(resolve => { tone.onended = resolve })
  } finally { await audio.close() }
}

export function claimAlert(storage, owner, id, now = Date.now()) {
  const key = 'focusbuddy:alerts:v1:' + owner
  const recent = JSON.parse(storage.getItem(key) || '{}')
  if (recent[id]) return false
  for (const name in recent) if (recent[name] < now - 7 * 86400000) delete recent[name]
  recent[id] = now
  storage.setItem(key, JSON.stringify(recent))
  return true
}

export function useAlerts(account, options, focus, reminders, router) {
  const timer = focus.state
  const notice = ref('')
  let disposed = false
  const open = new Set()
  const fallback = () => { notice.value = '外部提醒不可用，请查看站内提示。' }
  async function alert(id, text, path) {
    if (!navigator.onLine || !(options.sound || options.desktop)) return
    if (!navigator.locks) return fallback()
    try {
      await navigator.locks.request('focusbuddy:alerts:' + account, async () => {
        if (disposed || timer.user?.id !== account || !navigator.onLine || !claimAlert(localStorage, account, id)) return
        if (options.desktop) {
          if (globalThis.Notification?.permission === 'granted') {
            try {
              const note = new Notification('FocusBuddy', { body: text, tag: id })
              open.add(note)
              note.onclose = () => open.delete(note)
              note.onerror = fallback
              note.onclick = () => { window.focus(); note.close(); if (!disposed) router.push(path) }
            } catch { fallback() }
          } else fallback()
        }
        if (options.sound) await playTone()
      })
    } catch { fallback() }
  }
  watch(() => timer.atDeadline && timer.synchronized && !timer.busy, due => {
    if (due && timer.online) void focus.refresh({ quiet: true })
  })
  watch(() => timer.session, (session, old) => {
    if (session?.status !== 'ENDED' || session.endReason !== 'EXPIRED' || old?.id !== session.id
        || !['RUNNING', 'PAUSED'].includes(old.status)) return
    notice.value = '专注已自然到期。'
    void alert('focus-' + session.id, '专注时间已到。', '/focusbuddy/focus')
  })
  watch([() => reminders.state.due, () => timer.user?.id], ([due, owner]) => {
    if (owner !== account || !Number.isSafeInteger(due?.id) || !Number.isSafeInteger(due.version)) return
    void alert('schedule-' + due.id + '-' + due.version, '有一项日程提醒。', '/focusbuddy/schedule')
  })
  onBeforeUnmount(() => {
    disposed = true
    for (const note of open) note.close()
  })
  return notice
}
