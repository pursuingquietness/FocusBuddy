<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { useFocusSession } from '../../composables/useFocusSession.js'
import { focusSessionLabel, formatFocusTime, isActiveSession, isTerminalSession, isBusinessId } from '../../constants/focusbuddy.js'
const route = useRoute()
const tasks = useTaskWorkspace({ list: true })
const list = tasks.state
const focus = useFocusSession()
const state = focus.state
const taskId = ref(null)
const stepId = ref('')
const minutes = ref(15)
const confirmation = ref('')
const intent = ref(null)
const reportedStarted = ref(null)
const choices = computed(() => {
  const available = list.items.filter(task => ['TODO', 'IN_PROGRESS'].includes(task.status))
  if (list.savedTask && ['TODO', 'IN_PROGRESS'].includes(list.savedTask.status) && !available.some(task => task.id === list.savedTask.id)) available.unshift(list.savedTask)
  return available
})
const active = computed(() => isActiveSession(state.session))
const terminal = computed(() => isTerminalSession(state.session))
const selected = computed(() => state.session ? state.task : list.savedTask)
const locked = computed(() => !!state.busy || !state.online || !state.synchronized)
const validDuration = computed(() => Number.isInteger(minutes.value) && minutes.value >= 1 && minutes.value <= 120)
const settingsLocked = computed(() => !!state.session || !!state.pendingStart || !!confirmation.value || locked.value || !!list.busy)
const linkedTaskLoaded = computed(() => !!list.savedTask && String(list.savedTask.id) === route.query.taskId)
const linkedStep = computed(() => linkedTaskLoaded.value && isBusinessId(route.query.stepId)
  ? list.savedTask.steps.find(step => String(step.id) === route.query.stepId && step.status === 'TODO') : null)
const invalidStepLink = computed(() => linkedTaskLoaded.value && route.query.stepId !== undefined && !linkedStep.value)
const mayStart = computed(() => state.loaded && !locked.value && !state.session && !state.pendingStart && validDuration.value && list.savedTask?.id === taskId.value && ['TODO', 'IN_PROGRESS'].includes(list.savedTask.status) && !list.busy && !invalidStepLink.value)
watch([() => list.listLoaded, () => route.query.taskId], ([loaded, requested]) => {
  if (!loaded) return
  if (requested !== undefined) {
    if (!isBusinessId(requested) || !Number.isSafeInteger(Number(requested))) {
      taskId.value = null; list.savedTask = null; list.error = '任务编号无效，请从真实任务详情进入，或明确选择一项任务。'
      return
    }
    const id = Number(requested)
    if (taskId.value !== id) taskId.value = id
    else if (!list.busy && list.savedTask?.id !== id) tasks.selectTask(id)
  } else if (taskId.value === null) taskId.value = choices.value[0]?.id || null
}, { immediate: true })
watch(taskId, id => { stepId.value = ''; if (id) tasks.selectTask(id) })
watch(linkedStep, step => { if (step) stepId.value = String(step.id) }, { flush: 'post', immediate: true })
watch([() => route.query.taskId, () => route.query.stepId], ([, requestedStep], [, previousStep]) => {
  if (requestedStep === undefined && previousStep !== undefined) stepId.value = ''
  if (confirmation.value === 'start') {
    confirmation.value = ''
    intent.value = null
  }
})
watch(() => state.session?.id, () => { confirmation.value = ''; reportedStarted.value = null })
async function reloadTasks() {
  await tasks.loadTasks()
  if (!list.error && taskId.value && !state.session) await tasks.selectTask(taskId.value)
}
function confirmStart() {
  if (!mayStart.value) return
  intent.value = { taskId: taskId.value, durationSeconds: minutes.value * 60, ...(stepId.value ? { stepId: Number(stepId.value) } : {}) }
  confirmation.value = 'start'
}
async function perform() {
  const action = confirmation.value
  confirmation.value = ''
  if (action === 'start' && intent.value) await focus.start(intent.value)
  else if (['end', 'cancel'].includes(action)) await focus.act(action)
}
</script>

<template>
  <div class="fp-page">
    <header class="fp-page-heading"><div><h1>专注模式</h1><p>给眼前的一步留出一小段时间。</p></div><button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="focus.refresh()">重新读取状态</button></header>
    <p class="fp-live-identity">{{ state.user ? `本机开发身份 · ${state.user.displayName}` : '正在核对本机开发身份' }}</p>
    <p v-if="invalidStepLink && !state.session" class="fp-inline-feedback" role="status">提醒关联的微步骤已结束或不可用。<RouterLink to="/focusbuddy/focus">重新选择专注范围</RouterLink></p>
    <div class="feedback-area" aria-live="polite"><p v-if="!state.online" role="status">网络已断开。时间仅按上次读取估算；联网后会重新核对状态。</p><p v-else-if="!state.synchronized && state.loaded" role="status">正在核对服务端状态，暂时不能操作。</p><div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div><p v-if="state.notice" class="fp-caption" role="status">{{ state.notice }}</p><p v-if="state.busy && state.busy !== 'syncing'" class="fp-caption" role="status">正在处理，请稍候…</p></div>
    <div class="fp-focus-layout">
      <section class="fp-panel fp-focus-main" aria-labelledby="session-title" :aria-busy="!!state.busy">
        <div class="fp-panel-heading"><h2 id="session-title">{{ state.session ? focusSessionLabel(state.session) : '准备专注' }}</h2><WorkspaceIcon name="timer" /></div>
        <p class="fp-focus-task-title">{{ selected?.title || (state.session ? `任务 #${state.session.taskId}` : '选择一项任务，从眼前的一步开始。') }}</p>
        <div class="fp-focus-time" role="timer" aria-live="off">{{ formatFocusTime(state.session ? state.remainingSeconds : validDuration ? minutes * 60 : 0) }}</div>
        <p class="fp-muted">{{ state.session ? (state.session.stepId ? state.task?.steps.find(step => step.id === state.session.stepId)?.description || `微步骤 #${state.session.stepId}` : '任务级专注') : (stepId ? list.savedTask?.steps.find(step => String(step.id) === stepId)?.description : '任务级专注') }}</p>
        <p v-if="state.atDeadline" class="fp-caption" role="status">时间已到，正在等待服务端确认到期状态。不会自动完成任务或提交反馈。</p>
        <p v-else-if="terminal" class="fp-caption">{{ state.session.endReason === 'EXPIRED' ? '时间盒已到期。任务完成和行动反馈仍由你分别确认。' : '数字为结束时剩余时间，计时已停止。任务状态不会自动改变。' }}</p>
        <p v-else class="fp-caption">{{ state.session?.status === 'PAUSED' ? '暂停仍保留当前会话，剩余时间以服务端保存为准。' : '开始计时、完成任务和报告已行动，是三件分别记录的事。' }}</p>
        <div v-if="state.pendingStart" class="fp-confirm" role="status"><p>上次启动结果尚待确认。任务 #{{ state.pendingStart.taskId }} · {{ state.pendingStart.body.durationSeconds / 60 }} 分钟。重试会复用原请求键，不创建新的启动意图。</p><button class="fb-button fb-button-primary" :disabled="!!state.busy || !state.online" @click="focus.start()">重试确认启动</button></div>
        <div v-else-if="!state.session" class="fp-focus-actions"><button class="fb-button fb-button-primary" :disabled="!mayStart || !!confirmation" @click="confirmStart"><WorkspaceIcon name="play" />开始专注</button></div>
        <div v-else-if="active" class="fp-focus-actions"><button v-if="state.session.status === 'RUNNING'" class="fb-button fb-button-primary" :disabled="locked || state.atDeadline || !!confirmation" @click="focus.act('pause')"><WorkspaceIcon name="pause" />暂停</button><button v-else class="fb-button fb-button-primary" :disabled="locked || !!confirmation" @click="focus.act('resume')"><WorkspaceIcon name="play" />恢复专注</button><button class="fb-button fb-button-secondary" :disabled="locked || !!confirmation" @click="confirmation = 'end'">结束本次专注</button><button class="fb-button" :disabled="locked || !!confirmation" @click="confirmation = 'cancel'">取消本次专注</button></div>
        <div v-if="confirmation" class="fp-confirm" role="group" aria-label="确认专注操作"><p>{{ confirmation === 'start' ? `为「${list.savedTask?.title || '所选任务'}」开始 ${minutes} 分钟专注？` : confirmation === 'end' ? '确认结束本次专注？这不会完成任务。' : '确认取消本次专注？这不会取消任务。' }}</p><div class="fp-actions"><button class="fb-button fb-button-secondary" :disabled="locked" @click="confirmation = ''">返回调整</button><button class="fb-button fb-button-primary" :disabled="locked" @click="perform">{{ confirmation === 'start' ? '确认开始' : confirmation === 'end' ? '确认结束' : '确认取消专注' }}</button></div></div>
        <div v-if="terminal" class="fp-separated fp-focus-feedback">
          <h3>这次有开始行动吗？</h3><p class="fp-muted">只记录你的明确反馈，不根据时间盒推断是否已行动。</p>
          <p v-if="state.feedback" class="fp-caption" role="status">已记录：{{ state.feedback.reportedStarted ? '有开始行动' : '还没有开始行动' }}。</p>
          <p v-else-if="state.pendingFeedback" class="fp-caption" role="status">反馈结果尚未确认。请重新读取核对，不会自动重复提交。</p>
          <p v-else-if="['COMPLETED', 'CANCELLED'].includes(state.task?.status)" class="fp-caption">任务已完成或取消，当前不能新增行动反馈。</p>
          <form v-else @submit.prevent="focus.submitFeedback(reportedStarted)"><fieldset :disabled="locked"><legend class="fb-sr-only">你的行动反馈</legend><div class="fp-radio-row"><label><input v-model="reportedStarted" type="radio" name="focus-feedback" :value="true" />有开始</label><label><input v-model="reportedStarted" type="radio" name="focus-feedback" :value="false" />还没有</label></div><button class="fb-button fb-button-secondary" :disabled="locked || typeof reportedStarted !== 'boolean'" type="submit">提交行动反馈</button></fieldset></form>
          <div class="fp-actions"><button class="fb-button fb-button-primary" :disabled="locked" @click="focus.prepareNext()">安排下一次专注</button><RouterLink class="fb-button" :to="{ name: 'focusbuddy-tasks' }">回到任务</RouterLink></div>
        </div>
      </section>
      <aside class="fp-focus-settings"><section class="fp-panel"><h2>本次安排</h2>
        <template v-if="state.session"><p class="fp-caption">{{ state.task?.title || `任务 #${state.session.taskId}` }}</p><p class="fp-caption">会话 #{{ state.session.id }} · {{ state.session.durationSeconds / 60 }} 分钟</p><p class="fp-caption">{{ state.session.stepId ? '已关联微步骤' : '整个任务' }}</p><RouterLink class="fp-next-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(state.session.taskId) } }">打开关联任务<WorkspaceIcon name="arrow" /></RouterLink></template>
        <template v-else-if="state.pendingStart"><p class="fp-caption">任务 #{{ state.pendingStart.taskId }}</p><p class="fp-caption">{{ state.pendingStart.body.durationSeconds / 60 }} 分钟 · {{ state.pendingStart.body.stepId ? '已关联微步骤' : '整个任务' }}</p><p class="fp-caption">正在核对上次启动结果，原安排已锁定。</p></template>
        <fieldset v-else :disabled="settingsLocked"><label for="focus-task">关联任务</label><select id="focus-task" v-model="taskId"><option :value="null" disabled>请选择任务</option><option v-for="task in choices" :key="task.id" :value="task.id">{{ task.title }}</option></select><label for="focus-step">专注范围</label><select id="focus-step" v-model="stepId"><option value="">整个任务</option><option v-for="step in list.savedTask?.steps || []" :key="step.id" :value="String(step.id)">步骤 {{ step.stepOrder }} · {{ step.description }}</option></select><label for="focus-duration">时长（分钟）</label><input id="focus-duration" v-model.number="minutes" type="number" min="1" max="120" step="1" :aria-invalid="!validDuration" aria-describedby="focus-duration-help" /><p id="focus-duration-help" class="fp-caption">1–120 分钟。本次安排不保存为偏好。</p></fieldset>
        <p v-if="list.savedTask && ['COMPLETED', 'CANCELLED'].includes(list.savedTask.status) && !state.session" class="fp-caption">这项任务已结束，不能开启新专注。请选择未结束的任务。</p><p v-if="list.error && !state.session" class="fp-caption" role="alert">{{ list.error }}</p><p v-if="!choices.length && !state.session" class="fp-caption">已加载的任务中暂无未结束任务，可以加载更多或创建任务。</p><div v-if="!state.session" class="fp-actions"><button class="fb-button fb-button-secondary" :disabled="settingsLocked" @click="reloadTasks">刷新任务</button><button v-if="list.nextBeforeId !== null" class="fb-button" :disabled="settingsLocked" @click="tasks.loadTasks({ more: true })">加载更多任务</button><RouterLink class="fb-button" :to="{ name: 'focusbuddy-assistant' }">创建任务</RouterLink></div>
      </section><div class="fp-quiet-note"><h3>一次只专注一件事</h3><p>暂停仍占用活跃会话名额，结束或取消后才能切换任务。</p><p>刷新或恢复联网时，会重新读取服务端状态。</p></div></aside>
    </div>
  </div>
</template>

<style scoped>
.feedback-area { margin-bottom: 20px; font-size: 13px; }
.fp-focus-task-title, .fp-muted, .fp-caption { overflow-wrap: anywhere; }
.fp-focus-settings :is(input:not([type=radio]), select) { border-color: var(--fb-editor-border); border-radius: var(--fb-editor-radius); background: var(--fb-editor-bg); }
.fp-focus-settings :is(input, select):focus-visible { outline: 2px solid transparent; border-color: var(--fb-editor-focus); box-shadow: 0 0 0 3px var(--fb-editor-visible-ring); }
@media (forced-colors: active) { .fp-focus-settings :is(input, select):focus-visible { outline-color: Highlight; } }
</style>
