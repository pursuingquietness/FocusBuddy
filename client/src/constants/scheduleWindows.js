import { scheduleBlockKey, scheduleInstant, scheduleLocalTime } from './scheduleTime.js'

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

function roundedQuarter(now, zone) {
  const wall = scheduleLocalTime(now, zone)
  const round = Math.ceil((Date.parse(wall + 'Z') + now % 1000) / 900000) * 900000
  return new Date(round).toISOString().slice(0, 16)
}

export const PRESET_OPTIONS = [
  { id: 'next', label: '接下来两小时' },
  { id: 'afternoon', label: '下午 14–17' },
  { id: 'evening', label: '晚上 19–21' }
]

export function computePresetWindow(date, zone, preset, now = Date.now()) {
  const option = PRESET_OPTIONS.find(row => row.id === preset)
  if (!option) throw new Error('无效的预设时段。')
  const disabled = reason => ({ ...option, disabled: true, reason, startsAt: null, endsAt: null, rangeText: '' })
  const today = scheduleLocalTime(now, zone).slice(0, 10)
  const rounded = roundedQuarter(now, zone)
  const rolling = preset === 'next' && date === today
  const [start, end] = { next: ['09:00', '11:00'], afternoon: ['14:00', '17:00'], evening: ['19:00', '21:00'] }[preset]
  if (rolling && !rounded.startsWith(date)) return disabled('下一个整刻已到次日，请切换日期。')
  const fixedEnd = rolling ? null : scheduleInstant(date + 'T' + end, zone)
  if (!rolling && date === today && (now >= Date.parse(fixedEnd) || rounded >= date + 'T' + end)) {
    return disabled('该预设时段已过')
  }
  const partial = !rolling && date === today && rounded > date + 'T' + start
  const startsAt = scheduleInstant(rolling || partial ? rounded : date + 'T' + start, zone)
  const endsAt = fixedEnd ?? new Date(Date.parse(startsAt) + 7200000).toISOString()
  const localEnd = scheduleLocalTime(endsAt, zone)
  return { ...option, startsAt, endsAt, disabled: false, partial, crossMidnight: !localEnd.startsWith(date),
    rangeText: scheduleLocalTime(startsAt, zone).slice(11, 16) + '–' + localEnd.slice(11, 16) }
}

export function suggestWindow(date, zone, existing, preset = 'next', now = Date.now()) {
  const today = scheduleLocalTime(now, zone).slice(0, 10)
  const floor = preset === 'afternoon' ? '14:00' : preset === 'evening' ? '19:00' : '09:00'
  const rounded = roundedQuarter(now, zone)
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

const byStart = (a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt)
const overlapsSlot = (a, b) => Date.parse(a.startsAt) < Date.parse(b.endsAt) && Date.parse(b.startsAt) < Date.parse(a.endsAt)
const interval = ({ startsAt, endsAt }) => ({ startsAt, endsAt })
const customSource = slot => ({ id: 'custom:' + crypto.randomUUID(), kind: 'custom', ...interval(slot) })

export function mergeWindowSources(sources, date, zone) {
  const segments = []
  const ids = new Set()
  for (const source of [...sources].sort(byStart)) {
    checkWindows([source], date, zone)
    const { id, kind, preset, endsAt } = source
    if (!id || ids.has(id) || (kind !== 'custom' && !(kind === 'preset' && id === 'preset:' + preset
      && PRESET_OPTIONS.some(option => option.id === preset)))) throw new Error('无效的时段来源。')
    ids.add(id)
    let current = segments.at(-1)
    if (!current || !overlapsSlot(current, source)) {
      current = { id, ...interval(source), sourceIds: [], presets: [], isCustom: false }
      segments.push(current)
    } else if (Date.parse(endsAt) > Date.parse(current.endsAt)) {
      current.endsAt = endsAt
    }
    current.sourceIds.push(id)
    if (kind === 'preset') current.presets.push(preset)
    else current.isCustom = true
  }
  return { windows: checkWindows(segments.map(interval), date, zone), segments }
}

function mergedState(sources, date, zone) {
  return { sources, ...mergeWindowSources(sources, date, zone) }
}

export function togglePresetSource(sources, presetInfo, date, zone) {
  const id = 'preset:' + presetInfo.id
  const rest = sources.filter(source => source.id !== id)
  if (rest.length === sources.length) {
    if (presetInfo.disabled) throw new Error(presetInfo.reason)
    rest.push({ id, kind: 'preset', preset: presetInfo.id, ...interval(presetInfo) })
  }
  return mergedState(rest, date, zone)
}

export function previewCustomOverlap(sources, slot, date, zone, ignoreSourceIds = []) {
  checkWindows([slot], date, zone)
  const rest = sources.filter(source => !ignoreSourceIds.includes(source.id))
  const overlaps = mergeWindowSources(rest, date, zone).segments.filter(segment => overlapsSlot(segment, slot))
  return { overlaps, affectedPresets: overlaps.flatMap(segment => segment.presets),
    merged: mergeWindowSources([...rest, customSource(slot)], date, zone) }
}

export function addCustomSource(sources, slot, date, zone) {
  return mergedState([...sources, customSource(slot)], date, zone)
}

function replaceSegment(sources, segment, replacements, date, zone) {
  const removed = new Set(segment.sourceIds)
  const affectedPresets = sources.filter(row => removed.has(row.id) && row.kind === 'preset').map(row => row.preset)
  const rest = sources.filter(row => !removed.has(row.id))
  return { ...mergedState([...rest, ...replacements], date, zone), affectedPresets }
}

export function editMergedSegment(sources, segment, nextSlot, date, zone) {
  return replaceSegment(sources, segment, [customSource(nextSlot)], date, zone)
}

export function removeMergedSegment(sources, segment, date, zone) {
  return replaceSegment(sources, segment, [], date, zone)
}

export function findDisplacedBlocks(nextWindows, blocks, carryovers = []) {
  const ignored = new Set(carryovers.map(scheduleBlockKey))
  return blocks.filter(block => !ignored.has(scheduleBlockKey(block)) && !nextWindows.some(slot =>
    Date.parse(slot.startsAt) <= Date.parse(block.startsAt) && Date.parse(block.endsAt) <= Date.parse(slot.endsAt)))
}

export function windowFingerprint(slots) {
  return slots.map(({ startsAt, endsAt }) => new Date(startsAt).toISOString() + '|' + new Date(endsAt).toISOString()).sort().join(',')
}

const storageKey = (accountId, date, zone) => 'focusbuddy:window-sources:v1:' + (accountId ?? 'anon') + ':' + date + ':' + zone

export function loadWindowSources(storage, accountId, date, zone, serverWindows) {
  try {
    const stored = JSON.parse(storage.getItem(storageKey(accountId, date, zone)))
    const fingerprint = windowFingerprint(serverWindows)
    if (stored?.fingerprint === fingerprint && Array.isArray(stored.sources)
      && windowFingerprint(mergeWindowSources(stored.sources, date, zone).windows) === fingerprint) return stored.sources
  } catch {
    // Storage is optional. Invalid cached sources cannot override the server.
  }
  return serverWindows.map(customSource)
}

export function saveWindowSources(storage, accountId, date, zone, sources, mergedWindows) {
  try {
    storage.setItem(storageKey(accountId, date, zone), JSON.stringify({ sources, fingerprint: windowFingerprint(mergedWindows) }))
    return true
  } catch {
    return false
  }
}

export function formatDurationZh(totalMinutes) {
  const hours = Math.floor(totalMinutes / 60), minutes = totalMinutes % 60
  return (hours ? hours + '小时' : '') + (minutes || !hours ? minutes + '分钟' : '')
}

export function totalWindowMinutes(slots) {
  return slots.reduce((sum, slot) => sum + Date.parse(slot.endsAt) - Date.parse(slot.startsAt), 0) / 60000
}

export function computeRemainingAvailableMinutes(windows, workingBlocks, lockedKeys, carryovers = [], now = Date.now()) {
  const busy = [...workingBlocks.filter(block => lockedKeys.has(scheduleBlockKey(block))), ...carryovers].sort(byStart)
  let free = 0
  for (const slot of windows) {
    let cursor = Math.max(now, Date.parse(slot.startsAt))
    const end = Date.parse(slot.endsAt)
    for (const block of busy) {
      const start = Date.parse(block.startsAt)
      if (start >= end || cursor >= end) break
      free += Math.max(0, start - cursor)
      cursor = Math.max(cursor, Date.parse(block.endsAt))
    }
    free += Math.max(0, end - cursor)
  }
  return Math.floor(free / 60000)
}

export function findPrimaryFocusBlock(confirmed, carryovers, items, now, date, zone, hasActiveSession) {
  if (hasActiveSession || date < scheduleLocalTime(now, zone).slice(0, 10)) return null
  const active = carryovers.filter(block => Date.parse(block.startsAt) <= now)
  const first = [...confirmed, ...active].sort(byStart).find(block => Date.parse(block.endsAt) > now && blockFocus(block, items))
  return first ? scheduleBlockKey(first) : null
}
