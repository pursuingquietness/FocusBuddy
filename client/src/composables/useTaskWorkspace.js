import { onBeforeUnmount, watch } from 'vue'
import api from '../api/focusbuddy.js'
import { createTaskWorkspace } from './taskWorkspace.js'

// 保持旧版按用户隔离的 sessionStorage 请求键，迁移不清空未知提交结果。
export function useTaskWorkspace({ taskId = () => undefined, onSaved = () => {}, list = false, deadlineScope, streamChat = false, assistantSession = false } = {}) {
  const workspace = createTaskWorkspace(api, {
    storage: {
      getItem: key => window.sessionStorage.getItem(key),
      setItem: (key, value) => window.sessionStorage.setItem(key, value),
      removeItem: key => window.sessionStorage.removeItem(key),
      get length() { return window.sessionStorage.length },
      key: index => window.sessionStorage.key(index)
    },
    initiallyOnline: navigator.onLine,
    onSaved, deadlineScope, streamChat, assistantSession,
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
  onBeforeUnmount(() => {
    stopPersisting?.()
    workspace.dispose()
    window.removeEventListener('online', networkChanged)
    window.removeEventListener('offline', networkChanged)
  })
  return workspace
}
