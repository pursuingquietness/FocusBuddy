import { scheduleBlockKey } from './scheduleTime.js'

const reasons = {
  NO_WINDOW: '尚未设置可用时段', DEADLINE_OR_TIME: '截止前没有足够的可用时间',
  NO_TIME_OR_ORDER: '剩余时间不足或受前序步骤限制', OVERLAP: '与其他日期的已确认时间块重叠',
  DUPLICATE: '已在跨日日程中安排', OUTSIDE_WINDOWS: '超出当前可用时段',
  DEADLINE: '超过任务或微步骤的截止时间', INELIGIBLE: '任务或微步骤已结束',
  ELAPSED_OR_FOCUS: '开始时间已过或与正在进行的专注冲突'
}

// Preserve server order and distinguish whole tasks, steps and breaks.
export function groupIssues(tasks, issues, blocks = [], selectedTaskIds = null) {
  const choices = new Map(tasks.map(choice => [choice.task.ref.taskId, choice]))
  const groups = new Map()
  const counts = new Map()
  const steps = new Set()
  const selected = selectedTaskIds && new Set(selectedTaskIds)
  for (const { ref, reason, startsAt, endsAt } of issues) {
    const id = ref?.taskId ?? null
    if (selected && id !== null && !selected.has(id)) continue
    const choice = choices.get(id)
    if (!groups.has(id)) {
      const title = ref ? choice?.task.label ?? '关联任务' : '休息'
      groups.set(id, { id, title, rows: [], stepCount: 0 })
    }
    const group = groups.get(id)
    let label = ref ? '整个任务' : '休息时段'
    if (ref?.stepId != null) {
      label = choice?.steps.find(step => step.ref.stepId === ref.stepId)?.label ?? '关联步骤'
      const key = id + '/' + ref.stepId
      if (!steps.has(key)) group.stepCount++
      steps.add(key)
    }
    const explanation = reasons[reason] ?? '请核对日程详情'
    const row = { ref, label, explanation }
    const block = blocks.find(item => item.ref?.taskId === ref?.taskId
      && (item.ref?.stepId ?? null) === (ref?.stepId ?? null)
      && (!startsAt || Date.parse(item.startsAt) === Date.parse(startsAt))
      && (!endsAt || Date.parse(item.endsAt) === Date.parse(endsAt)))
    if (block) row.blockKey = scheduleBlockKey(block)
    group.rows.push(row)
    counts.set(explanation, (counts.get(explanation) ?? 0) + 1)
  }
  return {
    groups: [...groups.values()], taskCount: groups.size - Number(groups.has(null)), stepCount: steps.size,
    reasons: [...counts].map(([label, count]) => ({ label, count })),
    needsWindows: counts.has(reasons.NO_WINDOW)
  }
}
