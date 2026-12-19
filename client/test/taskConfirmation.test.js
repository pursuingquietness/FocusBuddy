import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createTaskWorkspace, expandedPathQueueId } from '../src/composables/taskWorkspace.js'

const clientRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const user = { id: 7, displayName: '测试用户', identityMode: 'LOCAL_DEVELOPMENT', status: 'ACTIVE' }
const key1 = '35235885-162c-4cdd-9a1a-e5d3867f3591'
const key2 = '35235885-162c-4cdd-9a1a-e5d3867f3592'

function memoryStorage() {
  const data = new Map()
  return {
    get length() { return data.size },
    key: index => [...data.keys()][index] ?? null,
    getItem: k => data.get(k) ?? null,
    setItem: (k, v) => data.set(k, String(v)),
    removeItem: k => data.delete(k)
  }
}

test('stepEstimatedMinutes stay aligned across edit, add/remove step, path switch and save', async () => {
  const requests = []
  const storage = memoryStorage()
  const w = createTaskWorkspace({
    getMe: async () => user,
    chatStream: async () => ({
      reply: '已拆好两条路径。',
      conversationId: key1,
      evidence_record_ids: [],
      evidence_records: [],
      evidence_status: 'GENERAL_ADVICE',
      toolResults: [{
        toolName: 'create_micro_task',
        result: {
          code: 'PENDING_CONFIRMATION',
          pendingAction: {
            type: 'CREATE_MICRO_TASK',
            requestId: key1,
            candidate: {
              title: '减少含糖饮料',
              category: '健康',
              steps: ['写下今天喝过的饮料', '选无糖饮品替代'],
              stepEstimatedMinutes: [2, 3]
            },
            paths: [
              { label: '记录替换', approach: '先写下再替换。', title: '减少含糖饮料', category: '健康', steps: ['写下今天喝过的饮料', '选无糖饮品替代'], stepEstimatedMinutes: [2, 3] },
              { label: '直接清理', approach: '先收进柜子。', title: '清理含糖饮料', category: '健康', steps: ['把含糖饮料收进柜子', '桌边放装满水的杯子'], stepEstimatedMinutes: [1, 4] }
            ]
          }
        }
      }]
    }),
    createTask: async (payload, reqKey) => {
      requests.push({ payload: structuredClone(payload), reqKey })
      return {
        id: 88, title: payload.title, category: payload.category, status: 'TODO', version: 0,
        createdAt: '2026-12-17T06:00:00Z', updatedAt: '2026-12-17T06:00:00Z',
        completedAt: null, deadlineAt: null,
        estimatedMinutes: 7,
        steps: payload.steps.map((desc, idx) => ({
          id: 900 + idx, stepOrder: idx + 1, description: desc, status: 'TODO',
          completedAt: null, deadlineAt: null, estimatedMinutes: payload.stepEstimatedMinutes?.[idx] ?? null
        }))
      }
    },
    getTask: async () => ({
      id: 88, title: '减少含糖饮料', category: '健康', status: 'TODO', version: 0,
      createdAt: '2026-12-17T06:00:00Z', updatedAt: '2026-12-17T06:00:00Z',
      completedAt: null, deadlineAt: null, estimatedMinutes: 7,
      steps: [
        { id: 900, stepOrder: 1, description: '写下今天喝过的饮料', status: 'TODO', estimatedMinutes: 5 },
        { id: 901, stepOrder: 2, description: '第三步动作', status: 'TODO', estimatedMinutes: 2 }
      ]
    })
  }, { storage, streamChat: true, assistantSession: true, createRequestKey: () => key2 })

  await w.open()
  w.state.description = '减少含糖饮料'
  await w.sendChat()
  w.toggleChatCandidate(key1, 0)
  w.toggleChatCandidate(key1, 1)
  assert.equal(w.state.activeQueueId, expandedPathQueueId(key1, 1))
  assert.deepEqual(w.state.draft.stepEstimatedMinutes, [1, 4])

  w.selectQueueItem(expandedPathQueueId(key1, 0))
  assert.deepEqual(w.state.draft.stepEstimatedMinutes, [2, 3])
  assert.equal(w.setDraftStepEstimate(0, 5), true)
  assert.equal(w.setDraftStepEstimate(0, 721), false)
  assert.deepEqual(w.state.draft.stepEstimatedMinutes, [5, 3])

  w.addStep()
  assert.deepEqual(w.state.draft.stepEstimatedMinutes, [5, 3, null])
  w.state.draft.steps[2] = '第三步动作'
  assert.equal(w.setDraftStepEstimate(2, 2), true)
  w.removeStep(1)
  assert.deepEqual(w.state.draft.steps, ['写下今天喝过的饮料', '第三步动作'])
  assert.deepEqual(w.state.draft.stepEstimatedMinutes, [5, 2])

  const saved = await w.confirm()
  assert.equal(saved.savedId, '88')
  assert.equal(w.state.activeQueueId, expandedPathQueueId(key1, 0))
  assert.deepEqual(requests[0].payload.stepEstimatedMinutes, [5, 2])
})

test('batch confirm stores batchSavedResult without auto-selecting focus', async () => {
  let keySeq = 0
  let seq = 100
  const w = createTaskWorkspace({
    getMe: async () => user,
    createTask: async (payload) => ({
      id: ++seq, title: payload.title, category: 'general', status: 'TODO', version: 0,
      steps: payload.steps.map((d, i) => ({ id: i + 1, stepOrder: i + 1, description: d, status: 'TODO', estimatedMinutes: payload.stepEstimatedMinutes?.[i] ?? null }))
    })
  }, { storage: memoryStorage(), assistantSession: true, createRequestKey: () => `35235885-162c-4cdd-9a1a-e5d3867f350${++keySeq}` })

  await w.open()
  w.addManualQueueItem()
  Object.assign(w.state.draft, { title: '任务甲', steps: ['步骤一', '步骤二'], stepEstimatedMinutes: [2, 3] })
  w.addManualQueueItem()
  Object.assign(w.state.draft, { title: '任务乙', steps: ['步骤一', '步骤二'], stepEstimatedMinutes: [4, 6] })

  await w.confirmSelected()
  assert.equal(w.state.batchSavedResult.items.length, 2)
  assert.deepEqual(w.state.batchSavedResult.items.map(i => [i.id, i.totalMinutes]), [['101', 5], ['102', 10]])
})

test('Assistant, Focus, and Schedule views enforce redesigned UX and safety contracts', () => {
  const assistant = readFileSync(resolve(clientRoot, 'src/views/focusbuddy/Assistant.vue'), 'utf8')
  const focus = readFileSync(resolve(clientRoot, 'src/views/focusbuddy/Focus.vue'), 'utf8')
  const schedule = readFileSync(resolve(clientRoot, 'src/views/focusbuddy/Schedule.vue'), 'utf8')

  // Assistant: no duplicated pre-save summary, no tiled legacy save buttons, no emoji icons
  assert.doesNotMatch(assistant, /保存前核对/)
  assert.doesNotMatch(assistant, /保存并开始专注/)
  assert.doesNotMatch(assistant, /保存并直接做/)
  assert.doesNotMatch(assistant, />仅保存</)
  assert.doesNotMatch(assistant, /[📅▶✓✎]/)
  assert.match(assistant, /isComposing|keyCode === 229/)
  assert.match(assistant, /flushInlineEditors/)
  assert.match(assistant, /startFocusFromSaved/)

  // Focus: reads step estimatedMinutes and respects 120-min max safely
  assert.match(focus, /selectedStep\.value\?\.estimatedMinutes|step\?\.estimatedMinutes/)
  assert.match(focus, /不会修改步骤估时/)

  // Schedule: supports batch taskIds preselection without auto-generating or overwriting
  assert.match(schedule, /route\.query\.taskIds/)
  assert.match(schedule, /preselectedTaskIds/)
  assert.match(schedule, /不会自动覆盖已有计划/)
})
