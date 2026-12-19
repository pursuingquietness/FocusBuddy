import { isBusinessId } from './focusbuddy.js'

export const BUDGET_PRESETS = [
  { minutes: 30, label: '30 分钟' },
  { minutes: 60, label: '1 小时' },
  { minutes: 120, label: '2 小时' },
  { minutes: 180, label: '3 小时' },
  { minutes: 240, label: '4 小时' }
]

export const QUICK_ADJUST_EXAMPLES = [
  '把 Redis 放前面',
  '只剩一小时了',
  '今天不做周报'
]

export function formatMinutes(minutes) {
  if (!Number.isFinite(minutes) || minutes <= 0) return '0 分钟'
  const whole = Math.round(minutes)
  if (whole < 60) return `${whole} 分钟`
  const hours = Math.floor(whole / 60)
  const rem = whole % 60
  return rem === 0 ? `${hours} 小时` : `${hours} 小时 ${rem} 分钟`
}

export function formatShortDeadline(iso, zone) {
  if (!iso) return ''
  const ms = Date.parse(iso)
  if (!Number.isFinite(ms)) return ''
  try {
    const parts = new Intl.DateTimeFormat('zh-CN', {
      timeZone: zone || undefined,
      month: 'numeric',
      day: 'numeric',
      hour: '2-digit',
      minute: '2-digit',
      hour12: false
    }).formatToParts(ms)
    const get = type => parts.find(p => p.type === type)?.value ?? ''
    return `截止 ${get('month')}/${get('day')} ${get('hour')}:${get('minute')}`
  } catch {
    return ''
  }
}

export function parseTaskIdsQuery(raw) {
  const source = Array.isArray(raw) ? raw.join(',') : raw
  if (typeof source !== 'string' || !source.trim()) return []
  const seen = new Set()
  const ids = []
  for (const part of source.split(',')) {
    const trimmed = part.trim()
    if (!trimmed || !isBusinessId(trimmed)) continue
    const num = Number(trimmed)
    if (!Number.isSafeInteger(num) || num <= 0 || seen.has(num)) continue
    seen.add(num)
    ids.push(num)
  }
  return ids
}

export function sameRef(left, right) {
  return !!left && !!right && Number(left.taskId) === Number(right.taskId)
    && (left.stepId ?? null) === (right.stepId ?? null)
}

export function flattenGroupRefs(groups) {
  const refs = []
  for (const group of groups || []) {
    for (const step of group.steps || []) {
      refs.push({ taskId: step.ref.taskId, stepId: step.ref.stepId ?? null })
    }
  }
  return refs
}

export function moveGroupOrder(groups, index, delta) {
  const list = [...(groups || [])]
  const target = index + delta
  if (index < 0 || index >= list.length || target < 0 || target >= list.length) {
    return flattenGroupRefs(list)
  }
  const [moved] = list.splice(index, 1)
  list.splice(target, 0, moved)
  return flattenGroupRefs(list)
}

export function removeGroupFromItems(groups, taskId) {
  return flattenGroupRefs((groups || []).filter(group => group.taskId !== taskId))
}

export function removeStepFromGroup(groups, taskId, stepId) {
  const nextGroups = []
  for (const group of groups || []) {
    if (group.taskId !== taskId) {
      nextGroups.push(group)
      continue
    }
    const idx = (group.steps || []).findIndex(step => (step.ref.stepId ?? null) === (stepId ?? null))
    if (idx < 0) {
      nextGroups.push(group)
      continue
    }
    // Keep only earlier steps of this task so step ordering stays valid.
    const keptSteps = group.steps.slice(0, idx)
    if (keptSteps.length) nextGroups.push({ ...group, steps: keptSteps })
  }
  return flattenGroupRefs(nextGroups)
}

export function appendNextStep(groups, taskOption) {
  const existingRefs = flattenGroupRefs(groups)
  const existingKeys = new Set(existingRefs.map(r => `${r.taskId}:${r.stepId ?? 'task'}`))
  const pendingSteps = (taskOption?.steps || []).filter(step => step.eligible)
  if (!pendingSteps.length) {
    const taskRef = { taskId: taskOption.taskId, stepId: null }
    if (existingKeys.has(`${taskRef.taskId}:task`)) return existingRefs
    return [...existingRefs, taskRef]
  }
  const nextStep = pendingSteps.find(step => !existingKeys.has(`${step.ref.taskId}:${step.ref.stepId}`))
  if (!nextStep) return existingRefs
  const newRef = { taskId: nextStep.ref.taskId, stepId: nextStep.ref.stepId }
  // Insert right after the last planned step of the same task if present, else append at end.
  let insertAt = existingRefs.length
  for (let i = existingRefs.length - 1; i >= 0; i--) {
    if (existingRefs[i].taskId === taskOption.taskId) {
      insertAt = i + 1
      break
    }
  }
  const updated = [...existingRefs]
  updated.splice(insertAt, 0, newRef)
  return updated
}

export function focusLocationForStep(step, taskId) {
  const minutes = Math.min(120, Math.max(1, Math.round(step?.minutes || 15)))
  const query = {
    taskId: String(taskId ?? step?.ref?.taskId),
    minutes: String(minutes)
  }
  if (step?.ref?.stepId != null) {
    query.stepId = String(step.ref.stepId)
  }
  return { path: '/focusbuddy/focus', query }
}
