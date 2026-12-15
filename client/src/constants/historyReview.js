import { historyDateInput } from './focusbuddy.js'

export function presetRange(key, now = new Date()) {
  const start = new Date(now)
  switch (key) {
    case 'today': break
    case 'week': start.setDate(start.getDate() - (start.getDay() + 6) % 7); break
    case 'month': start.setDate(1); break
    case 'last7': start.setDate(start.getDate() - 6); break
    case 'last30': start.setDate(start.getDate() - 29); break
    default: throw new RangeError('Unknown history preset')
  }
  return { fromDate: historyDateInput(start), toDate: historyDateInput(now) }
}

export function buildHistorySummary({ started, notStarted, completed, expired, userEnded }) {
  const parts = []
  if (started) parts.push(`你记录了 ${started} 次开始行动`)
  if (notStarted) parts.push(`记录了 ${notStarted} 次未启动`)
  if (completed) parts.push(`完成了 ${completed} 项任务`)
  if (expired) parts.push(`专注自然到期 ${expired} 次`)
  if (userEnded) parts.push(`手动结束专注 ${userEnded} 次`)
  return parts.length ? parts.join('，') + '。' : '这段时间暂无相关记录'
}

export function groupFeedbackByLocalDate(rows) {
  const groups = new Map()
  for (const row of rows.slice(0, 20)) {
    const date = historyDateInput(new Date(row.createdAt))
    if (!groups.has(date)) groups.set(date, { date, items: [] })
    groups.get(date).items.push(row)
  }
  return [...groups.values()]
}
