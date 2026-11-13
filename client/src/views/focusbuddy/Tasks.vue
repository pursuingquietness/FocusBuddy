<script setup>
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { statusLabels, formatTaskDate, isActionableTask } from '../../constants/focusbuddy.js'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineOrder from '../../components/focusbuddy/DeadlineOrder.vue'
import DeadlineLabel from '../../components/focusbuddy/DeadlineLabel.vue'
import OrderMove from '../../components/focusbuddy/OrderMove.vue'
const workspace = useTaskWorkspace({ list: true, deadlineScope: 'task' })
const state = workspace.state
</script>

<template>
  <div class="fp-page">
    <header class="fp-page-heading"><div><h1>我的任务</h1><p>看清下一步，一次推进一件事。</p></div><div class="fp-actions"><RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-schedule' }">按当前顺序安排日程</RouterLink><RouterLink class="fb-button fb-button-primary" :to="{ name: 'focusbuddy-assistant' }"><WorkspaceIcon name="plus" />创建任务</RouterLink></div></header>
    <p class="fp-live-identity">{{ state.user ? `本机开发身份 · ${state.user.displayName}` : '正在核对本机开发身份' }}</p>
    <div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div>
    <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
    <div class="fp-master-detail">
      <section aria-label="任务列表" :aria-busy="!!state.busy">
        <div class="fp-panel-heading"><DeadlineOrder label="任务排序方式" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode" :disabled="!!state.busy || !state.online || !state.listLoaded" @change="workspace.setSort" /><button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()">刷新列表</button></div>
        <button class="fb-button fb-button-secondary" type="button" :disabled="!!state.busy || !state.online || state.taskOrderVersion === null || !state.items.length"
          @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排待执行任务</button>
        <p class="fp-caption">{{ state.orderMode === 'deadline' ? '未设截止时间排在末尾' : '已完成和已取消的任务显示在待执行任务之后' }} · 已加载 {{ state.items.length }} 项</p>
        <p v-if="state.busy" class="fp-caption" role="status">{{ state.busy === 'reading' ? '正在读取详情…' : '正在读取列表…' }}</p>
        <div v-if="state.listLoaded && !state.items.length" class="fp-state-panel"><WorkspaceIcon name="tasks" /><h2>还没有任务</h2><p>在 AI 助手中生成建议，或手动填写后确认保存。</p><RouterLink class="fb-button fb-button-primary" :to="{ name: 'focusbuddy-assistant' }">创建第一个任务</RouterLink></div>
        <div v-else class="fp-list">
          <div v-for="(task, index) in state.items" :key="task.id" class="fp-ranked-row">
            <button class="fp-list-row" :class="{ 'is-selected': state.savedTask?.id === task.id }" :aria-pressed="state.savedTask?.id === task.id" :disabled="!!state.busy || !state.online" @click="workspace.selectTask(task.id)"><WorkspaceIcon :name="task.status === 'COMPLETED' ? 'check' : 'tasks'" /><span><strong>{{ task.title }}</strong><small><DeadlineLabel :deadline="task.deadlineAt" :actionable="isActionableTask(task)" /></small><small>{{ formatTaskDate(task.createdAt) }}<template v-if="task.category"> · {{ task.category }}</template></small></span><span class="fb-badge">{{ statusLabels[task.status] || task.status }}</span><WorkspaceIcon name="chevron" /></button>
            <OrderMove v-if="state.orderMode === 'custom' && isActionableTask(task)" :label="task.title"
              :up="isActionableTask(state.items[index - 1])" :down="isActionableTask(state.items[index + 1])"
              :disabled="!!state.busy || !state.online || state.taskOrderVersion === null"
              @move="workspace.reorder({ action: 'MOVE', id: task.id, direction: $event })" />
          </div>
        </div>
        <button v-if="state.nextCursor !== null" class="fb-button fb-button-secondary fp-caption" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks({ more: true })">加载更多</button>
        <p v-if="state.listLoaded && state.items.length && state.nextCursor === null" class="fp-caption">已加载到列表末尾。</p>
      </section>
      <section class="fp-panel" aria-labelledby="task-preview-title">
        <template v-if="state.savedTask"><div class="fp-panel-heading"><span class="fp-overline">任务预览</span><span class="fb-badge">{{ statusLabels[state.savedTask.status] }}</span></div><h2 id="task-preview-title" class="fp-detail-title">{{ state.savedTask.title }}</h2><p class="fp-muted">步骤完成与任务完成分别记录。</p><ol class="fp-step-list"><li v-for="(step, index) in state.savedTask.steps" :key="step.id"><span>{{ index + 1 }}. {{ step.description }}</span><span class="fb-badge">{{ step.status === 'COMPLETED' ? '已完成' : '待完成' }}</span></li></ol><RouterLink class="fb-button fb-button-primary fp-full" :to="{ name: 'focusbuddy-task', params: { taskId: String(state.savedTask.id) } }">打开详情与任务操作<WorkspaceIcon name="arrow" /></RouterLink></template>
        <template v-else><h2 id="task-preview-title">选择一项任务</h2><p class="fp-caption">查看已保存的微步骤，再打开详情完成步骤、完成任务或取消任务。</p></template>
      </section>
    </div>
  </div>
</template>

<style scoped>
.fp-step-list li > span { min-width: 0; overflow-wrap: anywhere; }
.fp-ranked-row > .fp-list-row { width: 100%; }
</style>
