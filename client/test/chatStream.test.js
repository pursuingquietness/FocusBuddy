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

test('decodes split UTF-8 and CRLF SSE frames and reports deltas before the terminal reply', async () => {
  const seen = []
  const result = await readChatEvents(body(': ready\r\n\r\nevent: delta\r\ndata: {"text":"先打开"}\r\n\r\n'
    + 'event: tool\ndata: {"toolName":"get_task_status",\ndata: "phase":"running"}\n\n'
    + 'event: done\ndata: {"reply":"先打开"}\n\n'), event => seen.push(event))
  assert.deepEqual(seen, [
    { type: 'delta', data: { text: '先打开' } },
    { type: 'tool', data: { toolName: 'get_task_status', phase: 'running' } }
  ])
  assert.deepEqual(result, { reply: '先打开' })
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
