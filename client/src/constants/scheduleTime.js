const formatters = new Map()

export function scheduleLocalTime(instant, zone) {
  if (!formatters.has(zone)) {
    formatters.set(zone, new Intl.DateTimeFormat('en-CA', {
      timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit',
      hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'
    }))
  }
  const parts = Object.fromEntries(formatters.get(zone).formatToParts(new Date(instant)).map(part => [part.type, part.value]))
  return `${parts.year.padStart(4, '0')}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}:${parts.second}`
}

export function scheduleInstant(local, zone) {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2})?$/.test(local)) throw new Error('请填写完整的日期和时间。')
  const wall = local.length === 16 ? local + ':00' : local
  const target = Date.parse(wall + 'Z')
  if (!Number.isFinite(target)) throw new Error('请填写有效的时间。')
  // Compare the offsets on both sides of a potential daylight-saving transition.
  const candidates = new Set()
  for (const day of [-1, 0, 1]) {
    const probe = target + day * 86400000
    const offset = Date.parse(scheduleLocalTime(probe, zone) + 'Z') - probe
    const actual = target - offset
    if (scheduleLocalTime(actual, zone) === wall) candidates.add(new Date(actual).toISOString())
  }
  if (candidates.size !== 1) throw new Error('该当地时间因时区切换不存在或重复，请另选时间。')
  return [...candidates][0]
}

export function scheduleBlockKey(block) {
  return `${block.ref?.taskId ?? 'break'}/${block.ref?.stepId ?? ''}/${Date.parse(block.startsAt)}/${Date.parse(block.endsAt)}`
}

export function scheduleDiff(before, after) {
  const beforeKeys = new Set(before.map(scheduleBlockKey))
  const afterKeys = new Set(after.map(scheduleBlockKey))
  return { removed: before.filter(block => !afterKeys.has(scheduleBlockKey(block))),
    added: after.filter(block => !beforeKeys.has(scheduleBlockKey(block))) }
}

export function moveFeedbackBlock(block, target, startsAt) {
  if (!target || block?.ref?.taskId !== target.taskId || block.ref.stepId !== target.stepId) {
    throw new Error('仅可移动本次补排的时间块。')
  }
  const duration = Date.parse(block.endsAt) - Date.parse(block.startsAt)
  const endsAt = new Date(Date.parse(startsAt) + duration).toISOString()
  return { ...block, startsAt, endsAt, manual: true }
}
