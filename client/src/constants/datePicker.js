import { historyDateInput } from './focusbuddy.js'

const pad = value => String(value).padStart(2, '0')

function calendarDate(year, month, day) {
  const date = new Date(0)
  date.setUTCFullYear(year, month - 1, day)
  return date
}

export function formatDisplayDate(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return ''
  const [year, month, day] = value.split('-').map(Number)
  const date = calendarDate(year, month, day)
  if (!year || date.getUTCFullYear() !== year || date.getUTCMonth() + 1 !== month || date.getUTCDate() !== day) return ''
  return `${year}年${month}月${day}日`
}

export function parseLocalDateTime(value) {
  if (typeof value !== 'string') return null
  const parts = /^(\d{4}-\d{2}-\d{2})T([01]\d|2[0-3]):([0-5]\d)(?::[0-5]\d)?$/.exec(value)
  if (!parts || !formatDisplayDate(parts[1])) return null
  const [, date, hour, minute] = parts
  return { date, hour: Number(hour), minute: Number(minute) }
}

export function formatDisplayDateTime(value) {
  const parts = parseLocalDateTime(value)
  return parts ? `${formatDisplayDate(parts.date)} ${pad(parts.hour)}:${pad(parts.minute)}` : ''
}

// The month argument is 1–12, like the month in the displayed date.
export function buildCalendarDays(year, month) {
  const cursor = calendarDate(year, month, 1)
  cursor.setUTCDate(1 - (cursor.getUTCDay() + 6) % 7)
  const today = historyDateInput(new Date())
  return Array.from({ length: 42 }, () => {
    const day = cursor.getUTCDate()
    const dateStr = [String(cursor.getUTCFullYear()).padStart(4, '0'), pad(cursor.getUTCMonth() + 1), pad(day)].join('-')
    const inMonth = cursor.getUTCMonth() + 1 === month
    cursor.setUTCDate(day + 1)
    return { dateStr, day, inMonth, isToday: dateStr === today }
  })
}

export function deadlinePresets(now = new Date()) {
  const today = historyDateInput(now)
  const tomorrow = new Date(now)
  tomorrow.setDate(tomorrow.getDate() + 1)
  const friday = new Date(now)
  friday.setDate(friday.getDate() + (5 - friday.getDay() + 7) % 7)
  friday.setHours(18, 0, 0, 0)
  const nextWeek = friday <= now || now.getDay() === 0 || now.getDay() === 6
  if (friday <= now) friday.setDate(friday.getDate() + 7)
  return [
    { label: '今天 18:00', value: today + 'T18:00' },
    { label: '今晚 23:59', value: today + 'T23:59' },
    { label: '明天 18:00', value: historyDateInput(tomorrow) + 'T18:00' },
    { label: nextWeek ? '下周五 18:00' : '本周五 18:00', value: historyDateInput(friday) + 'T18:00' }
  ]
}
