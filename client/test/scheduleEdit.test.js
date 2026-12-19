import { test } from 'node:test'
import assert from 'node:assert/strict'
import { evaluateScheduleCandidate, resolveScheduleConflict, snapInstantToMinutes } from '../src/constants/scheduleEdit.js'
import { scheduleBlockKey } from '../src/constants/scheduleTime.js'

const date = '2026-12-20'
const zone = 'Asia/Shanghai'
const utc = shanghai => new Date(shanghai + '+08:00').toISOString()

const baseContext = () => {
  const step1 = { ref: { taskId: 1, stepId: 11 }, label: '写提纲 · 列要点', minutes: 20, deadline: null, eligible: true, completed: false }
  const step2 = { ref: { taskId: 1, stepId: 12 }, label: '写提纲 · 写初稿', minutes: 30, deadline: utc('2026-12-20T12:00:00'), eligible: true, completed: false }
  const task1 = { ref: { taskId: 1, stepId: null }, label: '写提纲', minutes: 50, deadline: null, eligible: true, completed: false }
  const task2 = { ref: { taskId: 2, stepId: null }, label: '复盘笔记', minutes: 25, deadline: null, eligible: true, completed: false }
  const lockedBlock = { ref: { taskId: 3, stepId: null }, startsAt: utc('2026-12-20T09:00:00'), endsAt: utc('2026-12-20T09:30:00'), manual: false }
  const manualBlock = { ref: step1.ref, startsAt: utc('2026-12-20T10:00:00'), endsAt: utc('2026-12-20T10:20:00'), manual: true }
  return {
    date,
    zone,
    now: Date.parse(utc('2026-12-20T08:00:00')),
    windows: [
      { startsAt: utc('2026-12-20T09:00:00'), endsAt: utc('2026-12-20T13:00:00') },
      { startsAt: utc('2026-12-20T23:00:00'), endsAt: utc('2026-12-21T01:00:00') }
    ],
    working: [lockedBlock, manualBlock],
    carryovers: [{ ref: { taskId: 4, stepId: null }, startsAt: utc('2026-12-20T11:30:00'), endsAt: utc('2026-12-20T12:00:00'), manual: false }],
    locked: new Set([scheduleBlockKey(lockedBlock)]),
    catalog: [task1, step1, step2, task2, { ref: { taskId: 3, stepId: null }, label: '受保护任务', minutes: 30, deadline: null, eligible: true, completed: false }],
    tasks: [
      { task: task1, steps: [step1, step2] },
      { task: task2, steps: [] }
    ],
    feedbackDraft: null,
    staleFeedbackDraft: false,
    step1,
    step2,
    task2,
    lockedBlock,
    manualBlock
  }
}

test('snapInstantToMinutes snaps in schedule zone including across midnight', () => {
  const s1 = snapInstantToMinutes(Date.parse(utc('2026-12-20T09:07:20')), date, zone, 5)
  assert.equal(Date.parse(s1), Date.parse(utc('2026-12-20T09:05:00')))
  const s2 = snapInstantToMinutes(Date.parse(utc('2026-12-20T23:58:00')), date, zone, 5)
  assert.equal(Date.parse(s2), Date.parse(utc('2026-12-21T00:00:00')))
})

test('evaluateScheduleCandidate enforces locked blocks, windows, deadlines, duplicate refs, and known step order', () => {
  const ctx = baseContext()
  // Locked block cannot be moved
  const editLocked = evaluateScheduleCandidate({
    ref: ctx.lockedBlock.ref,
    startsAt: utc('2026-12-20T10:30:00'),
    endsAt: utc('2026-12-20T11:00:00'),
    editingKey: scheduleBlockKey(ctx.lockedBlock)
  }, ctx)
  assert.equal(editLocked.valid, false)
  assert.ok(editLocked.hardErrors.some(msg => msg.includes('受保护')))

  // Step 2 cannot be placed before step 1 ends (10:20)
  const badOrder = evaluateScheduleCandidate({
    ref: ctx.step2.ref,
    startsAt: utc('2026-12-20T09:30:00'),
    endsAt: utc('2026-12-20T10:00:00')
  }, ctx)
  assert.equal(badOrder.valid, false)
  assert.ok(badOrder.hardErrors.some(msg => msg.includes('前置步骤')))

  // Step 2 after step 1 and before deadline (12:00) is valid
  const goodOrder = evaluateScheduleCandidate({
    ref: ctx.step2.ref,
    startsAt: utc('2026-12-20T10:20:00'),
    endsAt: utc('2026-12-20T10:50:00')
  }, ctx)
  assert.equal(goodOrder.valid, true)

  // Parent task cannot be scheduled alongside already scheduled child step
  const duplicateParent = evaluateScheduleCandidate({
    ref: { taskId: 1, stepId: null },
    startsAt: utc('2026-12-20T10:30:00'),
    endsAt: utc('2026-12-20T11:20:00')
  }, ctx)
  assert.ok(duplicateParent.hardErrors.some(msg => msg.includes('重复')))

  // Carryover duplicate ref is blocked
  const dupCarry = evaluateScheduleCandidate({
    ref: { taskId: 4, stepId: null },
    startsAt: utc('2026-12-20T10:30:00'),
    endsAt: utc('2026-12-20T10:50:00')
  }, ctx)
  assert.ok(dupCarry.hardErrors.some(msg => msg.includes('重复')))

  // Outside available window & minimum 1 minute
  const outside = evaluateScheduleCandidate({
    ref: ctx.task2.ref,
    startsAt: utc('2026-12-20T13:00:00'),
    endsAt: utc('2026-12-20T13:25:00')
  }, ctx)
  assert.ok(outside.hardErrors.some(msg => msg.includes('可用时段')))
})

test('resolveScheduleConflict computes postpone, shorten (>=1 min), alternatives, and disables impossible choices without touching protected blocks', () => {
  const ctx = baseContext()
  // Place task2 at 09:50–10:30 overlapping manualBlock (10:00–10:20)
  const candidate = {
    ref: ctx.task2.ref,
    startsAt: utc('2026-12-20T09:50:00'),
    endsAt: utc('2026-12-20T10:30:00')
  }
  const evaluation = evaluateScheduleCandidate(candidate, ctx)
  assert.equal(evaluation.conflicts.length, 1)
  assert.equal(evaluation.conflicts[0].isManual, true)

  const choices = resolveScheduleConflict(candidate, ctx)
  assert.equal(choices.postpone.disabled, false)
  assert.equal(Date.parse(choices.postpone.candidate.startsAt), Date.parse(utc('2026-12-20T10:20:00')))
  assert.equal(Date.parse(choices.postpone.candidate.endsAt), Date.parse(utc('2026-12-20T11:00:00')))

  assert.equal(choices.shorten.disabled, false)
  assert.equal(Date.parse(choices.shorten.candidate.startsAt), Date.parse(utc('2026-12-20T09:50:00')))
  assert.equal(Date.parse(choices.shorten.candidate.endsAt), Date.parse(utc('2026-12-20T10:00:00')))

  assert.equal(choices.alternatives.disabled, false)
  assert.ok(choices.alternatives.options.some(opt => Date.parse(opt.startsAt) === Date.parse(utc('2026-12-20T23:00:00'))))
  assert.equal(choices.cancel.disabled, false)

  // Starting inside carryover (11:45–12:15) disables shorten with reason
  const insideCarry = {
    ref: ctx.task2.ref,
    startsAt: utc('2026-12-20T11:45:00'),
    endsAt: utc('2026-12-20T12:15:00')
  }
  const insideChoices = resolveScheduleConflict(insideCarry, ctx)
  assert.equal(insideChoices.shorten.disabled, true)
  assert.match(insideChoices.shorten.reason, /占用/)

  // 1-minute precision shorten works when next obstacle is 1 minute away
  const oneMin = resolveScheduleConflict({
    ref: ctx.task2.ref,
    startsAt: utc('2026-12-20T09:59:00'),
    endsAt: utc('2026-12-20T10:24:00')
  }, ctx)
  assert.equal(oneMin.shorten.disabled, false)
  assert.equal(Date.parse(oneMin.shorten.candidate.endsAt) - Date.parse(oneMin.shorten.candidate.startsAt), 60000)

  // Feedback draft keeps exact duration and disables shorten
  const fbTarget = ctx.manualBlock
  const fbCtx = {
    ...ctx,
    feedbackDraft: { feedback: { eventId: 10 }, feedbackTarget: fbTarget.ref },
    working: [ctx.lockedBlock, fbTarget]
  }
  const fbConflict = {
    ref: fbTarget.ref,
    startsAt: utc('2026-12-20T11:20:00'),
    endsAt: utc('2026-12-20T11:40:00'),
    editingKey: scheduleBlockKey(fbTarget)
  }
  const fbChoices = resolveScheduleConflict(fbConflict, fbCtx)
  assert.equal(fbChoices.shorten.disabled, true)
  assert.match(fbChoices.shorten.reason, /原时长/)
  assert.equal(fbChoices.postpone.disabled, false)
  assert.equal(Date.parse(fbChoices.postpone.candidate.startsAt), Date.parse(utc('2026-12-20T12:00:00')))

  // Changing feedback duration or target is rejected
  const badFbLen = evaluateScheduleCandidate({
    ...fbConflict,
    endsAt: utc('2026-12-20T11:30:00')
  }, fbCtx)
  assert.ok(badFbLen.hardErrors.some(msg => msg.includes('原时长')))
})
