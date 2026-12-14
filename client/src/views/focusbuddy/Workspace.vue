<script setup>
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import TodaySchedule from '../../components/focusbuddy/TodaySchedule.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineOrder from '../../components/focusbuddy/DeadlineOrder.vue'
import TaskRows from '../../components/focusbuddy/TaskRows.vue'
import ManualTask from '../../components/focusbuddy/ManualTask.vue'
import { useFocusSession } from '../../composables/useFocusSession.js'
import { queueWorkspaceMessage } from '../../composables/taskWorkspace.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { focusSessionLabel, formatFocusTime, isActiveSession } from '../../constants/focusbuddy.js'
const router = useRouter()
const workspace = useTaskWorkspace({ list: true, deadlineScope: 'task' })
const state = workspace.state
const manual = ref(false)
const focus = useFocusSession()
const sessionState = focus.state
const description = ref('')
const input = ref(null)
const active = computed(() => isActiveSession(sessionState.session))
const sending = ref(false)
const transferError = ref('')
async function sendToAssistant() {
  if (sending.value || !state.user || !description.value.trim()) return
  sending.value = true
  try {
    const marker = queueWorkspaceMessage(window.sessionStorage, state.user, description.value)
    description.value = ''
    transferError.value = ''
    await router.push({ name: 'focusbuddy-assistant', state: marker })
  } catch {
    transferError.value = '无法转交消息，请检查标签页存储或连接后再试。'
  } finally {
    sending.value = false
  }
}
</script>

<template>
  <ManualTask v-if="manual && state.user" :owner="state.user.id" :description="description" @close="manual = false" @saved="router.push({ name: 'focusbuddy-task', params: { taskId: $event } })" />
  <div class="workspace-live">
    <div class="fb-page-heading"><h1>今天，先开始一小步。</h1><p>把脑海里的待办放下来，我们一起找到起点。</p></div>
    <RouterLink v-if="active" class="fb-focus-card resume" :class="sessionState.session?.status === 'RUNNING' ? 'is-running' : 'is-paused'" to="/focusbuddy/focus">
      <span class="fb-status-dot" :class="sessionState.session?.status === 'RUNNING' ? 'is-live' : 'is-paused'" aria-hidden="true" />
      <strong>{{ sessionState.task?.title || '当前专注' }}</strong>
      <span>{{ sessionState.task?.steps.find(step => step.id === sessionState.session.stepId)?.description || '整个任务' }}</span>
      <b>{{ focusSessionLabel(sessionState.session) }} · {{ formatFocusTime(sessionState.remainingSeconds) }}</b>
      <span class="fb-button fb-button-primary">返回专注</span>
    </RouterLink>
    <section id="composer" class="fb-composer" aria-labelledby="composer-heading">
      <div class="fb-section-heading"><span class="fb-soft-icon"><WorkspaceIcon name="spark" /></span><h2 id="composer-heading">有什么想开始的事？</h2><span class="fb-small-label">AI 任务拆解</span></div>
      <form @submit.prevent="sendToAssistant">
        <p v-if="transferError" class="fp-inline-feedback is-error" role="alert">{{ transferError }}</p>
        <label class="fb-sr-only" for="preview-description">描述你想开始的任务</label>
        <textarea id="preview-description" ref="input" v-model="description" maxlength="2000" rows="3" placeholder="比如：明天要分享一篇论文，但我还不知道从哪里开始……" aria-describedby="composer-help" />
        <div class="fb-composer-footer"><p id="composer-help">不需要想清楚，一句话也可以。</p><div class="fp-actions"><button type="button" class="fb-button fb-button-secondary" :disabled="!state.user || sending" @click="manual = true">手动创建</button><button class="fb-button fb-button-primary" :disabled="!description.trim() || !state.user || sending" type="submit">发送给 AI 拆解<WorkspaceIcon name="arrow" /></button></div></div>
      </form>
    </section>
    <div class="fb-examples"><span>试着说</span><button @click="description = '准备明天的论文分享'; input?.focus()">准备一场分享<WorkspaceIcon name="plus" /></button><button @click="description = '整理个人作品集'; input?.focus()">推进个人项目<WorkspaceIcon name="plus" /></button></div>
    <div class="fb-work-grid">
      <section class="fb-task-section" aria-labelledby="tasks-heading" :aria-busy="!!state.busy">
        <div class="fb-section-heading fb-task-heading"><h2 id="tasks-heading">任务顺序</h2><button class="fb-text-button" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()"><WorkspaceIcon name="reset" />刷新列表</button></div>
        <div v-if="state.items.length" class="fb-task-toolbar">
          <DeadlineOrder label="任务排序方式" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode" :disabled="!!state.busy || !state.online || !state.listLoaded" @change="workspace.setSort" />
          <button class="fb-button fb-button-secondary" type="button" :disabled="!!state.busy || !state.online || state.taskOrderVersion === null || !state.items.length"
            @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排待执行任务</button>
        </div>
        <p v-if="state.items.length" class="fp-caption">{{ state.orderMode === 'deadline' ? '未设截止时间排在末尾' : '已结束任务显示在末尾' }} · 已加载 {{ state.items.length }} 项</p>
        <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
        <div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div>
        <p v-if="state.busy" class="fp-caption" role="status">{{ state.busy === 'reading' ? '正在读取任务详情…' : '正在读取任务列表…' }}</p>
        <div v-if="state.listLoaded && !state.items.length" class="fb-empty"><span class="fb-soft-icon"><WorkspaceIcon name="tasks" /></span><h3>从一个小任务开始</h3><p>还没有保存的任务，先描述你想做的事。</p><button class="fb-button fb-button-secondary" @click="input?.focus()">描述一个任务<WorkspaceIcon name="arrow" /></button></div>
        <TaskRows v-else :workspace="workspace" />
        <div class="fp-actions"><RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-tasks' }">管理全部任务<WorkspaceIcon name="arrow" /></RouterLink></div>
        <p class="fb-list-footnote">一次只推进一件事，也是一种进展。</p>
      </section>
      <div class="fb-side-stack">
        <section v-if="!active" class="fb-focus-card" aria-labelledby="selected-heading">
          <div class="fb-section-heading"><WorkspaceIcon name="timer" /><h2 id="selected-heading">当前专注</h2><span class="fb-badge" :class="sessionState.session?.status === 'RUNNING' ? 'fb-badge-success' : sessionState.session?.status === 'PAUSED' ? 'fb-badge-warning' : ''">{{ focusSessionLabel(sessionState.session) }}</span></div>
          <p v-if="sessionState.pendingStart" class="fp-caption" role="status">上次启动结果尚待确认，请进入专注页按原请求核对。</p>
          <template v-if="sessionState.session"><div class="fb-timer" role="timer" aria-live="off">{{ formatFocusTime(sessionState.remainingSeconds) }}</div><p class="fb-timer-caption">{{ sessionState.session.status === 'RUNNING' ? (sessionState.atDeadline ? '时间已到，正在确认结果' : '正在为眼前这件事留出时间') : sessionState.session.status === 'PAUSED' ? '已暂停，剩余时间已保存' : '最近一次专注 · 结束时剩余' }}</p><div class="fb-focus-task"><h3>{{ sessionState.task?.title || '当前专注任务' }}</h3><p>{{ sessionState.session.stepId ? sessionState.task?.steps.find(step => step.id === sessionState.session.stepId)?.description || '已关联微步骤' : '整个任务' }}</p></div></template>
          <p v-else class="fp-caption">{{ sessionState.loaded ? '当前没有活跃专注。选择一项任务，为它安排一小段时间。' : '正在读取当前专注…' }}</p>
          <p v-if="!sessionState.online" class="fp-caption" role="status">网络已断开，恢复后将重新核对。</p><p v-if="sessionState.error" class="fp-caption" role="alert">{{ sessionState.error }}</p>
          <button class="fb-button fb-button-primary fb-focus-button" @click="router.push({ path: '/focusbuddy/focus' })">{{ sessionState.pendingStart ? '核对上次启动' : sessionState.session ? '查看专注与反馈' : '安排一次专注' }}<WorkspaceIcon name="arrow" /></button>
          <button v-if="sessionState.error" class="fb-button fb-focus-button" :disabled="!!sessionState.busy || !sessionState.online" @click="focus.refresh()">重新读取专注</button>
        </section>
        <section class="fb-focus-card fb-schedule-card" aria-labelledby="schedule-card-heading">
          <div class="fb-section-heading"><WorkspaceIcon name="calendar" /><h2 id="schedule-card-heading">今日日程</h2></div>
          <TodaySchedule :owner="state.user?.id" />
          <RouterLink class="fb-button fb-button-secondary fb-focus-button" :to="{ name: 'focusbuddy-schedule' }">
            查看每日日程<WorkspaceIcon name="arrow" />
          </RouterLink>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.resume {
  display: flex; align-items: center; flex-wrap: wrap; gap: 12px; margin-bottom: 20px;
  overflow-wrap: anywhere; text-decoration: none; transition: border-color var(--fb-motion), background-color var(--fb-motion);
}
.resume.is-running { border-color: var(--fb-success-border); background: var(--fb-success-bg); }
.resume.is-paused { border-color: var(--fb-warning-border); background: var(--fb-warning-bg); }
.resume:hover { border-color: var(--fb-editor-focus); }
.resume b { margin-left: auto; font-variant-numeric: tabular-nums; }
.resume strong, .resume > span:not(.fb-status-dot):not(.fb-button) { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.fb-focus-task p { overflow-wrap: anywhere; }
.fb-task-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 12px; margin-top: 14px; }
.fb-side-stack { display: grid; gap: 16px; min-width: 0; }
</style>
