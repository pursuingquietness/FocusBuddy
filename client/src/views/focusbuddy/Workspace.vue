<script setup>
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineOrder from '../../components/focusbuddy/DeadlineOrder.vue'
import DeadlineLabel from '../../components/focusbuddy/DeadlineLabel.vue'
import OrderMove from '../../components/focusbuddy/OrderMove.vue'
import { useFocusSession } from '../../composables/useFocusSession.js'
import { workspaceAutoSendState } from '../../composables/taskWorkspace.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { statusLabels, formatTaskDate, focusSessionLabel, formatFocusTime, isActionableTask } from '../../constants/focusbuddy.js'
const router = useRouter()
const workspace = useTaskWorkspace({ list: true, deadlineScope: 'task' })
const state = workspace.state
const focus = useFocusSession()
const sessionState = focus.state
const description = ref('')
const input = ref(null)
const selected = computed(() => state.savedTask)
const nextStep = computed(() => selected.value?.steps.find(step => step.status === 'TODO'))
</script>

<template>
  <div class="workspace-live">
    <div class="fb-page-heading"><h1>今天，先开始一小步。</h1><p>把脑海里的待办放下来，我们一起找到起点。</p></div>
    <section id="composer" class="fb-composer" aria-labelledby="composer-heading">
      <div class="fb-section-heading"><span class="fb-soft-icon"><WorkspaceIcon name="spark" /></span><h2 id="composer-heading">有什么想开始的事？</h2><span class="fb-small-label">AI 任务拆解</span></div>
      <form @submit.prevent="description.trim() && router.push({ name: 'focusbuddy-assistant', query: { description: description.trim() }, state: workspaceAutoSendState() })">
        <label class="fb-sr-only" for="preview-description">描述你想开始的任务</label>
        <textarea id="preview-description" ref="input" v-model="description" maxlength="2000" rows="3" placeholder="比如：明天要分享一篇论文，但我还不知道从哪里开始……" aria-describedby="composer-help" />
        <div class="fb-composer-footer"><p id="composer-help">不需要想清楚，一句话也可以。</p><button class="fb-button fb-button-primary" :disabled="!description.trim()" type="submit">前往任务拆解<WorkspaceIcon name="arrow" /></button></div>
      </form>
    </section>
    <div class="fb-examples"><span>试着说</span><button @click="description = '准备明天的论文分享'; input?.focus()">准备一场分享<WorkspaceIcon name="plus" /></button><button @click="description = '整理个人作品集'; input?.focus()">推进个人项目<WorkspaceIcon name="plus" /></button></div>
    <div class="fb-work-grid">
      <section class="fb-task-section" aria-labelledby="tasks-heading" :aria-busy="!!state.busy">
        <div class="fb-section-heading fb-task-heading"><h2 id="tasks-heading">任务顺序</h2><button class="fb-text-button" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()"><WorkspaceIcon name="reset" />刷新列表</button></div>
        <div class="fb-task-toolbar">
          <DeadlineOrder label="任务排序方式" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode" :disabled="!!state.busy || !state.online || !state.listLoaded" @change="workspace.setSort" />
          <button class="fb-button fb-button-secondary" type="button" :disabled="!!state.busy || !state.online || state.taskOrderVersion === null || !state.items.length"
            @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排待执行任务</button>
        </div>
        <p class="fp-caption">{{ state.orderMode === 'deadline' ? '未设截止时间排在末尾' : '已结束任务显示在末尾' }} · 已加载 {{ state.items.length }} 项</p>
        <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
        <div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div>
        <p v-if="state.busy" class="fp-caption" role="status">{{ state.busy === 'reading' ? '正在读取任务详情…' : '正在读取任务列表…' }}</p>
        <div v-if="state.listLoaded && !state.items.length" class="fb-empty"><span class="fb-soft-icon"><WorkspaceIcon name="tasks" /></span><h3>从一个小任务开始</h3><p>还没有保存的任务，先描述你想做的事。</p><button class="fb-button fb-button-secondary" @click="input?.focus()">描述一个任务<WorkspaceIcon name="arrow" /></button></div>
        <div v-else class="fb-task-list">
          <div v-for="(task, index) in state.items" :key="task.id">
            <button class="fb-task" :class="{ 'is-selected': selected?.id === task.id }" :aria-pressed="selected?.id === task.id" :disabled="!!state.busy || !state.online" @click="workspace.selectTask(task.id)">
              <span class="fb-task-indicator"><WorkspaceIcon v-if="task.status === 'COMPLETED'" name="check" /><span v-else /></span>
              <span class="fb-task-content"><span class="fb-task-title">{{ task.title }}</span><span class="fb-task-meta"><span>{{ statusLabels[task.status] || task.status }}</span><span>·</span><DeadlineLabel :deadline="task.deadlineAt" :actionable="isActionableTask(task)" /><span>· 创建于 {{ formatTaskDate(task.createdAt) }}</span><span v-if="task.category">· {{ task.category }}</span></span><span v-if="selected?.id === task.id && nextStep && isActionableTask(task)" class="fb-next-step">下一步：{{ nextStep.description }}</span></span><WorkspaceIcon name="chevron" />
            </button>
            <OrderMove v-if="state.orderMode === 'custom' && isActionableTask(task)" :label="task.title"
              :up="isActionableTask(state.items[index - 1])" :down="isActionableTask(state.items[index + 1])"
              :disabled="!!state.busy || !state.online || state.taskOrderVersion === null"
              @move="workspace.reorder({ action: 'MOVE', id: task.id, direction: $event })" />
          </div>
        </div>
        <div class="fp-actions"><button v-if="selected" class="fb-button fb-button-secondary" @click="router.push({ name: 'focusbuddy-task', params: { taskId: String(selected.id) } })">打开所选任务</button><button v-if="state.nextCursor !== null" class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks({ more: true })">加载更多</button><button class="fb-button" @click="router.push({ name: 'focusbuddy-tasks' })">管理全部任务<WorkspaceIcon name="arrow" /></button></div>
        <p class="fb-list-footnote">一次只推进一件事，也是一种进展。</p>
      </section>
      <div class="fb-side-stack">
        <section class="fb-focus-card" aria-labelledby="selected-heading">
          <div class="fb-section-heading"><WorkspaceIcon name="timer" /><h2 id="selected-heading">当前专注</h2><span class="fb-badge">{{ focusSessionLabel(sessionState.session) }}</span></div>
          <p v-if="sessionState.pendingStart" class="fp-caption" role="status">上次启动结果尚待确认，请进入专注页按原请求核对。</p>
          <template v-if="sessionState.session"><div class="fb-timer" role="timer" aria-live="off">{{ formatFocusTime(sessionState.remainingSeconds) }}</div><p class="fb-timer-caption">{{ sessionState.session.status === 'RUNNING' ? (sessionState.atDeadline ? '时间已到，正在确认结果' : '正在为眼前这件事留出时间') : sessionState.session.status === 'PAUSED' ? '已暂停，剩余时间已保存' : '最近一次专注 · 结束时剩余' }}</p><div class="fb-focus-task"><h3>{{ sessionState.task?.title || '当前专注任务' }}</h3><p>{{ sessionState.session.stepId ? sessionState.task?.steps.find(step => step.id === sessionState.session.stepId)?.description || '已关联微步骤' : '整个任务' }}</p></div></template>
          <p v-else class="fp-caption">{{ sessionState.loaded ? '当前没有活跃专注。选择一项任务，为它安排一小段时间。' : '正在读取当前专注…' }}</p>
          <p v-if="!sessionState.online" class="fp-caption" role="status">网络已断开，恢复后将重新核对。</p><p v-if="sessionState.error" class="fp-caption" role="alert">{{ sessionState.error }}</p>
          <button class="fb-button fb-button-primary fb-focus-button" @click="router.push({ path: '/focusbuddy/focus', query: selected ? { taskId: String(selected.id) } : {} })">{{ sessionState.pendingStart ? '核对上次启动' : sessionState.session ? '查看专注与反馈' : '安排一次专注' }}<WorkspaceIcon name="arrow" /></button>
          <button v-if="sessionState.error" class="fb-button fb-focus-button" :disabled="!!sessionState.busy || !sessionState.online" @click="focus.refresh()">重新读取专注</button>
        </section>
        <section class="fb-focus-card fb-schedule-card" aria-labelledby="schedule-card-heading">
          <div class="fb-section-heading"><WorkspaceIcon name="calendar" /><h2 id="schedule-card-heading">今日日程</h2></div>
          <p class="fb-schedule-copy">按任务顺序安排今天的专注时段，已确认的日程会在页面内按时提醒。</p>
          <RouterLink class="fb-button fb-button-secondary fb-focus-button" :to="{ name: 'focusbuddy-schedule' }">
            查看每日日程<WorkspaceIcon name="arrow" />
          </RouterLink>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.fb-focus-task p { overflow-wrap: anywhere; }
.fb-task-toolbar { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 12px; margin-top: 14px; }
.fb-side-stack { display: grid; gap: 16px; min-width: 0; }
.fb-schedule-copy { margin-top: 12px; color: var(--fb-text-muted); font-size: 13px; }
</style>
