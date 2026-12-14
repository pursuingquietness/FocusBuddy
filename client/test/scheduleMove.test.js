import { test } from 'node:test'
import assert from 'node:assert/strict'
import { moveFeedbackBlock } from '../src/constants/scheduleTime.js'

test('only the feedback target moves, preserving duration across midnight', () => {
  const ref = { taskId: 1, stepId: 3 }
  const block = { ref, startsAt: '2026-12-12T09:00Z', endsAt: '2026-12-12T09:25Z' }
  const result = moveFeedbackBlock(block, ref, '2026-12-12T23:50Z')
  assert.equal(result.endsAt, '2026-12-13T00:15:00.000Z')
  assert.equal(result.ref, ref)
  assert.throws(() => moveFeedbackBlock(block, { taskId: 1, stepId: 4 }, result.startsAt))
  assert.throws(() => moveFeedbackBlock(block, null, result.startsAt))
})
