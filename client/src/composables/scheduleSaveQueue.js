export function createScheduleSaveQueue({
  saveWindows, saveEdit, revalidateBlocks = () => true, onCommitted, onConflict, onError, onStateChange
}) {
  let epoch = 0, generation = 0
  let pendingWindows = null, pendingEdit = null, inFlight = null
  let saveState = 'idle', uncertain = false
  let running = null

  const hasPending = () => !!(pendingWindows || pendingEdit || inFlight)
  const getState = () => ({ epoch, generation, saveState, pendingWindows, pendingEdit, inFlight, uncertain })
  function publish(state) {
    saveState = state
    onStateChange?.(getState())
  }

  function fail(request, error, sent) {
    const { action } = request
    // A newer payload of the same type supersedes the failed request.
    if (action === 'WINDOWS') pendingWindows ??= request
    else pendingEdit ??= request
    inFlight = null
    running = null
    const status = error?.response?.status ?? null
    if (sent && (status === 409 || !error?.response)) {
      uncertain = true
      publish('uncertain')
      onConflict?.({ action, status, error, pending: {
        windows: pendingWindows?.windows ?? null, blocks: pendingEdit?.blocks ?? null
      } })
    } else {
      publish('error')
      onError?.({ action, error })
    }
  }

  async function drain(startEpoch) {
    while (pendingWindows || pendingEdit) {
      const request = pendingWindows ?? pendingEdit
      const { action } = request
      if (action === 'EDIT') {
        try {
          const valid = await revalidateBlocks(request.blocks)
          if (epoch !== startEpoch) return
          if (pendingWindows || pendingEdit !== request) continue
          if (valid === false || valid?.ok === false || valid?.valid === false) {
            throw new Error(valid?.message || '日程已变化，请检查时间块后重试。')
          }
        } catch (error) {
          if (epoch !== startEpoch) return
          if (pendingWindows || pendingEdit !== request) continue
          return fail(request, error, false)
        }
      }
      if (action === 'WINDOWS') pendingWindows = null
      else pendingEdit = null
      inFlight = request
      publish('saving')
      if (epoch !== startEpoch) return
      let result
      try {
        result = await (action === 'WINDOWS' ? saveWindows(request.windows) : saveEdit(request.blocks))
      } catch (error) {
        if (epoch === startEpoch) fail(request, error, true)
        return
      }
      if (epoch !== startEpoch) return
      inFlight = null
      await onCommitted?.({ action, result, isLatest: !pendingWindows && !pendingEdit })
      if (epoch !== startEpoch) return
    }
    running = null
    publish('saved')
  }

  function flush() {
    if (running) return running
    if (uncertain || saveState === 'error' || !hasPending()) return Promise.resolve()
    // Install the shared promise before synchronous save/state callbacks can enqueue.
    let start
    const completion = new Promise(resolve => { start = resolve })
    running = completion
    start(drain(epoch))
    return completion
  }

  function enqueue(action, payload) {
    const request = { action, generation: ++generation, ...payload }
    if (action === 'WINDOWS') pendingWindows = request
    else pendingEdit = request
    publish(uncertain ? 'uncertain' : 'saving')
    return flush()
  }

  function retry() {
    if (!uncertain && hasPending()) publish('saving')
    return flush()
  }

  function reset() {
    epoch++
    generation = 0
    pendingWindows = pendingEdit = inFlight = running = null
    uncertain = false
    publish('idle')
  }

  return {
    enqueueWindows: windows => enqueue('WINDOWS', { windows }),
    enqueueEdit: blocks => enqueue('EDIT', { blocks }),
    flush, retry, reset, getState, hasPending
  }
}
