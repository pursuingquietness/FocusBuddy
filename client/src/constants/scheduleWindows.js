import { scheduleInstant, scheduleLocalTime } from './scheduleTime.js'

const day = 86400000
function shift(date, days) {
  return new Date(Date.parse(date + 'T00:00:00Z') + days * day).toISOString().slice(0, 10)
}

export function checkWindows(slots, date, zone) {
  if (slots.length > 12) throw new Error('每天最多 12 个时段。')
  const sorted = [...slots].sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt))
  for (const [i, slot] of sorted.entries()) {
    const start = Date.parse(slot.startsAt), end = Date.parse(slot.endsAt)
    if (!(end > start) || end - start > day || !scheduleLocalTime(start, zone).startsWith(date)
      || scheduleLocalTime(end, zone) > shift(date, 2) + 'T00:00:00') {
      throw new Error('时段须从所选日开始，结束晚于开始，实际时长最多 24 小时。')
    }
    if (i && Date.parse(sorted[i - 1].endsAt) > start) throw new Error('可用时段不能重叠，请调整后再试。')
  }
  return sorted
}

export function suggestWindow(date, zone, existing, preset = 'next', now = Date.now()) {
  const today = scheduleLocalTime(now, zone).slice(0, 10)
  const floor = preset === 'afternoon' ? '14:00' : preset === 'evening' ? '19:00' : '09:00'
  const wall = scheduleLocalTime(now, zone)
  const round = Math.ceil((Date.parse(wall + 'Z') + now % 1000) / 900000) * 900000
  const rounded = new Date(round).toISOString().slice(0, 16)
  if (date === today && !rounded.startsWith(date)) throw new Error('下一个整刻已到次日，请保存当前编辑后切换日期。')
  const start = date === today && preset === 'next' ? rounded : date + 'T' + floor
  const latest = Math.max(Date.parse(scheduleInstant(start, zone)),
    date === today ? Date.parse(scheduleInstant(rounded, zone)) : -Infinity,
    ...existing.map(slot => Date.parse(slot.endsAt)))
  if (!scheduleLocalTime(latest, zone).startsWith(date)) throw new Error('当日已无后续时段，请切换日期。')
  let end = latest + 7200000
  if (preset !== 'next') {
    end = Date.parse(scheduleInstant(date + (preset === 'afternoon' ? 'T17:00' : 'T21:00'), zone))
    if (end <= latest) throw new Error('该预设已无空余时间，请调整时段或选择其他日期。')
  }
  return { starts: scheduleLocalTime(latest, zone), ends: scheduleLocalTime(end, zone) }
}

export function makeTemplate(slots, date, zone) {
  return slots.map(slot => {
    const end = scheduleLocalTime(slot.endsAt, zone)
    return { start: scheduleLocalTime(slot.startsAt, zone).slice(11), end: end.slice(11),
      days: end.startsWith(date) ? 0 : end.startsWith(shift(date, 1)) ? 1 : 2 }
  })
}

export function previewTemplate(template, date) {
  return template.map(row => ({ starts: date + 'T' + row.start, ends: shift(date, row.days) + 'T' + row.end }))
}

export function scheduleItems(tasks) {
  return tasks.flatMap(({ task, steps }) => [task, ...steps.map(step => ({
    ...step, eligible: task.eligible && step.eligible, label: task.label + ' · ' + step.label
  }))])
}

export function blockFocus(block, items) {
  if (!block.ref || !items.some(item => item.eligible && item.ref.taskId === block.ref.taskId
    && (item.ref.stepId ?? null) === (block.ref.stepId ?? null))) return null
  const minutes = Math.ceil((Date.parse(block.endsAt) - Date.parse(block.startsAt)) / 60000)
  if (!(minutes > 0)) return null
  return { path: '/focusbuddy/focus', query: { taskId: String(block.ref.taskId),
    stepId: block.ref.stepId == null ? undefined : String(block.ref.stepId), minutes: String(minutes) } }
}
