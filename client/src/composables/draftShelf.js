import { reactive, onBeforeUnmount } from 'vue'
import { readStoredQueueItem } from './taskWorkspace.js'

export const DRAFT_SHELF = Symbol('draft shelf')
const failure = code => Object.assign(new Error(code), { code })
const prefixFor = owner => 'focusbuddy:drafts:v1:' + owner + ':'

// Retain only editable fields and the identifiers required by the original confirmation flow.
export function draftCopy(item) {
  return readStoredQueueItem({ id: item.id, source: item.source, requestId: item.requestId,
    sourceRequestId: item.sourceRequestId, pathIndex: item.pathIndex, durable: item.durable,
    status: 'pending', checked: false, selectedPathIndex: item.selectedPathIndex,
    paths: item.paths.map(path => ({ label: '', approach: '', draft: path.draft })) })
}

export function createShelf(owner, storage, locks, uuid = () => crypto.randomUUID()) {
  const prefix = prefixFor(owner)
  const gate = prefix + 'enabled'
  const key = id => prefix + 'draft:' + id
  const state = reactive({ enabled: false, rows: [], error: '', conflicts: [], revoked: false })
  const versions = new Map()
  let generation = null
  const keys = () => Array.from({ length: storage.length }, (_, i) => storage.key(i)).filter(k => k?.startsWith(prefix + 'draft:'))
  const read = id => JSON.parse(storage.getItem(key(id)))
  function refresh() {
    try {
      const actual = storage.getItem(gate)
      if (generation && actual !== generation) {
        state.revoked = true
        versions.clear()
      }
      generation = actual
      state.enabled = !!generation && !state.revoked
      state.rows = state.enabled ? keys().flatMap(name => {
        const row = JSON.parse(storage.getItem(name))
        if (!row?.item || row.generation !== generation || key(row.item.id) !== name) return []
        return [{ item: draftCopy(row.item), version: row.version, time: row.time }]
      }) : []
    } catch { state.rows = []; state.error = '本机草稿读取失败，当前标签页内容仍保留。' }
  }
  refresh()
  function locked(fn) {
    if (!locks) return Promise.reject(failure('LOCAL_STORAGE'))
    return locks.request(prefix, fn)
  }
  async function configure(enabled) {
    try {
      await locked(() => {
        if (enabled) {
          if (state.revoked) throw failure('DRAFT_CONFLICT')
          storage.setItem(gate, storage.getItem(gate) || uuid())
        } else {
          for (const name of keys()) storage.removeItem(name)
          storage.removeItem(gate)
        }
        generation = null
        versions.clear()
        state.error = ''
        state.conflicts = []
        refresh()
      })
      return true
    } catch { state.error = '本机草稿设置或清理失败，请检查存储权限后重试。'; return false }
  }
  function check(id, expected) {
    if (!generation || storage.getItem(gate) !== generation) throw failure('DRAFT_CONFLICT')
    const row = read(id)
    if (row?.closed || row?.version !== expected) {
      if (!state.conflicts.includes(id)) state.conflicts.push(id)
      refresh()
      throw failure('DRAFT_CONFLICT')
    }
  }
  function accept(id, version) {
    versions.set(id, version)
    state.conflicts = state.conflicts.filter(value => value !== id)
    state.error = ''
  }
  function choose(row) {
    check(row.item.id, row.version)
    accept(row.item.id, row.version)
    return draftCopy(row.item)
  }
  function write(item, replaceVersion) {
    if (!state.enabled || !item || !['pending', 'error', 'discarded'].includes(item.status)) return
    const id = item.id
    const copy = item.status === 'discarded' ? null : draftCopy(item)
    const epoch = generation
    return locked(() => {
      if (!state.enabled || epoch !== generation) return
      const current = read(id)
      if (storage.getItem(gate) !== epoch) throw failure('DRAFT_CONFLICT')
      if (copy && current?.generation === epoch && current.item && JSON.stringify(copy) === JSON.stringify(current.item)) {
        accept(id, current.version)
        return
      }
      check(id, replaceVersion ?? versions.get(id))
      const version = uuid()
      if (copy) storage.setItem(key(id), JSON.stringify({ generation, version, time: Date.now(), item: copy }))
      else storage.removeItem(key(id))
      accept(id, copy ? version : undefined)
      refresh()
    }).catch(error => {
      state.error = error.code === 'DRAFT_CONFLICT'
        ? '另一标签页已修改或提交此草稿，请预览本机版本后选择。'
        : '本机草稿未保存，请检查存储空间。'
    })
  }
  async function rejected(id, item) {
    if (!state.enabled) return
    try {
      await locked(() => {
        if (storage.getItem(gate) !== generation || !read(id)?.closed) return
        const version = uuid()
        storage.setItem(key(id), JSON.stringify({ generation, version, time: Date.now(), item: draftCopy(item) }))
        accept(id, version)
        refresh()
      })
    } catch { state.error = '服务器已拒绝保存，当前编辑仍保留，本机副本恢复失败。' }
  }
  async function beginSubmit(id, persist) {
    if (!state.enabled) {
      if (state.revoked) throw failure('DRAFT_CONFLICT')
      return persist()
    }
    await locked(() => {
      check(id, versions.get(id))
      const undo = persist()
      // A content-free marker prevents an older tab from recreating a submitted draft.
      try { storage.setItem(key(id), JSON.stringify({ generation, closed: true })) }
      catch (error) { undo?.(); throw error }
      refresh()
    })
  }
  return { owner, state, refresh, configure, choose, write, beginSubmit, rejected, prefix }
}

export function useDraftShelf(owner) {
  const storage = {
    get length() { return window.localStorage.length },
    key: i => window.localStorage.key(i),
    getItem: k => window.localStorage.getItem(k),
    setItem: (k, v) => window.localStorage.setItem(k, v),
    removeItem: k => window.localStorage.removeItem(k)
  }
  const shelf = createShelf(owner, storage, navigator.locks)
  function update(event) {
    if (!event.key || event.key.startsWith(shelf.prefix)) shelf.refresh()
  }
  window.addEventListener('storage', update)
  onBeforeUnmount(() => window.removeEventListener('storage', update))
  return shelf
}
