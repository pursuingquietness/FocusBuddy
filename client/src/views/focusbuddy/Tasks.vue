<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineOrder from '../../components/focusbuddy/DeadlineOrder.vue'
import TaskRows from '../../components/focusbuddy/TaskRows.vue'
import ManualTask from '../../components/focusbuddy/ManualTask.vue'
const router = useRouter()
const workspace = useTaskWorkspace({ list: true, deadlineScope: 'task' })
const state = workspace.state
const manual = ref(false)
</script>

<template>
  <ManualTask v-if="manual && state.user" :owner="state.user.id" @close="manual = false" @saved="router.push({ name: 'focusbuddy-task', params: { taskId: $event } })" />
  <div class="fp-page">
    <PageHeading title="我的任务">
      <RouterLink class="fb-button fb-button-primary" :to="{ name: 'focusbuddy-assistant' }">
        <WorkspaceIcon name="plus" />AI 拆解
      </RouterLink>
    </PageHeading>
    <div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div>
    <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
    <div>
      <section aria-label="任务列表" :aria-busy="!!state.busy">
        <div class="fb-task-toolbar">
          <button class="fb-button fb-button-secondary" :disabled="!state.user" @click="manual = true">手动创建</button>
          <DeadlineOrder v-if="state.items.length" label="排序" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode"
            :disabled="!!state.busy || !state.online || !state.listLoaded" @change="workspace.setSort" />
          <button class="fb-icon-button fp-toolbar-refresh" title="刷新列表" aria-label="刷新列表" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()">
            <WorkspaceIcon name="reset" />
          </button>
          <details class="task-more" @keydown.esc="$event.currentTarget.open = false">
            <summary>更多</summary>
            <div class="fp-actions">
              <RouterLink class="fb-button" :to="{ name: 'focusbuddy-schedule' }">按当前顺序安排日程</RouterLink>
              <button v-if="state.items.length" class="fb-button fb-button-secondary" type="button"
                :disabled="!!state.busy || !state.online || state.taskOrderVersion === null"
                @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排待执行任务</button>
            </div>
            <p v-if="state.items.length" class="fp-caption">
              {{ state.orderMode === 'deadline' ? '未设截止时间排在末尾' : '已完成和已取消的任务显示在待执行任务之后' }}
            </p>
          </details>
        </div>
        <p v-if="state.busy" class="fp-caption" role="status">{{ state.busy === 'reading' ? '正在读取详情…' : '正在读取列表…' }}</p>
        <div v-if="state.listLoaded && !state.items.length" class="fp-state-panel"><WorkspaceIcon name="tasks" /><h2>还没有任务</h2><p>在 AI 助手中生成建议，或手动填写后确认保存。</p><RouterLink class="fb-button fb-button-primary" :to="{ name: 'focusbuddy-assistant' }">创建第一个任务</RouterLink></div>
        <TaskRows v-else :workspace="workspace" filterable />
      </section>
    </div>
  </div>
</template>

<style scoped>
.fb-task-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 12px; }
.fp-toolbar-refresh { margin-left: auto; }
.task-more summary { cursor: pointer; color: var(--fb-text-muted); font-size: 14px; padding: 8px; }
.task-more[open] { flex-basis: 100%; }
.task-more[open] .fp-actions { margin-top: 4px; }
@media (max-width: 760px) { .fp-toolbar-refresh { margin-left: 0; } }
</style>
