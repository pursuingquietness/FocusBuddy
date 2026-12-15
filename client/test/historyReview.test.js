import { test } from 'node:test'
import assert from 'node:assert/strict'
import { buildHistorySummary, groupFeedbackByLocalDate, presetRange } from '../src/constants/historyReview.js'

test('presetRange computes local today, Monday-start week, month-to-date, last7 and last30', () => {
  // Sunday 2026-12-20 -> Monday of that week is 2026-12-14
  const sunday = new Date(2026, 11, 20, 15, 30, 0)
  assert.deepEqual(presetRange('today', sunday), { fromDate: '2026-12-20', toDate: '2026-12-20' })
  assert.deepEqual(presetRange('week', sunday), { fromDate: '2026-12-14', toDate: '2026-12-20' })
  assert.deepEqual(presetRange('month', sunday), { fromDate: '2026-12-01', toDate: '2026-12-20' })
  assert.deepEqual(presetRange('last7', sunday), { fromDate: '2026-12-14', toDate: '2026-12-20' })
  assert.deepEqual(presetRange('last30', sunday), { fromDate: '2026-11-21', toDate: '2026-12-20' })

  // Monday 2026-12-14 -> week starts on the same Monday
  const monday = new Date(2026, 11, 14, 9, 0, 0)
  assert.deepEqual(presetRange('week', monday), { fromDate: '2026-12-14', toDate: '2026-12-14' })

  assert.throws(() => presetRange('unknown', sunday), RangeError)
})

test('buildHistorySummary shows neutral empty text for all-zero counts and factual clauses otherwise', () => {
  assert.equal(buildHistorySummary({
    started: 0, notStarted: 0, completed: 0, expired: 0, userEnded: 0
  }), '这段时间暂无相关记录')

  const mixed = buildHistorySummary({
    started: 3, notStarted: 1, completed: 2, expired: 1, userEnded: 4
  })
  assert.match(mixed, /3 次开始行动/)
  assert.match(mixed, /1 次未启动/)
  assert.match(mixed, /2 项任务/)
  assert.match(mixed, /自然到期 1 次/)
  assert.match(mixed, /手动结束专注 4 次/)
  assert.doesNotMatch(mixed, /效率|评分|连续|分钟|心理/)
})

test('groupFeedbackByLocalDate groups up to 20 task rows by local date preserving server order', () => {
  const tz = process.env.TZ
  process.env.TZ = 'Asia/Shanghai'
  try {
    const rows = Array.from({ length: 22 }, (_, i) => ({
      id: String(100 - i),
      createdAt: i < 2 ? '2026-12-15T17:00:00Z' : '2026-12-14T10:00:00Z' // 17:00Z is 2026-12-16 01:00+08:00
    }))
    const groups = groupFeedbackByLocalDate(rows)
    assert.equal(groups.length, 2)
    assert.equal(groups[0].date, '2026-12-16')
    assert.equal(groups[0].items.length, 2)
    assert.equal(groups[1].date, '2026-12-15' === '2026-12-15' ? '2026-12-14' : '')
    assert.equal(groups[1].items.length, 18)
    assert.equal(groups[0].items[0].id, '100')
    assert.equal(groups[1].items.at(-1).id, '81')
  } finally {
    process.env.TZ = tz
  }
})
