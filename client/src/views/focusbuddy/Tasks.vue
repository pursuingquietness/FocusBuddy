<script setup>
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
    <header class="fp-page-heading"><div><h1>我的任务</h1><p>看清下一步，一次推进一件事。</p></div><div class="fp-actions"><RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-schedule' }">按当前顺序安排日程</RouterLink><RouterLink class="fb-button fb-button-primary" :to="{ name: 'focusbuddy-assistant' }"><WorkspaceIcon name="plus" />AI 拆解</RouterLink><button class="fb-button fb-button-secondary" :disabled="!state.user" @click="manual = true">手动创建</button></div></header>
    <div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div>
    <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
    <div>
      <section aria-label="任务列表" :aria-busy="!!state.busy">
        <div class="fb-task-toolbar">
          <DeadlineOrder v-if="state.items.length" label="任务排序方式" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode" :disabled="!!state.busy || !state.online || !state.listLoaded" @change="workspace.setSort" />
          <button v-if="state.items.length" class="fb-button fb-button-secondary" type="button" :disabled="!!state.busy || !state.online || state.taskOrderVersion === null || !state.items.length"
            @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排待执行任务</button>
          <button class="fb-button fb-button-secondary fp-toolbar-refresh" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()">刷新列表</button>
        </div>
        <p v-if="state.items.length" class="fp-caption">{{ state.orderMode === 'deadline' ? '未设截止时间排在末尾' : '已完成和已取消的任务显示在待执行任务之后' }} · 已加载 {{ state.items.length }} 项</p>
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
@media (max-width: 760px) { .fp-toolbar-refresh { margin-left: 0; } }
</style>
