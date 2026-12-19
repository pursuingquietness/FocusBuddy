<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import CompanionOrb from '../../components/focusbuddy/CompanionOrb.vue'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { scheduleLocalTime } from '../../constants/scheduleTime.js'
import AfterFocus from '../../components/focusbuddy/AfterFocus.vue'
import { LOCAL_OPTIONS } from '../../composables/localOptions.js'
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { useFocusSession } from '../../composables/useFocusSession.js'
import { focusSessionLabel, formatFocusTime, isActiveSession, isTerminalSession, isBusinessId } from '../../constants/focusbuddy.js'
const route = useRoute()
const router = useRouter()
const tasks = useTaskWorkspace({ list: true })
const list = tasks.state
const focus = useFocusSession()
const state = focus.state
const taskId = ref(null)
const stepId = ref('')
const presets = [2, 5, 15, 25]
const preset = ref(15)
const customMinutes = ref(null)
const durationInput = ref(null)
const minutes = computed(() => preset.value ?? customMinutes.value)

async function chooseCustom() {
  if (customMinutes.value == null) customMinutes.value = preset.value
  preset.value = null
  await nextTick()
  durationInput.value?.focus()
  durationInput.value?.select()
}
const confirmation = ref('')
const reviewing = ref(false)
const requested = computed(() => route.query.taskId !== undefined || route.query.stepId !== undefined || route.query.first !== undefined)
const previous = computed(() => requested.value && isTerminalSession(state.session) && !state.pendingStart)
const session = computed(() => previous.value && !reviewing.value ? null : state.session)
const waiting = computed(() => requested.value && active.value && (String(session.value.taskId) !== route.query.taskId
  || (route.query.stepId !== undefined && String(session.value.stepId) !== route.query.stepId)
  || (route.query.first === '1' && session.value.stepId !== linkedStep.value?.id)))
const skipped = ref(false)
const local = inject(LOCAL_OPTIONS, null)
const overLimit = computed(() => typeof route.query.minutes === 'string' && /^\d+$/.test(route.query.minutes) && Number(route.query.minutes) > 120)
const selectedStep = computed(() => list.savedTask?.steps.find(step => String(step.id) === stepId.value) ?? null)
const stepEstimateOverLimit = computed(() => !route.query.minutes
  && Number.isSafeInteger(selectedStep.value?.estimatedMinutes) && selectedStep.value.estimatedMinutes > 120)
const choices = computed(() => {
  const available = list.items.filter(task => ['TODO', 'IN_PROGRESS'].includes(task.status))
  if (list.savedTask && ['TODO', 'IN_PROGRESS'].includes(list.savedTask.status) && !available.some(task => task.id === list.savedTask.id)) available.unshift(list.savedTask)
  return available
})
const active = computed(() => isActiveSession(session.value))
const terminal = computed(() => isTerminalSession(session.value))
const immersiveState = inject('focusImmersive', null) || reactive({ active: false, exitedSessionId: null })
const immersive = computed(() => immersiveState.active && active.value)
const exitImmersiveBtn = ref(null)
const enterImmersiveBtn = ref(null)
const moreBtn = ref(null)
const backBtn = ref(null)
const endBtn = ref(null)
const cancelBtn = ref(null)
const moreOpen = ref(false)
const isFullscreen = ref(false)
const fullscreenNotice = ref('')
const resting = ref(false)
const celebrating = ref(false)
let celebrationTimer
let disposed = false
const currentStep = computed(() => session.value?.stepId
  ? state.task?.steps.find(step => step.id === session.value.stepId)?.description : '')
const orbState = computed(() => {
  if (session.value?.status === 'CANCELLED') return 'cancelled'
  if (celebrating.value) return 'celebrate'
  if (state.atDeadline) return 'ready'
  if (active.value) return session.value.status === 'RUNNING' ? 'running' : 'paused'
  return resting.value ? 'resting' : 'ready'
})
const statusText = computed(() => {
  if (state.atDeadline) return '正在核对结束状态'
  if (resting.value) return '当前为休息安排'
  return ({ RUNNING: '正在专注', PAUSED: '已暂停', ENDED: '已完成本次专注', CANCELLED: '已取消' })[session.value?.status] || '准备专注'
})

function syncFullscreen() { isFullscreen.value = !!document.fullscreenElement }
async function leaveFullscreen() {
  if (!document.fullscreenElement) return
  try {
    if (!document.exitFullscreen) throw new Error()
    await document.exitFullscreen?.()
  } catch { fullscreenNotice.value = '未能退出全屏，请使用浏览器的退出全屏功能。' }
  syncFullscreen()
}
async function toggleFullscreen() {
  fullscreenNotice.value = ''
  if (document.fullscreenElement) return leaveFullscreen()
  try {
    if (!document.documentElement?.requestFullscreen) throw new Error()
    await document.documentElement?.requestFullscreen?.()
    syncFullscreen()
    if (disposed || !immersive.value) await leaveFullscreen()
  } catch { fullscreenNotice.value = '浏览器未允许全屏，仍可继续沉浸专注。' }
}
function enterImmersive() {
  fullscreenNotice.value = ''
  immersiveState.exitedSessionId = null
  immersiveState.active = true
}
function exitImmersive() {
  immersiveState.active = false
  immersiveState.exitedSessionId = session.value?.id ?? null
  confirmation.value = ''
  moreOpen.value = false
  fullscreenNotice.value = ''
  void leaveFullscreen()
  nextTick(() => enterImmersiveBtn.value?.focus?.())
}
function dismissConfirmation() {
  const trigger = confirmation.value === 'end' ? endBtn : cancelBtn
  confirmation.value = ''
  nextTick(() => (trigger.value ?? moreBtn.value)?.focus?.())
}
watch(confirmation, action => {
  if (action) nextTick(() => backBtn.value?.focus?.())
})
function onKeydown(event) {
  if (event.key !== 'Escape' || event.defaultPrevented || event.repeat) return
  if (confirmation.value) dismissConfirmation()
  else if (moreOpen.value) {
    moreOpen.value = false
    moreBtn.value?.focus?.()
  } else if (immersive.value && !isFullscreen.value) exitImmersive()
}
onMounted(() => {
  syncFullscreen()
  document.addEventListener('fullscreenchange', syncFullscreen)
  window.addEventListener('keydown', onKeydown)
})
onBeforeUnmount(() => {
  disposed = true
  clearTimeout(celebrationTimer)
  document.removeEventListener('fullscreenchange', syncFullscreen)
  window.removeEventListener('keydown', onKeydown)
  if (immersive.value || exitImmersiveBtn.value) void leaveFullscreen()
})
watch(immersive, enabled => {
  if (enabled) nextTick(() => exitImmersiveBtn.value?.focus?.())
})
watch([() => session.value?.id, () => session.value?.status], ([id, status], [oldId]) => {
  clearTimeout(celebrationTimer)
  celebrating.value = status === 'ENDED'
  if (celebrating.value) celebrationTimer = setTimeout(() => { celebrating.value = false }, 2800)
  if (id !== oldId) moreOpen.value = false
  if (!active.value) {
    fullscreenNotice.value = ''
    if (immersiveState.active) void leaveFullscreen()
    immersiveState.active = false
    confirmation.value = ''
    moreOpen.value = false
  } else if (status === 'RUNNING' && immersiveState.exitedSessionId !== id) {
    immersiveState.active = true
  }
}, { immediate: true })

// A read-only hint. Re-evaluate only at confirmed break boundaries.
watch(() => !active.value && !terminal.value && state.loaded && state.online && !state.pendingStart
  && !state.busy && state.user?.id, async (owner, _, onCleanup) => {
  resting.value = false
  if (!owner || typeof api.getSchedule !== 'function') return
  const request = new AbortController()
  let boundary
  onCleanup(() => { request.abort(); clearTimeout(boundary) })
  try {
    const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
    const today = z => scheduleLocalTime(Date.now(), z).slice(0, 10)
    const fetchDay = z => readCurrentUser(api, options => api.getSchedule(today(z), z, options), owner, { signal: request.signal })
    let { data } = await fetchDay(zone)
    if (data.zone && today(data.zone) !== today(zone)) data = (await fetchDay(data.zone)).data
    const breaks = [...data.confirmed, ...(data.carryovers ?? [])].filter(block => !block.ref)
    function updateHint() {
      if (request.signal.aborted) return
      const now = Date.now()
      resting.value = breaks.some(block => Date.parse(block.startsAt) <= now && now < Date.parse(block.endsAt))
      const next = Math.min(...breaks.flatMap(block => [Date.parse(block.startsAt), Date.parse(block.endsAt)]).filter(time => time > now))
      if (Number.isFinite(next)) boundary = setTimeout(updateHint, next - now)
    }
    updateHint()
  } catch { /* Optional schedule hint must not affect timer errors. */ }
}, { immediate: true })
const selected = computed(() => session.value ? state.task : list.savedTask)
const locked = computed(() => !!state.busy || !state.online || !state.synchronized)
const validDuration = computed(() => Number.isInteger(minutes.value) && minutes.value >= 1 && minutes.value <= 120)
const settingsLocked = computed(() => !!session.value || !!state.pendingStart || !!confirmation.value || locked.value || !!list.busy)
const linkedTaskLoaded = computed(() => !!list.savedTask && String(list.savedTask.id) === route.query.taskId)
const linkedStep = computed(() => {
  if (!linkedTaskLoaded.value) return null
  const pending = list.savedTask.steps.filter(step => step.status === 'TODO')
  if (route.query.first === '1') return pending.sort((a, b) => a.stepOrder - b.stepOrder)[0]
  return pending.find(step => String(step.id) === route.query.stepId)
})
const invalidStepLink = computed(() => linkedTaskLoaded.value && (route.query.stepId !== undefined || route.query.first !== undefined) && !linkedStep.value)
const mayStart = computed(() => state.loaded && !settingsLocked.value && validDuration.value && list.savedTask?.id === taskId.value
  && list.user?.id === state.user?.id && ['TODO', 'IN_PROGRESS'].includes(list.savedTask.status) && !invalidStepLink.value
  && (!requested.value || linkedTaskLoaded.value)
  && (!stepId.value || list.savedTask.steps.some(step => String(step.id) === stepId.value && step.status === 'TODO')))

function initialMinutes(source, owner) {
  const valid = value => typeof value === 'string' && /^[1-9]\d{0,2}$/.test(value) && Number(value) <= 120
  if (valid(source)) return Number(source)
  if (overLimit.value) return 120
  if (local) return local.state.minutes
  try {
    const saved = window.localStorage.getItem('focusbuddy:focus-minutes:v1:' + owner)
    if (valid(saved)) return Number(saved)
  } catch { /* Local preferences are optional. */ }
  return 15
}
watch([() => list.user?.id, () => route.fullPath], ([owner]) => {
  if (owner) {
    const initial = initialMinutes(route.query.minutes, owner)
    preset.value = presets.includes(initial) ? initial : null
    customMinutes.value = preset.value == null ? initial : null
  }
  reviewing.value = false
  confirmation.value = ''
}, { immediate: true })
watch([() => list.listLoaded, () => route.fullPath], ([loaded]) => {
  if (!loaded) return
  if (requested.value) {
    const id = route.query.taskId
    if (!isBusinessId(id) || !Number.isSafeInteger(Number(id))) {
      taskId.value = null
      list.savedTask = null
      list.error = '任务编号无效，请重新选择任务。'
      return
    }
    if (taskId.value !== Number(id)) list.error = ''
    taskId.value = Number(id)
  } else if (taskId.value === null) taskId.value = choices.value[0]?.id || null
}, { immediate: true })
watch([taskId, () => list.busy], ([id, busy], [oldId]) => {
  if (id !== oldId) stepId.value = ''
  if (id && !busy && list.savedTask?.id !== id && !list.error) tasks.selectTask(id)
})
watch([linkedStep, () => route.fullPath], ([step]) => { stepId.value = step ? String(step.id) : '' }, { immediate: true })
watch([selectedStep, () => route.query.minutes, () => session.value?.id, () => state.pendingStart], ([step, queryMinutes, activeSessionId, pendingStart]) => {
  if (queryMinutes !== undefined || activeSessionId || pendingStart) return
  const estimated = step?.estimatedMinutes
  if (Number.isSafeInteger(estimated) && estimated >= 1) {
    const clamped = Math.min(120, estimated)
    preset.value = presets.includes(clamped) ? clamped : null
    customMinutes.value = preset.value == null ? clamped : null
  }
}, { immediate: true })
watch(() => state.session?.id, () => { confirmation.value = ''; skipped.value = false; reviewing.value = false })
function chooseTask(id) {
  router.replace({ path: route.path, query: { taskId: String(id) } })
}
async function start() {
  if (!mayStart.value) return
  const target = route.fullPath
  await focus.start({ taskId: taskId.value, durationSeconds: minutes.value * 60, ...(stepId.value ? { stepId: Number(stepId.value) } : {}) })
  if (disposed) return
  // The user may have exited while start() was reconciling the accepted session.
  if (active.value && state.session?.status === 'RUNNING' && !state.error
    && immersiveState.exitedSessionId !== state.session.id) enterImmersive()
  if (active.value && route.fullPath === target && route.path === '/focusbuddy/focus' && state.session.taskId === taskId.value && !state.error) {
    await router.replace({ path: route.path })
  }
}
async function perform() {
  const action = confirmation.value
  confirmation.value = ''
  if (['end', 'cancel'].includes(action)) await focus.act(action)
}
</script>

<template>
  <div class="fp-page">
    <PageHeading v-if="!immersive" title="专注模式">
      <button class="fb-icon-button" title="重新读取状态" :disabled="!!state.busy || !state.online" @click="focus.refresh()"><WorkspaceIcon name="reset" /><span class="fb-sr-only">重新读取状态</span></button>
    </PageHeading>
    <div v-if="previous" class="fp-actions">
      <button class="fb-button fb-button-secondary" @click="reviewing = !reviewing">{{ reviewing ? '返回待开始的任务' : '查看上次专注与反馈' }}</button>
    </div>
    <p v-if="waiting" class="fp-inline-feedback switch-target" role="status">待切换至「{{ linkedTaskLoaded ? list.savedTask.title : '指定任务' }}」{{ linkedStep?.description }}。请先处理当前专注。</p>
    <p v-if="requested && (list.error || (linkedTaskLoaded && !['TODO', 'IN_PROGRESS'].includes(list.savedTask.status)))" class="fp-caption">
      指定目标不可用，请<RouterLink class="fb-link" to="/focusbuddy/focus" @click="taskId = null; list.error = ''">重新选择任务</RouterLink>。
    </p>
    <p v-if="invalidStepLink && !session" class="fp-inline-feedback" role="status">关联的微步骤已结束或不可用。<RouterLink class="fb-link" to="/focusbuddy/focus">重新选择专注范围</RouterLink></p>
    <div class="feedback-area" aria-live="polite"><p v-if="!state.online" role="status">网络已断开。恢复连接后将同步专注状态。</p><p v-else-if="!state.synchronized && state.loaded" role="status">正在同步专注状态…</p><div v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</div><p v-if="state.notice" class="fp-caption" role="status">{{ state.notice }}</p><p v-if="state.busy" class="fp-caption" role="status">正在处理，请稍候…</p></div>
    <div v-if="immersive" class="fp-focus-toolbar">
      <span class="fb-badge">{{ focusSessionLabel(session) }}</span>
      <button ref="exitImmersiveBtn" class="fb-button fb-button-secondary" @click="exitImmersive">退出沉浸</button>
      <button ref="moreBtn" class="fb-button fb-button-secondary" :aria-expanded="moreOpen" @click="moreOpen = !moreOpen">更多</button>
      <div v-if="moreOpen" class="fp-focus-more">
        <button class="fb-button fb-button-secondary" @click="toggleFullscreen">{{ isFullscreen ? '退出全屏' : '全屏显示' }}</button>
        <button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="focus.refresh()">重新读取状态</button>
        <button ref="cancelBtn" class="fb-button fb-button-secondary" :disabled="locked || !!confirmation" @click="confirmation = 'cancel'">取消本次专注</button>
      </div>
    </div>
    <p v-if="fullscreenNotice" class="fp-inline-feedback" role="status">{{ fullscreenNotice }}</p>
    <div class="fp-focus-layout" :class="{ 'is-immersive': immersive }">
      <section class="fp-panel fp-focus-main" aria-labelledby="session-title" :aria-busy="!!state.busy">
        <div v-if="!immersive" class="fp-panel-heading">
          <div class="fb-section-heading">
            <span class="fb-badge" :class="session?.status === 'RUNNING' ? 'fb-badge-success' : session?.status === 'PAUSED' ? 'fb-badge-warning' : session?.status === 'CANCELLED' ? 'fb-badge-danger' : ''">
              <span v-if="active" class="fb-status-dot" :class="session.status === 'RUNNING' ? 'is-live' : 'is-paused'" aria-hidden="true" />
              <span>{{ session ? focusSessionLabel(session) : '准备专注' }}</span>
            </span>
          </div>
          <WorkspaceIcon name="timer" />
        </div>
        <div class="fp-focus-companion">
          <CompanionOrb :state="orbState" />
          <span id="session-title" role="status">{{ statusText }}</span>
        </div>
        <p class="fp-focus-task-title">{{ (immersive && currentStep) || selected?.title || (session ? '当前任务' : '选择一项任务，从眼前的一步开始。') }}</p>
        <p v-if="immersive && currentStep" class="fp-muted">{{ selected?.title || '当前任务' }}</p>
        <div class="fp-focus-time" role="timer" aria-live="off">{{ formatFocusTime(session ? state.remainingSeconds : validDuration ? minutes * 60 : 0) }}</div>
        <p v-if="!immersive" class="fp-muted">{{ session ? (session.stepId ? currentStep || '已关联微步骤' : '整个任务') : (stepId ? list.savedTask?.steps.find(step => String(step.id) === stepId)?.description : '整个任务') }}</p>
        <p v-if="state.atDeadline" class="fp-caption" role="status">时间已到，正在确认结果…</p>
        <p v-else-if="terminal" class="fp-caption">{{ session.endReason === 'EXPIRED' ? '专注时间已到。' : '计时已停止，显示结束时的剩余时间。' }}</p>
        <p v-else-if="session?.status === 'PAUSED'" class="fp-caption">计时已暂停。准备好后可以继续。</p>
        <div v-if="state.pendingStart" class="fp-confirm" role="status">
          <p>待核对启动 · {{ list.items.find(item => item.id === state.pendingStart.taskId)?.title || '任务' }} #{{ state.pendingStart.taskId }} · {{ state.pendingStart.body.stepId ? '步骤 #' + state.pendingStart.body.stepId : '整个任务' }} · {{ state.pendingStart.body.durationSeconds / 60 }} 分钟</p>
          <button class="fb-button" :disabled="!!state.busy || !state.online" @click="focus.start()">按原请求重试启动</button>
        </div>
        <div v-if="!session && !state.pendingStart" class="fp-focus-actions"><button class="fb-button fb-button-primary" :disabled="!mayStart || !!confirmation" @click="start"><WorkspaceIcon name="play" />{{ validDuration ? `开始 ${minutes} 分钟专注` : '请调整时长' }}</button></div>
        <div v-else-if="active" class="fp-focus-actions">
          <button v-if="session.status === 'RUNNING'" class="fb-button fb-button-primary" :disabled="locked || state.atDeadline || !!confirmation" @click="focus.act('pause')"><WorkspaceIcon name="pause" />暂停</button>
          <button v-else class="fb-button fb-button-primary" :disabled="locked || !!confirmation" @click="focus.act('resume')"><WorkspaceIcon name="play" />恢复专注</button>
          <button ref="endBtn" class="fb-button fb-button-secondary" :disabled="locked || !!confirmation" @click="confirmation = 'end'">结束本次专注</button>
          <button v-if="!immersive" ref="cancelBtn" class="fb-button fb-button-secondary" :disabled="locked || !!confirmation" @click="confirmation = 'cancel'">取消本次专注</button>
          <button v-if="!immersive" ref="enterImmersiveBtn" class="fb-button fb-button-secondary" :disabled="!!confirmation" @click="enterImmersive">进入沉浸专注</button>
        </div>
        <div v-if="confirmation" class="fp-confirm" role="group" aria-label="确认专注操作"><p>{{ confirmation === 'end' ? '确认结束本次专注？' : '确认取消本次专注？' }}</p><div class="fp-actions"><button ref="backBtn" class="fb-button fb-button-secondary" :disabled="locked" @click="dismissConfirmation">返回调整</button><button class="fb-button fb-button-primary" :disabled="locked" @click="perform">{{ confirmation === 'end' ? '确认结束' : '确认取消专注' }}</button></div></div>
        <RouterLink v-if="active && !locked && !state.atDeadline && !confirmation" class="fb-link"
          :to="{ name: 'focusbuddy-assistant', query: { helpTask: String(session.taskId), helpSession: String(session.id),
            ...(session.stepId ? { helpStep: String(session.stepId) } : {}) } }">我卡住了</RouterLink>
        <div v-for="entry in state.feedbackQueue" :key="entry.sessionId" class="fp-separated fp-focus-feedback">
          <p>待核对反馈 · 任务 #{{ entry.taskId }} · 专注 #{{ entry.sessionId }} · {{ entry.reportedStarted ? '有开始' : '还没有' }}</p>
          <div class="fp-actions">
            <button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="focus.checkFeedback(entry.sessionId)">核对反馈</button>
            <button v-if="entry.key && state.retrySession === entry.sessionId" class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online"
              @click="focus.checkFeedback(entry.sessionId, true)">用原请求号重试这次反馈</button>
          </div>
          <p v-if="!entry.key" class="fp-caption">旧请求没有请求号，只能核对最近 20 条记录，无法安全重发。</p>
        </div>
        <div v-if="session?.status === 'CANCELLED'" class="fp-separated fp-focus-feedback">
          <p role="status">本次专注已取消，未记录完成或自述。</p>
          <div class="fp-actions">
            <button class="fb-button fb-button-secondary" :disabled="locked || !!state.pendingStart" @click="focus.prepareNext()">安排下一次专注</button>
            <RouterLink class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(session.taskId) } }">返回任务</RouterLink>
          </div>
        </div>
        <div v-else-if="session?.status === 'ENDED'" class="fp-separated fp-focus-feedback">
          <h3>这次有开始行动吗？</h3>
          <p v-if="state.feedback" class="fp-caption" role="status">已记录：{{ state.feedback.reportedStarted ? '有开始行动' : '还没有开始行动' }}。</p>
          <p v-else-if="state.pendingFeedback" class="fp-caption" role="status">反馈结果待确认，请刷新状态。</p>
          <p v-else-if="['COMPLETED', 'CANCELLED'].includes(state.task?.status)" class="fp-caption">任务已完成或取消，当前不能新增行动反馈。</p>
          <button v-else-if="skipped" class="fb-button fb-button-secondary" @click="skipped = false">已跳过，重新填写反馈</button>
          <div v-else class="fp-actions" role="group" aria-label="你的行动反馈">
            <button type="button" class="fb-button fb-button-primary" :disabled="locked" @click="focus.submitFeedback(true)">有开始</button>
            <button type="button" class="fb-button fb-button-secondary" :disabled="locked" @click="focus.submitFeedback(false)">还没有</button>
            <button type="button" class="fb-button" :disabled="locked" @click="skipped = true">跳过</button>
          </div>
          <AfterFocus @prepare="reviewing = false" :key="session.id" :session="session" :focus="focus" :locked="locked" />
          <div v-if="!state.feedback" class="fp-actions"><button class="fb-button fb-button-primary" :disabled="locked || !!state.pendingStart" @click="focus.prepareNext()">安排下一次专注</button><RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-tasks' }">回到任务</RouterLink></div>
        </div>
      </section>
      <aside v-if="!immersive" class="fp-focus-settings"><section class="fp-panel"><h2>本次安排</h2>
        <template v-if="session"><p class="fp-caption">{{ state.task?.title || '当前任务' }}</p><p class="fp-caption">专注时长 · {{ session.durationSeconds / 60 }} 分钟</p><p class="fp-caption">{{ session.stepId ? '已关联微步骤' : '整个任务' }}</p><RouterLink class="fp-next-link fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(session.taskId) } }">打开关联任务<WorkspaceIcon name="arrow" /></RouterLink></template>
        <template v-else-if="state.pendingStart"><p class="fp-caption">待确认的任务</p><p class="fp-caption">{{ state.pendingStart.body.durationSeconds / 60 }} 分钟 · {{ state.pendingStart.body.stepId ? '已关联微步骤' : '整个任务' }}</p><p class="fp-caption">请先确认上次启动结果。</p></template>
        <fieldset v-else :disabled="settingsLocked"><label for="focus-task">关联任务</label><select id="focus-task" :value="taskId" @change="chooseTask($event.target.value)"><option :value="null" disabled>请选择任务</option><option v-for="task in choices" :key="task.id" :value="task.id">{{ task.title }}</option></select><label for="focus-step">专注范围</label><select id="focus-step" v-model="stepId"><option value="">整个任务</option><option v-for="step in list.savedTask?.steps.filter(item => item.status === 'TODO') || []" :key="step.id" :value="String(step.id)">步骤 {{ step.stepOrder }} · {{ step.description }}</option></select><p v-if="overLimit || stepEstimateOverLimit" class="fp-caption">{{ stepEstimateOverLimit ? `该步骤预计 ${selectedStep.estimatedMinutes} 分钟，单次专注最长 120 分钟，已默认设为 120 分钟，不会修改步骤估时。` : '原时段超过 120 分钟，已预填 120 分钟，可自行调整。' }}</p>
          <div class="duration-picker" role="group" aria-labelledby="duration-label">
            <span id="duration-label">专注时长</span>
            <div class="duration-options">
              <button v-for="n in presets" :key="n" type="button" :aria-pressed="preset === n"
                @click="preset = n">{{ n }} 分钟</button>
              <button type="button" :aria-pressed="preset === null" :aria-expanded="preset === null"
                :aria-controls="preset === null ? 'focus-duration' : undefined" @click="chooseCustom">自定义</button>
            </div>
            <div v-if="preset === null" class="duration-custom">
              <label for="focus-duration" class="fb-sr-only">自定义专注时长（分钟）</label>
              <input id="focus-duration" ref="durationInput" v-model.number="customMinutes" type="number" min="1" max="120" step="1"
                :aria-invalid="!validDuration" aria-describedby="focus-duration-help" />
              <span aria-hidden="true">分钟</span>
              <p id="focus-duration-help" class="fp-caption" :class="{ 'fp-alert-text': !validDuration }">请输入 1–120 的整数。</p>
            </div>
          </div>
        </fieldset>
        <p v-if="list.savedTask && ['COMPLETED', 'CANCELLED'].includes(list.savedTask.status) && !session" class="fp-caption">这项任务已结束，不能开启新专注。请选择未结束的任务。</p><p v-if="list.error && !session" class="fp-caption fp-alert-text" role="alert">{{ list.error }}</p><p v-if="!choices.length && !session" class="fp-caption">当前列表没有待执行任务。可以加载更多或创建任务。</p><div v-if="!session" class="fp-actions"><button class="fb-button fb-button-secondary" :disabled="settingsLocked" @click="tasks.loadTasks()">刷新任务</button><button v-if="list.nextBeforeId !== null" class="fb-button fb-button-secondary" :disabled="settingsLocked" @click="tasks.loadTasks({ more: true })">加载更多任务</button><RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-assistant' }">创建任务</RouterLink></div>
      </section></aside>
    </div>
  </div>
</template>

<style scoped>
.duration-picker { margin-top: 20px; font-size: 13px; font-weight: 500; }
.duration-options { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 9px; margin-top: 10px; }
.duration-options button { min-height: 40px; background: var(--fb-sidebar-bg); color: var(--fb-primary); border-radius: var(--fb-radius-pill); }
.duration-options button[aria-pressed=true], .duration-options button[aria-pressed=true]:hover:not(:disabled) {
  background: var(--fb-primary); color: var(--fb-primary-text);
}
.duration-options button:disabled { opacity: .6; }
.duration-custom { margin-top: 16px; display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; column-gap: 10px; }
.duration-custom p { grid-column: 1 / -1; font-weight: 400; }
@media (prefers-reduced-motion: no-preference) { .duration-custom { animation: fb-enter 180ms ease-out; } }

.feedback-area { margin-bottom: 20px; font-size: 13px; }
.switch-target, .fp-focus-task-title, .fp-muted, .fp-caption { overflow-wrap: anywhere; }
.fp-focus-settings :is(input:not([type=radio]), select) { border-color: var(--fb-editor-border); border-radius: var(--fb-editor-radius); background: var(--fb-editor-bg); }
.fp-focus-settings :is(input, select):focus-visible { outline: 2px solid transparent; border-color: var(--fb-editor-focus); box-shadow: 0 0 0 3px var(--fb-editor-visible-ring); }
@media (forced-colors: active) { .fp-focus-settings :is(input, select):focus-visible { outline-color: Highlight; } }
</style>
