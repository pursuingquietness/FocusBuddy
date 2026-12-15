<script setup>
import { computed, inject, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRouter } from 'vue-router'
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import TaskRows from '../../components/focusbuddy/TaskRows.vue'
import TaskPreview from '../../components/focusbuddy/TaskPreview.vue'
import ManualTask from '../../components/focusbuddy/ManualTask.vue'

const router = useRouter()
const workspace = useTaskWorkspace({ list: true, deadlineScope: 'task' })
const state = workspace.state
const manual = ref(false)
const memory = inject('taskListReturn')
const previous = memory.snapshot
memory.snapshot = null
const filter = ref(previous?.filter ?? '待推进')
const selectedId = ref(null)
const desktop = window.matchMedia('(min-width: 1101px)')
const wide = ref(desktop.matches)
const selected = computed(() => wide.value && state.user && state.items.find(task => task.id === selectedId.value))
function resize() { wide.value = desktop.matches }
desktop.addEventListener('change', resize)
let leaving = false
onBeforeUnmount(() => {
  leaving = true
  desktop.removeEventListener('change', resize)
})

onBeforeRouteLeave(to => {
  if (to.name !== 'focusbuddy-task' || !state.user) return
  memory.snapshot = {
    filter: filter.value, top: memory.pageScroll.value.scrollTop,
    count: state.items.length, id: Number(to.params.taskId), owner: state.user.id
  }
})

// Re-read the original page range with fresh cursors so detail edits remain visible.
const restoring = ref(!!previous)
watch(() => state.busy, async busy => {
  if (busy || !restoring.value) return
  restoring.value = false
  if (!state.listLoaded || state.user?.id !== previous.owner) return
  const cursors = new Set()
  while (state.items.length < previous.count && state.nextCursor && !cursors.has(state.nextCursor)) {
    cursors.add(state.nextCursor)
    const before = state.items.length
    await workspace.loadTasks({ more: true })
    if (leaving || state.error || state.items.length <= before || state.user?.id !== previous.owner) break
  }
  if (leaving || state.user?.id !== previous.owner) return
  selectedId.value = previous.id
  await nextTick()
  if (!leaving) memory.pageScroll.value.scrollTop = previous.top
})

async function closePreview() {
  const id = selectedId.value
  selectedId.value = null
  await nextTick()
  document.getElementById('task-row-' + id)?.focus({ preventScroll: true })
}
</script>

<template>
  <ManualTask v-if="manual && state.user" :owner="state.user.id" @close="manual = false"
    @saved="router.push({ name: 'focusbuddy-task', params: { taskId: $event } })" />
  <div class="fp-page">
    <PageHeading title="我的任务">
      <button class="fb-button fb-button-primary" :disabled="!state.user" @click="manual = true">
        <WorkspaceIcon name="plus" />新建任务
      </button>
    </PageHeading>
    <div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div>
    <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
    <div class="task-board" :class="{ 'has-selection': selected }">
      <TaskRows :workspace="workspace" :wide="wide" :filter="filter" :selected-id="selected?.id"
        @filter="filter = $event; selectedId = null" @select="selectedId = $event" />
      <TaskPreview v-if="selected" :task="selected" :owner="state.user.id" :online="state.online"
        @close="closePreview" />
    </div>
  </div>
</template>

<style scoped>
.task-board { display: grid; grid-template-columns: minmax(0, 1fr); align-items: start; gap: 28px; }
.task-board.has-selection { grid-template-columns: minmax(0, 1fr) clamp(300px, 26vw, 390px); }
</style>
