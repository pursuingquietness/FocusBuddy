<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import TodaySchedule from '../../components/focusbuddy/TodaySchedule.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import { useFocusSession } from '../../composables/useFocusSession.js'
import { isActionableTask, focusSessionLabel, formatFocusTime, isActiveSession } from '../../constants/focusbuddy.js'
import { nextAction } from '../../constants/home.js'
import api, { readCurrentUser } from '../../api/focusbuddy.js'

const props = defineProps({ owner: { type: Number, required: true } })
const focus = useFocusSession()
const timer = focus.state
const active = computed(() => isActiveSession(timer.session))
const schedule = ref(null)
const tasks = ref([])
const failed = ref(false)
const loading = ref(true)
const now = ref(Date.now())
const action = computed(() => nextAction(schedule.value, tasks.value, now.value))
const firstStep = ref('')
watch(() => active.value || timer.pendingStart || !timer.synchronized ? null : action.value?.taskId,
  async (taskId, _, cleanup) => {
    firstStep.value = ''
    if (!taskId) return
    const controller = new AbortController()
    cleanup(() => controller.abort())
    try {
      const { data } = await readCurrentUser(api, options => api.getTask(taskId, options),
        props.owner, { signal: controller.signal })
      if (data.id === taskId && isActionableTask(data)) {
        firstStep.value = data.steps.find(step => step.status === 'TODO')?.description ?? ''
      }
    } catch {
      if (!controller.signal.aborted) firstStep.value = '暂时无法读取步骤，请打开任务核对。'
    }
  })
const request = new AbortController()
let clock
onMounted(async () => {
  clock = setInterval(() => { now.value = Date.now() }, 15000)
  try {
    const { data } = await readCurrentUser(api, options => api.listTasks({ deadlineOrder: 'asc' }, options),
      props.owner, { signal: request.signal })
    if (!Array.isArray(data.items)) throw new Error('INVALID_RESPONSE')
    tasks.value = data.items
  } catch {
    if (!request.signal.aborted) failed.value = true
  } finally { loading.value = false }
})
onBeforeUnmount(() => {
  request.abort()
  clearInterval(clock)
})
</script>

<template>
  <aside class="home-rail" aria-label="今日概览">
    <section class="home-card home-next">
      <h2><WorkspaceIcon name="timer" />{{ active || timer.pendingStart ? '当前专注' : '下一步' }}</h2>
      <template v-if="timer.pendingStart">
        <p>上次启动结果还未确认。</p>
        <RouterLink class="fb-link" to="/focusbuddy/focus">核对上次启动</RouterLink>
      </template>
      <template v-else-if="active">
        <strong>{{ timer.task?.title || '当前任务' }}</strong>
        <p v-if="timer.session.stepId">{{ timer.task?.steps?.find(step => step.id === timer.session.stepId)?.description }}</p>
        <p>{{ timer.atDeadline ? '正在核对结束状态' : focusSessionLabel(timer.session) }}</p>
        <b role="timer">{{ formatFocusTime(timer.remainingSeconds) }}</b>
        <RouterLink class="fb-button fb-button-primary" to="/focusbuddy/focus">返回专注<WorkspaceIcon name="arrow" /></RouterLink>
      </template>
      <template v-else-if="timer.error || !timer.synchronized">
        <p>{{ timer.error || (timer.online ? '正在核对专注…' : '网络已断开') }}</p>
        <button v-if="timer.error" class="fb-button fb-button-secondary" :disabled="!!timer.busy || !timer.online" @click="focus.refresh()">重试</button>
      </template>
      <template v-else-if="action">
        <p>{{ action.reason }}</p>
        <RouterLink class="home-target" :to="action.to">{{ action.title }} <WorkspaceIcon name="arrow" /></RouterLink>
        <p v-if="firstStep">{{ firstStep }}</p>
      </template>
      <p v-else>{{ loading ? '正在读取任务…' : failed ? '暂时无法读取任务。' : '说说你想做的事，我们一起找个起点。' }}</p>
      <RouterLink v-if="!active && !timer.pendingStart" class="fb-link" to="/focusbuddy/tasks">查看我的任务</RouterLink>
      <RouterLink v-if="!active && timer.session" class="fb-link" to="/focusbuddy/focus">查看专注与反馈</RouterLink>
    </section>
    <section class="home-card">
      <h2><WorkspaceIcon name="calendar" />今日日程</h2>
      <TodaySchedule :owner="owner" @loaded="schedule = $event" />
      <RouterLink class="fb-link" to="/focusbuddy/schedule">查看每日日程<WorkspaceIcon name="chevron" /></RouterLink>
    </section>
  </aside>
</template>
