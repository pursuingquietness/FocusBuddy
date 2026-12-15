import test from 'node:test'
import assert from 'node:assert/strict'
import { groupIssues } from '../src/constants/scheduleIssues.js'

test('33 missing slots share one reason while keeping each task and step', () => {
  const tasks = Array.from({ length: 7 }, (_, taskIndex) => ({
    task: { ref: { taskId: taskIndex + 1 }, label: '同名任务' },
    steps: Array.from({ length: taskIndex < 5 ? 5 : 4 }, (_, index) => ({
      ref: { taskId: taskIndex + 1, stepId: index + 1 }, label: '步骤 ' + (index + 1)
    }))
  }))
  const issues = tasks.flatMap(task => task.steps.map(step => ({ ref: step.ref, reason: 'NO_WINDOW' })))
  const result = groupIssues(tasks, issues)
  assert.equal(result.taskCount, 7)
  assert.equal(result.stepCount, 33)
  assert.deepEqual(result.reasons, [{ label: '尚未设置可用时段', count: 33 }])
  assert.equal(result.needsWindows, true)
  assert.equal(result.groups[6].rows[3].label, '步骤 4')
})

test('distinct issues for one step, breaks and whole tasks retain their own explanations', () => {
  const result = groupIssues([], [
    { ref: null, reason: 'OUTSIDE_WINDOWS' },
    { ref: { taskId: 9 }, reason: 'INELIGIBLE' },
    { ref: { taskId: 3, stepId: 2 }, reason: 'DEADLINE' },
    { ref: { taskId: 3, stepId: 2 }, reason: 'DUPLICATE' }
  ])
  assert.deepEqual(result.groups.map(group => group.id), [null, 9, 3])
  assert.equal(result.taskCount, 2)
  assert.equal(result.stepCount, 1)
  assert.equal(result.needsWindows, false)
  assert.equal(result.groups[0].title, '休息')
  assert.equal(result.groups[1].rows[0].label, '整个任务')
  assert.deepEqual(result.groups[2].rows.map(row => row.explanation),
    ['超过任务或微步骤的截止时间', '已在跨日日程中安排'])
  assert.deepEqual(groupIssues([], []).groups, [])
})
