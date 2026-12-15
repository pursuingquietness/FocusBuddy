<script setup>
import { computed, watch } from 'vue'
import { statusLabels, formatTaskDate, isActionableTask } from '../../constants/focusbuddy.js'
import TaskProgress from './TaskProgress.vue'
import DeadlineLabel from './DeadlineLabel.vue'
import DeadlineOrder from './DeadlineOrder.vue'
import OrderMove from './OrderMove.vue'
import WorkspaceIcon from './WorkspaceIcon.vue'

const props = defineProps({ workspace: Object, filter: String, wide: Boolean, selectedId: Number })
const emit = defineEmits(['select', 'filter'])
const { state } = props.workspace
const filters = ['待推进', '已完成', '已取消', '全部']
const rows = computed(() => state.items.filter(task => {
  if (props.filter === '待推进') return isActionableTask(task)
  if (props.filter === '已完成') return task.status === 'COMPLETED'
  if (props.filter === '已取消') return task.status === 'CANCELLED'
  return true
}))
watch([rows, () => props.selectedId], () => {
  if (props.selectedId && !rows.value.some(task => task.id === props.selectedId)) emit('select', null)
})
function open(event, task, navigate) {
  if (!props.wide || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) {
    return navigate(event)
  }
  event.preventDefault()
  emit('select', task.id)
}
</script>

<template>
  <section class="fp-panel task-index" aria-label="任务列表" :aria-busy="!!state.busy">
    <div class="task-toolbar">
      <div class="task-tabs" role="group" aria-label="筛选已加载任务">
        <button v-for="label in filters" :key="label" :aria-pressed="filter === label"
          @click="emit('filter', label)">{{ label }}</button>
      </div>
      <div class="task-tools">
        <RouterLink class="fb-button" :to="{ name: 'focusbuddy-assistant' }"><WorkspaceIcon name="spark" />AI 拆解</RouterLink>
        <button class="fb-icon-button" title="刷新列表" aria-label="刷新列表" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()">
          <WorkspaceIcon name="reset" />
        </button>
      </div>
    </div>
    <div class="task-options">
      <span v-if="state.listLoaded">已加载 {{ state.items.length }} 项 · 当前显示 {{ rows.length }} 项</span>
      <details class="task-more">
        <summary>排序与更多</summary>
        <div class="fp-actions">
          <DeadlineOrder v-if="state.items.length" label="排序" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode"
            :disabled="!!state.busy || !state.online || !state.listLoaded" @change="workspace.setSort" />
          <button v-if="state.items.length" class="fb-button fb-button-secondary" type="button"
            :disabled="!!state.busy || !state.online || state.taskOrderVersion === null"
            @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排待执行任务</button>
          <RouterLink class="fb-button" :to="{ name: 'focusbuddy-schedule' }">按当前顺序安排日程</RouterLink>
        </div>
        <p v-if="state.items.length" class="fp-caption">
          {{ state.orderMode === 'deadline' ? '未设截止时间排在末尾' : '已完成和已取消的任务显示在待执行任务之后' }}
          <span v-if="state.orderMode === 'custom'"> · 切换到「全部」可移动任务</span>
        </p>
      </details>
    </div>
    <p v-if="state.busy" class="fp-caption" role="status">正在读取任务列表…</p>
    <div v-else-if="state.listLoaded && !state.items.length" class="task-empty">
      <WorkspaceIcon name="tasks" /><h2>还没有任务</h2>
      <p>点击「新建任务」手动填写，或让 AI 帮你拆出第一步。</p>
    </div>
    <p v-else-if="state.listLoaded && !rows.length" class="task-empty" role="status">
      已加载的任务中没有匹配项。{{ state.nextCursor !== null ? '可继续加载更多。' : '' }}
    </p>
    <ul class="fb-task-list">
      <li v-for="(task, index) in rows" :key="task.id" :class="{ selected: selectedId === task.id }">
        <div class="fb-task">
          <RouterLink custom :to="{ name: 'focusbuddy-task', params: { taskId: String(task.id) } }" v-slot="{ href, navigate }">
            <a :id="'task-row-' + task.id" class="fb-task-content" :href="href" :aria-current="selectedId === task.id ? 'true' : undefined"
              @click="open($event, task, navigate)">
              <span class="row-mark" :class="task.status" aria-hidden="true">
                <WorkspaceIcon v-if="task.status === 'COMPLETED'" name="check" />
                <WorkspaceIcon v-if="task.status === 'CANCELLED'" name="close" />
              </span>
              <span class="row-copy">
                <span class="fb-task-title">{{ task.title }}</span>
                <span class="fb-task-meta">
                  <span>{{ statusLabels[task.status] || task.status }}</span>
                  <TaskProgress :completed="task.completedStepCount" :total="task.totalStepCount" compact />
                  <span v-if="task.category">{{ task.category }}</span>
                  <DeadlineLabel v-if="task.deadlineAt" :deadline="task.deadlineAt" :actionable="isActionableTask(task)" />
                  <span v-else-if="task.createdAt">创建于 {{ formatTaskDate(task.createdAt) }}</span>
                </span>
              </span>
            </a>
          </RouterLink>
          <RouterLink v-if="isActionableTask(task)" class="fb-button task-focus" :aria-label="'为' + task.title + '安排专注'"
            :to="{ path: '/focusbuddy/focus', query: { taskId: String(task.id) } }"><WorkspaceIcon name="timer" />去专注</RouterLink>
          <RouterLink v-else class="fb-button" :to="{ name: 'focusbuddy-task', params: { taskId: String(task.id) } }">详情</RouterLink>
        </div>
        <OrderMove v-if="filter === '全部' && state.orderMode === 'custom' && isActionableTask(task)" :label="task.title"
          :up="isActionableTask(state.items[index - 1])" :down="isActionableTask(state.items[index + 1])"
          :disabled="!!state.busy || !state.online || state.taskOrderVersion === null"
          @move="workspace.reorder({ action: 'MOVE', id: task.id, direction: $event })" />
      </li>
    </ul>
    <button v-if="state.nextCursor !== null" class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online"
      @click="workspace.loadTasks({ more: true })">加载更多</button>
  </section>
</template>

<style scoped>
.task-index { padding-block: 20px; }
.task-toolbar, .task-options, .task-tools, .task-tabs { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.task-toolbar, .task-options { justify-content: space-between; }
.task-tabs button { padding: 8px 14px; color: var(--fb-text-muted); font-size: 14px; border-radius: 24px; }
.task-tabs button[aria-pressed=true] { background: #dfecfc; color: #285381; font-weight: 600; }
.task-tools { margin-left: auto; }
.task-tools .fb-button, .fb-task .fb-button { color: var(--fb-primary); }
.task-options { margin: 10px 0 14px; padding-inline: 4px; font-size: 13px; color: var(--fb-text-muted); }
.task-more summary { cursor: pointer; padding-block: 6px; }
.task-more[open] { flex-basis: 100%; }
.task-more[open] .fp-actions { margin-top: 6px; }
.task-empty { padding: 60px 10px; text-align: center; color: var(--fb-text-muted); }
.task-empty h2 { margin: 8px 0; }
.fb-task-list { list-style: none; display: block; padding: 0; margin-bottom: 10px; }
.fb-task-list li { border-top: 1px solid var(--fb-border); }
.fb-task-list .fb-task { align-items: center; padding: 4px 8px; border: none; background: transparent; border-radius: 12px; }
.fb-task-list .fb-task:hover, .fb-task-list .fb-task:focus-within { background: var(--fb-editor-bg); }
.fb-task-list .selected .fb-task { background: #eaf3ff; box-shadow: inset 3px 0 var(--fb-primary); }
.fb-task-content { display: flex; align-items: center; gap: 16px; padding: 14px 6px; min-width: 0; }
.row-copy { min-width: 0; overflow-wrap: anywhere; }
.row-mark { display: grid; place-items: center; width: 16px; height: 16px; border-radius: 50%; border: 2px solid var(--fb-editor-hover); flex: none; }
.row-mark.IN_PROGRESS { background: var(--fb-primary); box-shadow: inset 0 0 0 3px white; border-color: var(--fb-primary); }
.row-mark.COMPLETED { color: var(--fb-success-text); border-color: var(--fb-success-border); background: var(--fb-success-bg); }
.row-mark.CANCELLED { color: var(--fb-text-muted); border-color: var(--fb-border-strong); }
.row-mark svg { width: 12px; height: 12px; }
.fb-task-meta { font-size: 13px; gap: 3px 12px; margin-top: 5px; }
@media (max-width: 760px) {
  .task-tabs { gap: 2px; }
  .task-tabs button { padding-inline: 8px; }
  .fb-task-list .fb-task { padding-inline: 2px; gap: 4px; }
  .fb-task .fb-button { padding-inline: 6px; font-size: 12px; }
  .fb-task-content { gap: 8px; }
}
</style>
