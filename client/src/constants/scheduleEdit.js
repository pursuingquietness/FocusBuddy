import { scheduleBlockKey, scheduleInstant, scheduleLocalTime } from './scheduleTime.js'

const minute = 60000
const start = row => Date.parse(row.startsAt)
const end = row => Date.parse(row.endsAt)
const iso = ms => new Date(ms).toISOString()
const same = (a, b) => a?.taskId === b?.taskId && (a?.stepId ?? null) === (b?.stepId ?? null)
const itemFor = (ref, ctx) => ctx.catalog?.find(item => same(item.ref, ref))
const nowMs = ctx => ctx.now == null ? Date.now() : new Date(ctx.now).getTime()

export function snapInstantToMinutes(ms, date, zone, stepMinutes = 5) {
  if (!Number.isInteger(stepMinutes) || stepMinutes < 1) throw new Error('吸附间隔须为正整数。')
  const wall = Date.parse(scheduleLocalTime(ms, zone) + 'Z') + new Date(ms).getUTCMilliseconds()
  const origin = Date.parse(date + 'T00:00:00Z')
  const interval = stepMinutes * minute
  const rounded = origin + Math.round((wall - origin) / interval) * interval
  try {
    return scheduleInstant(iso(rounded).slice(0, 19), zone)
  } catch {
    // Preserve the pointer's side of a repeated hour or advance across a missing hour.
    return iso(ms + rounded - wall)
  }
}

function obstacles(candidate, ctx) {
  return [...ctx.working.filter(row => scheduleBlockKey(row) !== candidate.editingKey), ...(ctx.carryovers ?? [])]
}

function orderError(ref, rows, tasks, from, to) {
  const steps = tasks?.find(group => group.task.ref.taskId === ref.taskId)?.steps ?? []
  const index = steps.findIndex(step => same(step.ref, ref))
  if (index < 0) return
  for (const [i, step] of steps.entries()) {
    const block = rows.find(row => same(row.ref, step.ref))
    if (i < index && !step.completed) {
      if (!block) return '请先安排前置步骤「' + step.label + '」。'
      if (end(block) > from) return '请在前置步骤「' + step.label + '」结束后开始。'
    }
    if (i > index && block && start(block) < to) return '须在后续步骤「' + step.label + '」开始前结束。'
  }
}

export function evaluateScheduleCandidate(candidate, context) {
  const { ref, editingKey } = candidate
  const { feedbackDraft, staleFeedbackDraft, working, locked, windows, carryovers = [] } = context
  const original = working.find(row => scheduleBlockKey(row) === editingKey)
  const from = start(candidate), to = end(candidate)
  const durationMinutes = (to - from) / minute
  const hardErrors = []
  if (staleFeedbackDraft) hardErrors.push('补排依据已变化，请放弃草稿后重新生成。')
  if (editingKey && !original) hardErrors.push('原时间块已变化，请重新选择。')
  if (editingKey && locked?.has(editingKey)) hardErrors.push('受保护时间块不能修改。')
  if (feedbackDraft) {
    const target = feedbackDraft.feedbackTarget ?? context.feedbackTarget
    if (!original || !target || !same(original.ref, target) || !same(ref, target)) {
      hardErrors.push('仅可移动本次补排目标，不能新增、删除或更换目标。')
    } else if (to - from !== end(original) - start(original)) hardErrors.push('补排时间块须保持原时长。')
  }
  if (!(durationMinutes >= 1)) hardErrors.push('时间块至少需要 1 分钟。')
  if (from < nowMs(context)) hardErrors.push('开始时间不能早于当前时间。')
  if (!windows.some(row => start(row) <= from && to <= end(row))) hardErrors.push('请将时间块完整放在一个可用时段内。')
  const rows = obstacles(candidate, context)
  if (ref) {
    const item = itemFor(ref, context)
    if (!item?.eligible) hardErrors.push('该任务或步骤当前不可安排。')
    if (item?.deadline && to > Date.parse(item.deadline)) hardErrors.push('结束时间超过截止时间。')
    if (rows.some(row => row.ref?.taskId === ref.taskId &&
      (row.ref.stepId == null || ref.stepId == null || same(row.ref, ref)))) hardErrors.push('该任务或步骤已安排，不能重复排入。')
    if (ref.stepId != null) {
      const reason = orderError(ref, rows, context.tasks, from, to)
      if (reason) hardErrors.push(reason)
    }
  }
  const conflicts = rows.filter(row => start(row) < to && end(row) > from).sort((a, b) => start(a) - start(b))
    .map(block => ({
      block, label: block.ref ? itemFor(block.ref, context)?.label ?? '关联任务' : '休息',
      startsAt: block.startsAt, endsAt: block.endsAt, isLocked: !!locked?.has(scheduleBlockKey(block)),
      isCarryover: carryovers.includes(block), isManual: !!block.manual
    }))
  return { valid: !hardErrors.length && !conflicts.length, hardErrors, conflicts, durationMinutes,
    serverNote: '跨日安排与复杂约束仍需服务端复验。' }
}

export function resolveScheduleConflict(candidate, context) {
  const result = evaluateScheduleCandidate(candidate, context)
  const disabled = reason => ({ disabled: true, reason })
  const cancel = { disabled: false }
  const fixed = disabled('补排时间块须保持原时长，不能缩短')
  const duration = end(candidate) - start(candidate)
  if (!(duration >= minute)) {
    const invalid = disabled('时间块至少需要 1 分钟。')
    return { postpone: invalid, shorten: context.feedbackDraft ? fixed : invalid, alternatives: invalid, cancel }
  }
  const rows = obstacles(candidate, context).sort((a, b) => start(a) - start(b))
  const validSlot = (from, to) => {
    const slot = { ...candidate, startsAt: iso(from), endsAt: iso(to) }
    return evaluateScheduleCandidate(slot, context).valid ? slot : null
  }
  // One earliest feasible placement per free interval, including cross-midnight windows.
  const options = []
  const now = nowMs(context)
  const seen = new Set()
  for (const window of [...context.windows].sort((a, b) => start(a) - start(b))) {
    let cursor = Math.max(start(window), now)
    function offer(limit) {
      if (cursor + duration > limit || seen.has(cursor) || cursor === start(candidate)) return
      const slot = validSlot(cursor, cursor + duration)
      if (slot) {
        seen.add(cursor)
        options.push(slot)
      }
    }
    for (const row of rows) {
      if (start(row) >= end(window)) break
      if (end(row) <= cursor) continue
      offer(start(row))
      cursor = Math.max(cursor, end(row))
    }
    offer(end(window))
  }
  const after = Math.max(...result.conflicts.map(end))
  const next = options.find(slot => start(slot) >= after)
  const from = start(candidate)
  const window = context.windows.find(row => start(row) <= from && from < end(row))
  const deadline = itemFor(candidate.ref, context)?.deadline
  const limit = Math.min(window ? end(window) : from, deadline ? Date.parse(deadline) : Infinity,
    ...rows.filter(row => start(row) > from).map(start))
  const inside = rows.some(row => start(row) <= from && from < end(row))
  const shorter = !inside && limit - from >= minute && limit < end(candidate) && validSlot(from, limit)
  return {
    postpone: next ? { disabled: false, candidate: next } : disabled('后续没有可容纳原时长的空档。'),
    shorten: context.feedbackDraft ? fixed : shorter ? { disabled: false, candidate: shorter }
      : disabled(inside ? '起点已被占用。' : '原起点没有符合约束的可缩短时段。'),
    alternatives: options.length ? { disabled: false, options: options.slice(0, 12) } : disabled('当天没有符合条件的其他空档。'),
    cancel
  }
}
