import test from 'node:test'
import assert from 'node:assert/strict'
import { nextAction } from '../src/constants/home.js'
import { routes } from '../src/router/routes.js'

const now = Date.parse('2026-12-15T10:00:00Z')
const instant = minutes => new Date(now + minutes * 60000).toISOString()
const task = { id: 1, title: '写提纲', status: 'TODO' }
const soon = { id: 2, status: 'IN_PROGRESS', title: '读论文', deadlineAt: instant(1440) }
const ref = { taskId: 3, stepId: 4 }
const block = { startsAt: instant(0), endsAt: instant(30), ref }
const schedule = { blocks: [block], items: [{ ref, eligible: true, label: '打开笔记' }] }

test('home and legacy assistant use one conversation view', () => {
  const children = routes.find(route => route.path === '/focusbuddy').children
  const pages = children.filter(route => route.meta?.conversationHome)
  assert.deepEqual(pages.map(page => page.path), ['', 'assistant'])
  assert.equal(pages[0].component, pages[1].component)
})
test('home omits terminal tasks and preserves loaded order outside the deadline window', () => {
  assert.equal(nextAction(null, [], now), null)
  assert.equal(nextAction(null, ['CANCELLED','COMPLETED'].map(status => ({ ...task, status })), now), null)
  assert.equal(nextAction(null, [task, soon], now - 1).title, task.title)
  assert.equal(nextAction(null, [task, soon, { ...soon, title: '同一时间' }], now).title, soon.title)
  assert.equal(nextAction(null, [soon, { ...task, deadlineAt: instant(-5) }], now).title, task.title)
})
test('only a current eligible confirmed block takes precedence, including rest', () => {
  assert.equal(nextAction(schedule, [soon], now).title, '打开笔记')
  assert.equal(nextAction(schedule, [soon], now).scheduled, true)
  assert.equal(nextAction(schedule, [soon], now - 1).scheduled, undefined)
  assert.equal(nextAction(schedule, [soon], now - 1).title, soon.title)
  assert.equal(nextAction(schedule, [soon], Date.parse(block.endsAt)).title, soon.title)
  assert.equal(nextAction({ ...schedule, items: [] }, [soon], now).title, soon.title)
  assert.equal(nextAction({ blocks: [{ ...block, ref: null }] }, [soon], now).title, '休息一下')
})

test('home prioritizes first confirmed today-plan step before fallback task ranking', () => {
  const todayPlanSchedule = {
    blocks: [],
    items: [],
    todayPlan: {
      confirmed: {
        flatSteps: [{ ref: { taskId: 42, stepId: 4201 }, label: '编写 Redis 淘汰单测', minutes: 20 }]
      }
    }
  }
  const picked = nextAction(todayPlanSchedule, [soon], now)
  assert.equal(picked.taskId, 42)
  assert.equal(picked.title, '编写 Redis 淘汰单测')
  assert.equal(picked.reason, '今日计划下一步')
  assert.equal(picked.scheduled, true)
})
