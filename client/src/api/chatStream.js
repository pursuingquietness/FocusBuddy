export const streamError = code => Object.assign(new Error(code), { code })

// Fetch supports POST with CSRF and cancellation. Decode bytes before splitting SSE lines.
export async function readChatEvents(body, onEvent = () => {}) {
  if (!body) throw streamError('STREAM_INTERRUPTED')
  const reader = body.getReader()
  const decoder = new TextDecoder()
  let pending = ''
  let type = ''
  let data = []
  let size = 0
  try {
    while (true) {
      const read = await reader.read().catch(() => { throw streamError('STREAM_INTERRUPTED') })
      if (read.done) throw streamError('STREAM_INTERRUPTED')
      pending += decoder.decode(read.value, { stream: true })
      while (pending.length) {
        const end = pending.search(/[\r\n]/)
        if (end < 0 || (pending[end] === '\r' && end === pending.length - 1)) break
        const line = pending.slice(0, end)
        const separator = pending[end] === '\r' && pending[end + 1] === '\n' ? 2 : 1
        pending = pending.slice(end + separator)
        size += line.length
        if (size > 65536) throw streamError('INVALID_CHAT_RESPONSE')
        if (!line) {
          if (data.length) {
            let value
            try { value = JSON.parse(data.join('\n')) } catch { throw streamError('INVALID_CHAT_RESPONSE') }
            if (!value || typeof value !== 'object' || Array.isArray(value)) throw streamError('INVALID_CHAT_RESPONSE')
            if (type === 'done') return value
            if (type === 'app_error') {
              const code = typeof value.code === 'string' && /^[A-Z_]{1,40}$/.test(value.code) ? value.code : 'INVALID_CHAT_RESPONSE'
              throw Object.assign(streamError(code), { data: value })
            }
            if (type !== 'delta' && type !== 'tool' && type !== 'stage' && type !== 'reasoning') throw streamError('INVALID_CHAT_RESPONSE')
            onEvent({ type, data: value })
          }
          type = ''
          data = []
          size = 0
        } else if (line.startsWith('event:')) {
          type = line.slice(6).trimStart()
        } else if (line.startsWith('data:')) {
          data.push(line.slice(line[5] === ' ' ? 6 : 5))
        }
      }
      if (pending.length + size > 65536) throw streamError('INVALID_CHAT_RESPONSE')
    }
  } finally {
    try { await reader.cancel() } catch { /* The upstream stream may already be closed. */ }
    reader.releaseLock()
  }
}
