import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { registerHooks } from 'node:module'
import { compileScript, parse } from '@vue/compiler-sfc'
import { h } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { buildCalendarDays, deadlinePresets, formatDisplayDate, formatDisplayDateTime, parseLocalDateTime } from '../src/constants/datePicker.js'
import { formatDeadline } from '../src/constants/taskDeadlines.js'
import { formatHistoryTime, historyDateInput, wechatEnabled } from '../src/constants/focusbuddy.js'

test('WeChat entry defaults to hidden without a build-time opt-in', () => {
  assert.equal(wechatEnabled, false)
})

test('compact pickers render a clock or a short local deadline and keep the normal trigger by default', async () => {
  const loader = registerHooks({ load(url, context, next) {
    if (!url.endsWith('.vue')) return next(url, context)
    const { descriptor } = parse(readFileSync(new URL(url), 'utf8'), { filename: url })
    const script = compileScript(descriptor, { id: url, inlineTemplate: true })
    return { format: 'module', source: script.content, shortCircuit: true }
  } })
  try {
    const Picker = (await import('../src/components/focusbuddy/DateTimePicker.vue')).default
    const Deadline = (await import('../src/components/focusbuddy/DeadlineInput.vue')).default
    const label = '步骤截止时间'
    const year = new Date().getFullYear()
    for (const [dateOnly, modelValue, expected] of [
      [true, `${year}-01-08`, '01-08'],
      [true, `${year + 1}-01-08`, `${year + 1}-01-08`],
      [false, `${year}-01-08T09:07:30`, '01-08 09:07'],
      [false, `${year + 1}-01-08T09:07`, `${year + 1}-01-08 09:07`]
    ]) {
      const html = await renderToString(h(Picker, { compact: true, label, dateOnly, modelValue }))
      assert.ok(html.includes(`<span>${expected}</span>`))
      assert.match(html, /class="fb-picker-compact-pill"/)
      assert.match(html, /aria-label="清除时间"/)
      assert.doesNotMatch(html, /class="fb-picker-label"/)
    }
    const empty = await renderToString(h(Deadline, { label, compact: true }))
    assert.match(empty, /class="fb-picker-icon-trigger"/)
    assert.match(empty, /aria-label="步骤截止时间"/)
    assert.doesNotMatch(empty, /清除时间/)
    const full = await renderToString(h(Deadline, { label }))
    assert.match(full, /class="fb-picker-trigger"/)
    assert.match(full, /class="fb-picker-label"/)
  } finally {
    loader.deregister()
  }
})

test('calendar starts on Monday and includes complete weeks with leap days and adjacent months', () => {
  const days = buildCalendarDays(2024, 2)
  assert.equal(days.length, 42)
  assert.deepEqual(days[0], { dateStr: '2024-01-29', day: 29, inMonth: false, isToday: false })
  assert.equal(days[41].dateStr, '2024-03-10')
  assert.equal(days.filter(day => day.inMonth).length, 29)
  assert.equal(days.find(day => day.dateStr === '2024-02-29').inMonth, true)
  const today = new Date()
  assert.deepEqual(buildCalendarDays(today.getFullYear(), today.getMonth() + 1).filter(day => day.isToday).map(day => day.dateStr),
    [historyDateInput(today)])
})

test('presets use local dates and skip to next Friday when this week has passed', () => {
  assert.deepEqual(deadlinePresets(new Date(2026, 10, 26, 12)), [
    { label: '今天 18:00', value: '2026-11-26T18:00' },
    { label: '今晚 23:59', value: '2026-11-26T23:59' },
    { label: '明天 18:00', value: '2026-11-27T18:00' },
    { label: '本周五 18:00', value: '2026-11-27T18:00' }
  ])
  for (const now of [new Date(2026, 10, 27, 18), new Date(2026, 10, 28), new Date(2026, 10, 29)]) {
    assert.deepEqual(deadlinePresets(now).at(-1), { label: '下周五 18:00', value: '2026-12-04T18:00' })
  }
  assert.equal(deadlinePresets(new Date(2026, 11, 31, 12))[2].value, '2027-01-01T18:00')
})

test('the picker accepts optional seconds, preserves arbitrary minutes and rejects invalid wall values', () => {
  assert.deepEqual(parseLocalDateTime('2026-11-28T18:07:21'), { date: '2026-11-28', hour: 18, minute: 7 })
  assert.deepEqual(parseLocalDateTime('2026-11-28T00:59'), { date: '2026-11-28', hour: 0, minute: 59 })
  for (const value of ['', '2026-02-29T18:00', '2026-11-28T24:00', '2026-11-28T18:99', '2026-11-28T18:00Z']) {
    assert.equal(parseLocalDateTime(value), null)
  }
  assert.equal(formatDisplayDate('2026-01-08'), '2026年1月8日')
  assert.equal(formatDisplayDateTime('2026-11-28T18:07:21'), '2026年11月28日 18:07')
})

test('deadline and history labels omit time zone names', () => {
  for (const format of [formatDeadline, formatHistoryTime]) {
    const display = format('2026-11-28T10:00:00Z')
    assert.match(display, /2026/)
    assert.doesNotMatch(display, /GMT|UTC|Asia\/Shanghai/)
  }
})
