const pad = value => String(value).padStart(2, '0')
const format = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  hourCycle: 'h23', timeZoneName: 'short'
})

export function toLocalDeadline(value) {
  if (!value) return ''
  const date = new Date(value)
  return String(date.getFullYear()).padStart(4, '0') + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate())
    + 'T' + pad(date.getHours()) + ':' + pad(date.getMinutes())
}

export function fromLocalDeadline(value) {
  if (value === '') return null
  const date = new Date(value)
  if (!Number.isFinite(date.getTime()) || toLocalDeadline(date) !== value) throw new Error('Invalid local deadline')
  return date.toISOString()
}

export function formatDeadline(value) {
  return format.format(new Date(value))
}

export function isOverdue(value, actionable, now = Date.now()) {
  return Boolean(value && actionable && Date.parse(value) <= now)
}

export function afterDeadline(step, task) {
  return Boolean(step && task && Date.parse(step) > Date.parse(task))
}

export function orderedSteps(steps, order) {
  return [...steps].sort((a, b) => {
    if (!a.deadlineAt || !b.deadlineAt) {
      if (a.deadlineAt) return -1
      if (b.deadlineAt) return 1
    } else {
      const difference = Date.parse(a.deadlineAt) - Date.parse(b.deadlineAt)
      if (difference) return order === 'asc' ? difference : -difference
    }
    return a.stepOrder - b.stepOrder
  })
}
