import { DRAFT_SHELF } from './draftShelf.js'
import { inject, onBeforeUnmount, watch } from 'vue'
import api from '../api/focusbuddy.js'
import { createTaskWorkspace } from './taskWorkspace.js'

// 保持旧版按用户隔离的 sessionStorage 请求键，迁移不清空未知提交结果。
export function useTaskWorkspace({ taskId = () => undefined, onSaved = () => {}, list = false, deadlineScope, streamChat = false, assistantSession = false, manual = false } = {}) {
  const shelf = inject(DRAFT_SHELF, null)
  const manualId = manual ? crypto.randomUUID() : null
  const workspace = createTaskWorkspace(api, {
    storage: {
      getItem: key => window.sessionStorage.getItem(key),
      setItem: (key, value) => window.sessionStorage.setItem(key, value),
      removeItem: key => window.sessionStorage.removeItem(key),
      get length() { return window.sessionStorage.length },
      key: index => window.sessionStorage.key(index)
    },
    initiallyOnline: navigator.onLine,
    onSaved, deadlineScope, streamChat, assistantSession, manualId, shelf: manual || assistantSession ? shelf : null,
    chatJobs: streamChat && import.meta.env?.DEV && import.meta.env.VITE_FOCUSBUDDY_AGENT_JOBS_ENABLED === 'true',
    suggestionJobs: import.meta.env?.DEV && import.meta.env.VITE_FOCUSBUDDY_TASK_SUGGESTION_JOBS_ENABLED === 'true'
  })
  const networkChanged = () => workspace.setOnline(navigator.onLine)
  window.addEventListener('online', networkChanged)
  window.addEventListener('offline', networkChanged)
  if (list) workspace.loadTasks()
  else watch(taskId, id => workspace.open(id), { immediate: true })
  const stopPersisting = assistantSession
    ? watch([() => workspace.state.draft, () => workspace.state.description], workspace.persistAssistantSession, { deep: true })
    : null
  if (shelf && (manual || assistantSession)) {
    const state = workspace.state
    watch([() => state.draft, () => state.activeQueueId], () => {
      if (!shelf.state.enabled || !state.user || String(state.user.id) !== String(shelf.owner)
          || state.pending || state.savedTask || state.recoveryError || state.busy === 'saving') return
      const item = manual ? { id: manualId, source: 'manual', status: 'pending', paths: [{ draft: state.draft }] }
        : state.candidateQueue.find(row => row.id === state.activeQueueId)
      if (!item) return
      // The session watcher may not have copied the latest input into the queue yet.
      const paths = item.paths.map((path, index) => index === (item.selectedPathIndex ?? 0)
        ? { ...path, draft: state.draft } : path)
      if (state.draft.title || state.draft.steps.some(Boolean) || shelf.state.rows.some(row => row.item.id === item.id)) {
        void shelf.write({ ...item, paths })
      }
    }, { deep: true })
  }
  onBeforeUnmount(() => {
    stopPersisting?.()
    workspace.dispose()
    window.removeEventListener('online', networkChanged)
    window.removeEventListener('offline', networkChanged)
  })
  return workspace
}
