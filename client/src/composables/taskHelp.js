import { isBusinessId } from '../constants/focusbuddy.js'

export function helpTarget(query) {
  const target = {}
  for (const [key, param] of [['taskId', 'helpTask'], ['stepId', 'helpStep'], ['sessionId', 'helpSession']]) {
    const value = query[param]
    if (key !== 'taskId' && value === undefined) continue
    if (!isBusinessId(value) || !Number.isSafeInteger(Number(value))) return null
    target[key] = Number(value)
  }
  return target
}

export function helpLabel(task, target) {
  if (task?.id !== target.taskId || !['TODO', 'IN_PROGRESS'].includes(task.status)) return ''
  const pending = task.steps.filter(step => step.status === 'TODO')
  if (!pending.length) return ''
  if (!target.stepId) return task.title
  const step = pending.find(row => row.id === target.stepId)
  return step ? task.title + ' · ' + step.description : ''
}
