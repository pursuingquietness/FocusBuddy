import { isActionableTask, formatTaskDate } from './focusbuddy.js'

// Only rank the loaded page. Keep server order for equal deadlines and other tasks.
export function nextAction(schedule, tasks, now) {
  for (const block of schedule?.blocks ?? []) {
    if (!(Date.parse(block.startsAt) <= now && now < Date.parse(block.endsAt))) continue
    if (!block.ref) return { title: '休息一下', scheduled: true, isBreak: true, reason: '当前安排', to: '/focusbuddy/schedule' }
    const item = schedule.items.find(row => row.eligible && row.ref.taskId === block.ref.taskId
      && (row.ref.stepId ?? null) === (block.ref.stepId ?? null))
    if (item) return { title: item.label, scheduled: true, reason: '当前安排', to: '/focusbuddy/tasks/' + block.ref.taskId }
  }
  const firstPlanned = schedule?.todayPlan?.confirmed?.flatSteps?.[0]
  if (firstPlanned?.ref?.taskId) {
    return {
      taskId: firstPlanned.ref.taskId,
      title: firstPlanned.label,
      scheduled: true,
      reason: '今日计划下一步',
      to: '/focusbuddy/tasks/' + firstPlanned.ref.taskId
    }
  }
  const available = tasks.filter(isActionableTask)
  const urgent = available.filter(task => Date.parse(task.deadlineAt) <= now + 86400000)
    .sort((a, b) => Date.parse(a.deadlineAt) - Date.parse(b.deadlineAt))[0]
  const task = urgent ?? available[0]
  if (!task) return null
  return { taskId: task.id, title: task.title, to: '/focusbuddy/tasks/' + task.id,
    reason: urgent ? '截止 ' + formatTaskDate(task.deadlineAt) : '可以接着做' }
}
