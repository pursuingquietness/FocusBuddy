import test from 'node:test'
import assert from 'node:assert/strict'
import { readChatEvents } from '../src/api/chatStream.js'

function body(source, step = 3) {
  const bytes = new TextEncoder().encode(source)
  return new ReadableStream({
    start(controller) {
      for (let i = 0; i < bytes.length; i += step) controller.enqueue(bytes.slice(i, i + step))
      controller.close()
    }
  })
}

test('decodes split UTF-8 and CRLF frames and forwards stages, deltas and tools before done', async () => {
  const seen = []
  const thinking = { stage: 'THINKING', round: 1, code: null, elapsedMs: 0 }
  const finalizing = { stage: 'FINALIZING', round: 1, code: 'EVIDENCE_VERIFIED', elapsedMs: 140 }
  const result = await readChatEvents(body(': ready\r\n\r\n'
    + `event: stage\r\ndata: ${JSON.stringify(thinking)}\r\n\r\n`
    + 'event: reasoning\r\ndata: {"round":1,"text":"分析"}\r\n\r\n'
    + 'event: delta\r\ndata: {"text":"先打开"}\r\n\r\n'
    + 'event: tool\ndata: {"toolName":"get_task_status",\ndata: "phase":"running"}\n\n'
    + `event: stage\r\ndata: ${JSON.stringify(finalizing)}\r\n\r\n`
    + 'event: done\ndata: {"reply":"先打开"}\n\n', 1), event => seen.push(event))
  assert.deepEqual(seen, [
    { type: 'stage', data: thinking },
    { type: 'reasoning', data: { round: 1, text: '分析' } },
    { type: 'delta', data: { text: '先打开' } },
    { type: 'tool', data: { toolName: 'get_task_status', phase: 'running' } },
    { type: 'stage', data: finalizing }
  ])
  assert.deepEqual(result, { reply: '先打开' })
})

test('stage frames enforce the 64 KB limit', async () => {
  const source = `event: stage\ndata: {"stage":"THINKING","padding":"${'x'.repeat(65536)}"}\n\n`
  for (const step of [4096, source.length]) {
    await assert.rejects(readChatEvents(body(source, step), () => assert.fail('Oversized frame was forwarded')),
      { code: 'INVALID_CHAT_RESPONSE' })
  }
})

test('rejects malformed or non-object stage JSON and unknown event types', async () => {
  for (const frame of ['stage\ndata: null', 'stage\ndata: []', 'stage\ndata: "THINKING"', 'stage\ndata: {', 'debug\ndata: {}']) {
    await assert.rejects(readChatEvents(body(`event: ${frame}\n\n`), () => assert.fail('Invalid frame was forwarded')),
      { code: 'INVALID_CHAT_RESPONSE' })
  }
})

test('rejects disconnect and server error even after an incremental reply', async () => {
  const part = 'event: delta\ndata: {"text":"provisional"}\n\n'
  await assert.rejects(readChatEvents(body(part)), { code: 'STREAM_INTERRUPTED' })
  await assert.rejects(readChatEvents(body(part + 'event: app_error\ndata: {"code":"MODEL_TIMEOUT","message":"private"}\n\n')),
    error => error.code === 'MODEL_TIMEOUT' && !error.message.includes('private'))
})

test('normalizes a transport error after a delta as an interrupted stream', async () => {
  let reads = 0
  const seen = []
  const broken = new ReadableStream({
    pull(controller) {
      if (reads++ === 0) controller.enqueue(new TextEncoder().encode('event: delta\ndata: {"text":"preview"}\n\n'))
      else controller.error(new TypeError('fixture network error'))
    }
  })
  await assert.rejects(readChatEvents(broken, event => seen.push(event)), { code: 'STREAM_INTERRUPTED' })
  assert.deepEqual(seen, [{ type: 'delta', data: { text: 'preview' } }])
})

test('cancels the reader on a terminal reply without waiting for the socket to close', async () => {
  let cancelled = false
  const open = new ReadableStream({
    start(controller) {
      controller.enqueue(new TextEncoder().encode('event: done\ndata: {"reply":"ok"}\n\n'))
    },
    cancel() { cancelled = true }
  })
  assert.deepEqual(await readChatEvents(open), { reply: 'ok' })
  assert.equal(cancelled, true)
})


test('reasoning frames retain strict size and JSON object validation', async () => {
  const oversized = `event: reasoning\ndata: {"text":"${'x'.repeat(65536)}"}\n\n`
  await assert.rejects(readChatEvents(body(oversized, 4096)), { code: 'INVALID_CHAT_RESPONSE' })
  for (const data of ['null', '[]', '"text"', '{']) {
    await assert.rejects(readChatEvents(body(`event: reasoning\ndata: ${data}\n\n`)), { code: 'INVALID_CHAT_RESPONSE' })
  }
})
