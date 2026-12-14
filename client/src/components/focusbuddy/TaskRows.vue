<script setup>
import { computed, ref } from 'vue'
import { statusLabels, formatTaskDate, isActionableTask } from '../../constants/focusbuddy.js'
import DeadlineLabel from './DeadlineLabel.vue'
import OrderMove from './OrderMove.vue'

const props = defineProps({ workspace: Object, filterable: Boolean })
const { state } = props.workspace
const filters = ['待推进', '已完成', '已取消', '全部']
const filter = ref(props.filterable ? '待推进' : '全部')
const rows = computed(() => state.items.filter(task => {
  if (filter.value === '待推进') return isActionableTask(task)
  if (filter.value === '已完成') return task.status === 'COMPLETED'
  if (filter.value === '已取消') return task.status === 'CANCELLED'
  return true
}))
</script>

<template>
  <div v-if="filterable && state.items.length">
    <div class="fp-actions" role="group" aria-label="筛选已加载任务">
      <button v-for="label in filters" :key="label" class="fb-button" :class="{ 'fb-button-primary': label === filter }"
        :aria-pressed="filter === label" @click="filter = label">{{ label }}</button>
    </div>
    <p class="fp-caption">仅筛选已加载的 {{ state.items.length }} 项 · 当前显示 {{ rows.length }} 项</p>
    <p v-if="!rows.length" role="status">已加载的任务中没有匹配项。{{ state.nextCursor !== null ? '可继续加载更多。' : '' }}</p>
  </div>
  <div class="fb-task-list">
    <div v-for="(task, index) in rows" :key="task.id">
      <div class="fb-task">
        <RouterLink class="fb-task-content" :to="{ name: 'focusbuddy-task', params: { taskId: String(task.id) } }">
          <span class="fb-task-title">{{ task.title }}</span>
          <span class="fb-task-meta"><span class="fb-badge" :class="task.status === 'IN_PROGRESS' ? 'fb-badge-success' : task.status === 'CANCELLED' ? 'fb-badge-danger' : ''">{{ statusLabels[task.status] || task.status }}</span>
            <DeadlineLabel :deadline="task.deadlineAt" :actionable="isActionableTask(task)" />
            <span>{{ formatTaskDate(task.createdAt) }}</span><span v-if="task.category">{{ task.category }}</span>
          </span>
        </RouterLink>
        <RouterLink v-if="isActionableTask(task)" class="fb-button fb-button-secondary"
          :to="{ path: '/focusbuddy/focus', query: { taskId: String(task.id) } }">去专注</RouterLink>
      </div>
      <OrderMove v-if="filter === '全部' && state.orderMode === 'custom' && isActionableTask(task)" :label="task.title"
        :up="isActionableTask(state.items[index - 1])" :down="isActionableTask(state.items[index + 1])"
        :disabled="!!state.busy || !state.online || state.taskOrderVersion === null"
        @move="workspace.reorder({ action: 'MOVE', id: task.id, direction: $event })" />
    </div>
  </div>
  <button v-if="state.nextCursor !== null" class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online"
    @click="workspace.loadTasks({ more: true })">加载更多</button>
</template>

<style scoped>
.fb-task-content { text-decoration: none; overflow-wrap: anywhere; }
.fb-task-content:hover .fb-task-title { text-decoration: underline; }
.fb-task-meta { flex-wrap: wrap; }
.fb-task-list { margin-block: 12px; }
</style>
