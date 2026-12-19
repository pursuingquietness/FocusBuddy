import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import {
  countVisibleChars,
  summarizeStepEstimates,
  extractUserTimeLimitMinutes,
  parseStepMinutes,
  analyzeCandidateTime
} from '../src/constants/candidateGuidance.js'

const clientRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')

test('extractUserTimeLimitMinutes parses Chinese and Arabic time budgets', () => {
  assert.equal(extractUserTimeLimitMinutes('我总共只有两分钟，不想蹲跳'), 2)
  assert.equal(extractUserTimeLimitMinutes('一共 5 分钟，先收一下桌面'), 5)
  assert.equal(extractUserTimeLimitMinutes('10分钟内完成第一步'), 10)
  assert.equal(extractUserTimeLimitMinutes('只有半小时，帮我拆一下'), 30)
  assert.equal(extractUserTimeLimitMinutes('准备明天的组会分享'), null)
})

test('parseStepMinutes sums explicit durations inside step text', () => {
  assert.equal(parseStepMinutes('先花 2 分钟整理桌面，再花 2 分钟写提纲'), 4)
  assert.equal(parseStepMinutes('打开文档写第一句话'), null)
})

test('analyzeCandidateTime warns when steps or first suggestion exceed explicit limit without blocking', () => {
  const exceeded = analyzeCandidateTime(
    { steps: ['拉伸 2 分钟', '深呼吸 2 分钟'] },
    { userPrompt: '总共两分钟，不蹲不跳', suggestedTimeboxSeconds: 120 }
  )
  assert.equal(exceeded.limitMinutes, 2)
  assert.equal(exceeded.firstMinutes, 2)
  assert.equal(exceeded.hasStructuredTotal, false)
  assert.equal(exceeded.totalLabel, null)
  assert.match(exceeded.conflictWarning, /限制了总时长 2 分钟/)

  const boxExceeded = analyzeCandidateTime(
    { steps: ['拿水杯', '坐下来'] },
    { userPrompt: '一共2分钟', suggestedTimeboxSeconds: 300 }
  )
  assert.match(boxExceeded.conflictWarning, /限制了总时长 2 分钟/)

  const pendingTotal = analyzeCandidateTime(
    { steps: ['打开文档', '写下标题'] },
    { userPrompt: '一共 10 分钟', suggestedTimeboxSeconds: 120 }
  )
  assert.match(pendingTotal.conflictWarning, /仅估算了第一步时长/)
  assert.match(pendingTotal.conflictWarning, /10 分钟/)
  assert.doesNotMatch(pendingTotal.conflictWarning, /无结构化总时长字段|总时长待核对/)

  const openEnded = analyzeCandidateTime(
    { steps: ['打开文档', '写下标题'] },
    { userPrompt: '写周报', suggestedTimeboxSeconds: 120 }
  )
  assert.equal(openEnded.conflictWarning, null)
  assert.equal(openEnded.totalLabel, null)
})

test('assistant queue and task detail step primary buttons avoid internal copy and color override', () => {
  const assistantSource = readFileSync(resolve(clientRoot, 'src/views/focusbuddy/Assistant.vue'), 'utf8')
  assert.doesNotMatch(assistantSource, /单一路径/)
  assert.doesNotMatch(assistantSource, /guidance\.totalLabel/)

  const taskDetailSource = readFileSync(resolve(clientRoot, 'src/views/focusbuddy/TaskDetail.vue'), 'utf8')
  assert.match(
    taskDetailSource,
    /\.step-tools\s+\.fb-button:not\(\.fb-button-primary\):not\(\.fb-button-secondary\)\s*\{\s*color:\s*var\(--fb-primary\);/
  )
})

test('countVisibleChars and summarizeStepEstimates compute structured totals accurately', () => {
  assert.equal(countVisibleChars('  写下今天喝过的含糖饮料  '), 11)
  assert.equal(countVisibleChars('😀abc'), 4)
  assert.deepEqual(summarizeStepEstimates([2, 3, 5], 3), { allEstimated: true, totalMinutes: 10, validCount: 3 })
  assert.deepEqual(summarizeStepEstimates([2, null, 5], 3), { allEstimated: false, totalMinutes: null, validCount: 2 })
  assert.deepEqual(summarizeStepEstimates([2, 0], 2), { allEstimated: false, totalMinutes: null, validCount: 1 })
  const structured = analyzeCandidateTime(
    { steps: ['A', 'B', 'C'], stepEstimatedMinutes: [2, 5, 4] },
    { userPrompt: '总共 10 分钟', suggestedTimeboxSeconds: 120 }
  )
  assert.equal(structured.hasStructuredTotal, true)
  assert.equal(structured.totalMinutes, 11)
  assert.equal(structured.totalLabel, '预计 11 分钟')
  assert.match(structured.conflictWarning, /合计 11 分钟已超出/)
  const withinBudget = analyzeCandidateTime(
    { steps: ['A', 'B'], stepEstimatedMinutes: [2, 3] },
    { userPrompt: '总共 10 分钟', suggestedTimeboxSeconds: 120 }
  )
  assert.equal(withinBudget.conflictWarning, null)
})
