import { reactive } from 'vue'
import { isTrustedUser } from '../api/focusbuddy.js'

const storageKey = owner => 'focusbuddy:task-feedback:v1:' + owner
const validId = id => (typeof id === 'number' || typeof id === 'string' && /^[1-9]\d*$/.test(id))
  && Number.isSafeInteger(Number(id)) && Number(id) > 0
const uuid = key => typeof key === 'string' && /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(key)
const same = (a, b) => a.taskId === b.taskId && a.key === b.key
const initial = () => ({ user: null, owner: null, supportsKeysByTask: {}, pending: [], retryKeys: {},
  busy: false, error: '', notice: '' })
const problem = code => Object.assign(new Error(code), { code })
const uncertain = '尚未查到对应记录，原请求结果仍不确定。'

export function createTaskFeedback(api, { storage, createRequestKey = () => crypto.randomUUID() }) {
  const state = reactive(initial())
  const running = new Set()
  let generation = 0
  let accessLost = false

  function reset() {
    generation++
    accessLost = false
    running.clear()
    Object.assign(state, initial())
  }

  function read(owner) {
    try {
      const raw = storage.getItem(storageKey(owner))
      if (raw == null) return []
      const entries = JSON.parse(raw)
      if (!Array.isArray(entries) || entries.some(item => !Number.isSafeInteger(item?.taskId) || item.taskId <= 0
          || item.sessionId != null || typeof item.reportedStarted !== 'boolean'
          || (item.key != null && !uuid(item.key)))) throw problem('STORAGE')
      return entries.map(({ taskId, reportedStarted, key }) => ({ taskId, reportedStarted, key: key ?? null }))
    } catch { throw problem('STORAGE') }
  }

  // Merge against the latest tab snapshot so another task can finish independently.
  function update(entry, add) {
    const entries = read(state.owner)
    if (add && entries.some(item => item.taskId === entry.taskId || (entry.key && item.key === entry.key))) {
      state.pending = entries
      throw problem('PENDING')
    }
    const next = add ? [...entries, entry] : entries.filter(item => !same(item, entry))
    try {
      const name = storageKey(state.owner)
      const raw = JSON.stringify(next)
      storage.setItem(name, raw)
      if (storage.getItem(name) !== raw) throw problem('STORAGE')
    } catch { throw problem('STORAGE') }
    state.pending = next
    if (!add && entry.key) delete state.retryKeys[entry.key]
  }

  function setSupportsKeys(taskId, supported) {
    if (!validId(taskId)) return
    state.supportsKeysByTask[taskId] = supported === true
    if (supported !== true) {
      for (const entry of state.pending) {
        if (entry.taskId === Number(taskId) && entry.key) state.retryKeys[entry.key] = false
      }
    }
  }

  async function identify(current, signal, expected, restore = true) {
    const user = await api.getMe({ signal })
    if (!current()) return false
    if (!isTrustedUser(user)) throw problem('FORBIDDEN')
    const owner = String(user.id)
    if ((expected != null && String(expected) !== owner) || (state.owner && state.owner !== owner)) {
      throw problem('IDENTITY_CHANGED')
    }
    accessLost = false
    state.user = user
    state.owner = owner
    if (restore) state.pending = read(owner)
    return true
  }

  function fail(error) {
    const status = error.response?.status
    if ([401, 403].includes(status) || ['IDENTITY_CHANGED', 'FORBIDDEN'].includes(error.code)) {
      reset()
      accessLost = true
      state.error = '账号或权限已变化，请刷新任务后再试。'
      return
    }
    state.error = ({
      STORAGE: '无法安全读写本标签页的反馈记录，请检查浏览器存储后再核对。',
      PENDING: '已有反馈待核对，请先确认原请求。',
      INVALID: '任务或反馈内容无效。',
      MISMATCH: '反馈响应与请求不符，结果仍待核对。'
    })[error.code] || ({
      400: '反馈内容无效，请刷新任务。', 404: '任务不存在或已不可用。',
      409: '任务已结束或反馈请求冲突，请刷新任务后核对。'
    })[status] || '请求未完成，请检查网络并核对反馈记录。'
  }

  async function load(taskId, { signal, owner } = {}) {
    const version = generation
    const current = () => version === generation && !signal?.aborted
    try {
      if (!validId(taskId)) throw problem('INVALID')
      if (!current() || !await identify(current, signal, owner, false)) return
      // Keep history readable even when this tab cannot access sessionStorage.
      state.error = ''
      try { state.pending = read(state.owner) } catch (error) { fail(error) }
      const page = await api.listFeedback(Number(taskId), { signal })
      if (!current() || !await identify(current, signal, owner, false)) return
      setSupportsKeys(taskId, page?.supportsRequestKeys)
      return page
    } catch (error) {
      if (current()) fail(error)
    }
  }

  async function run(id, action) {
    if (!validId(id)) return fail(problem('INVALID'))
    const taskId = Number(id)
    if (running.has(taskId)) return
    const version = generation
    const current = () => version === generation
    running.add(taskId)
    state.busy = true
    state.error = state.notice = ''
    try {
      if (await identify(current) && current()) return await action(taskId, current)
    } catch (error) {
      if (current()) fail(error)
    } finally {
      if (current()) {
        running.delete(taskId)
        state.busy = running.size > 0
      }
    }
  }

  function accept(row, entry) {
    if (row?.taskId !== entry.taskId || row.sessionId != null || row.reportedStarted !== entry.reportedStarted) {
      throw problem('MISMATCH')
    }
    update(entry, false)
    state.notice = entry.reportedStarted ? '已记录「有开始」。' : '已记录「还没有」。'
    return row
  }

  async function post(entry, current, retry) {
    const { taskId, reportedStarted, key } = entry
    let row
    try {
      row = await api.reportFeedback(taskId, { reportedStarted }, key ? { requestId: key } : {})
    } catch (error) {
      if (current() && !retry && [400, 401, 403, 404, 409].includes(error.response?.status)) {
        try { update(entry, false) } catch (storageError) {
          if (![401, 403].includes(error.response.status)) throw storageError
        }
      }
      throw error
    }
    if (current()) return accept(row, entry)
  }

  function submit(taskId, reportedStarted) {
    return run(taskId, (id, current) => {
      if (typeof reportedStarted !== 'boolean') throw problem('INVALID')
      if (state.pending.some(item => item.taskId === id)) throw problem('PENDING')
      const keyed = state.supportsKeysByTask[id] === true
      const key = keyed ? createRequestKey() : null
      if (keyed && !uuid(key)) throw problem('STORAGE')
      const entry = { taskId: id, reportedStarted, key }
      update(entry, true)
      return post(entry, current, false)
    })
  }

  function check(keyOrTaskId, retry = false) {
    const find = () => state.pending.find(item => item.key ? item.key === keyOrTaskId :
      validId(keyOrTaskId) && item.taskId === Number(keyOrTaskId))
    const pending = find()
    if (!pending) return
    return run(pending.taskId, async (taskId, current) => {
      const entry = find()
      if (!entry || !same(entry, pending) || entry.reportedStarted !== pending.reportedStarted) return
      const { key } = entry
      if (key) {
        state.retryKeys[key] = false
        let row
        try {
          row = await api.getFeedbackRequest(taskId, key)
        } catch (error) {
          if (!current() || error.response?.status !== 404) throw error
          state.notice = uncertain
          const page = await api.listFeedback(taskId)
          if (!current() || !await identify(current)) return
          setSupportsKeys(taskId, page?.supportsRequestKeys)
          state.retryKeys[key] = page?.supportsRequestKeys === true
          if (!state.retryKeys[key]) state.notice += '服务端未声明请求号保护，不能重试。'
          else if (retry && current() && find()?.taskId === taskId && find()?.reportedStarted === entry.reportedStarted) {
            return post(entry, current, true)
          }
          return
        }
        if (current()) return accept(row, entry)
      } else {
        const page = await api.listFeedback(taskId)
        if (!current()) return
        setSupportsKeys(taskId, page?.supportsRequestKeys)
        state.notice = '已读取近期反馈。原请求没有请求号保护，无法确认对应记录，不能安全重试。'
      }
    })
  }

  return { state, load, setSupportsKeys, submit, check, reset, get accessLost() { return accessLost } }
}
