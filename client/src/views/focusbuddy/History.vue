<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { statusLabels, isActionableTask, isBusinessId, formatHistoryTime, historyDateInput, historyTimeWindow, statisticsView, feedbackView, eventView, historyError } from '../../constants/focusbuddy.js'
import { buildHistorySummary, groupFeedbackByLocalDate, presetRange } from '../../constants/historyReview.js'
import DatePicker from '../../components/focusbuddy/DatePicker.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
const route = useRoute(), router = useRouter()
const debugMode = computed(() => route.query.debug === '1')
const workspace = useTaskWorkspace({ list: true }), state = workspace.state
const presets = { today: '今天', week: '本周', month: '本月', last7: '近 7 天', last30: '近 30 天' }
const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
const initial = presetRange('last7')
const fromDate = ref(initial.fromDate), toDate = ref(initial.toDate)
const activePreset = ref('last7')
const statistics = ref(null), selected = ref(null), feedback = ref([]), evidence = ref(null), eventIdInput = ref('')
const feedbackGroups = computed(() => groupFeedbackByLocalDate(feedback.value))
const narrow = window.matchMedia?.('(max-width: 1100px)')
const inline = ref(narrow?.matches ?? false)
function updateWidth(event) { inline.value = event.matches }
const inlineId = computed(() => inline.value && evidence.value && evidence.value.taskId === selected.value?.id
  && feedback.value.some(row => row.id === evidence.value.id) ? evidence.value.id : null)
const loadedFeedback = ref(false), owner = ref(null), identityError = ref('')
const busy = reactive({ stats: false, feedback: false, event: false })
const errors = reactive({ stats: '', feedback: '', event: '' })
const requests = new Map()
let disposed = false
function hideOldIdentity(error) {
  identityError.value = historyError(error)
  statistics.value = null; selected.value = null; feedback.value = []; evidence.value = null
  state.items = []; state.savedTask = null; state.user = null
  for (const request of requests.values()) request.abort()
  for (const key of Object.keys(busy)) busy[key] = false
}
async function read(section, fetchData, apply) {
  if (disposed || identityError.value) return
  requests.get(section)?.abort()
  const request = new AbortController()
  requests.set(section, request); busy[section] = true; errors[section] = ''
  const current = () => !disposed && !request.signal.aborted && requests.get(section) === request
  try {
    if (!state.online) throw new Error('OFFLINE')
    const result = await readCurrentUser(api, fetchData, owner.value ?? state.user?.id, { signal: request.signal })
    if (!current()) return
    owner.value = String(result.user.id)
    apply(result.data)
  } catch (error) {
    if (!current()) return
    if (error.code === 'IDENTITY_CHANGED' || error.code === 'FORBIDDEN' || error.response?.status === 403) hideOldIdentity(error)
    errors[section] = historyError(error, section)
    if (section === 'event' && error.response?.status === 404 && selected.value && feedback.value.some(row => row.id === route.query.eventId)) {
      void selectTask(selected.value.id)
    }
  } finally { if (requests.get(section) === request) busy[section] = false }
}
function period(key) {
  const range = presetRange(key)
  activePreset.value = key
  fromDate.value = range.fromDate
  toDate.value = range.toDate
  return loadStatistics()
}
async function loadStatistics() {
  requests.get('stats')?.abort(); busy.stats = false
  statistics.value = null; errors.stats = ''
  let range
  try { range = historyTimeWindow(fromDate.value, toDate.value) }
  catch (error) { errors.stats = historyError(error, 'stats'); return }
  await read('stats', options => api.getStatistics(range, options), data => { statistics.value = statisticsView(data, range) })
}
async function selectTask(id) {
  requests.get('feedback')?.abort(); selected.value = null; feedback.value = []; loadedFeedback.value = false; errors.feedback = ''
  if (id === undefined) { busy.feedback = false; return }
  if (!isBusinessId(id) || !Number.isSafeInteger(Number(id))) { errors.feedback = '此任务链接无效，请从任务列表重新打开。'; busy.feedback = false; return }
  await read('feedback', options => Promise.all([api.getTask(id, options), api.listFeedback(id, options)]), ([task, result]) => {
    if (!Number.isSafeInteger(task?.id) || String(task.id) !== id || typeof task.title !== 'string' || !task.title.trim() || !Object.hasOwn(statusLabels, task.status)) throw Object.assign(new Error('INVALID_HISTORY_DATA'), { code: 'INVALID_HISTORY_DATA' })
    const rows = feedbackView(result, id)
    selected.value = { id, title: task.title, status: task.status }; feedback.value = rows; loadedFeedback.value = true
  })
}
async function loadEvent(id = route.query.eventId) {
  requests.get('event')?.abort(); evidence.value = null; errors.event = ''
  eventIdInput.value = typeof id === 'string' ? id : ''
  if (id === undefined) { busy.event = false; return }
  if (!isBusinessId(id)) { errors.event = debugMode.value ? '请输入有效的原始事件编号。' : '此记录链接无效。'; busy.event = false; return }
  await read('event', options => api.getEvent(id, options), data => { evidence.value = eventView(data, id) })
}
function chooseTask(id) {
  if (String(id) === route.query.taskId) return selectTask(String(id))
  const query = { ...route.query, taskId: String(id) }
  delete query.eventId
  return router.replace({ query })
}
function openEvidence(id = eventIdInput.value.trim()) {
  if (id === route.query.eventId) return loadEvent(id)
  return router.replace({ query: { ...route.query, eventId: id } })
}
const scheduleFromFeedback = id => ({ name: 'focusbuddy-schedule', query: { feedbackEventId: id } })
function reloadPage() { window.location.reload() }
watch(() => route.query.taskId, selectTask, { immediate: true })
watch(() => route.query.eventId, loadEvent, { immediate: true })
watch(() => state.user?.id, id => {
  if (id && owner.value && String(id) !== owner.value) hideOldIdentity({ code: 'IDENTITY_CHANGED' })
})
onMounted(() => {
  narrow?.addEventListener('change', updateWidth)
  void loadStatistics()
})
onBeforeUnmount(() => narrow?.removeEventListener('change', updateWidth))
onBeforeUnmount(() => { disposed = true; for (const request of requests.values()) request.abort() })
</script>

<template>
  <div class="fp-page">
    <PageHeading title="历史记录" />
    <div v-if="identityError" class="fp-inline-feedback" role="alert">{{ identityError }}<button class="fb-button fb-button-secondary" @click="reloadPage">重新载入页面</button></div>
    <template v-else>
      <section aria-labelledby="statistics-title" :aria-busy="busy.stats">
        <h2 id="statistics-title">基础统计</h2>
        <form class="fp-actions fp-statistics-range" @submit.prevent="loadStatistics">
          <button v-for="(label, key) in presets" :key="key" :aria-pressed="activePreset === key" type="button" class="fb-button fb-button-secondary" :disabled="busy.stats || !state.online" @click="period(key)">{{ label }}</button>
          <DatePicker v-model="fromDate" @update:model-value="activePreset = null" label="开始日期（包含）" :disabled="busy.stats" />
          <DatePicker v-model="toDate" @update:model-value="activePreset = null" label="结束日期（包含）" :disabled="busy.stats" />
          <button class="fb-button fb-button-primary" :disabled="busy.stats || !state.online">读取统计</button>
        </form>
        <p class="fp-caption">浏览器时区 <span :title="timeZone">{{ timeZone.replaceAll('/', ' / ') }}</span> · 含首尾两天，实际跨度最多 366 天。</p>
        <div class="fp-panel history-review" aria-live="polite">
          <h3>这段时间的回顾</h3>
          <p v-if="busy.stats" role="status">正在读取统计…</p>
          <div v-else-if="errors.stats" class="fp-inline-feedback" role="alert">{{ errors.stats }}
            <button class="fb-button fb-button-secondary" :disabled="!state.online" @click="loadStatistics">重试</button>
          </div>
          <p v-else-if="statistics">{{ buildHistorySummary(statistics) }}</p>
        </div>
        <template v-if="statistics"><p class="fp-caption">本次统计 {{ historyDateInput(new Date(statistics.from)) }} 至 {{ historyDateInput(new Date(Date.parse(statistics.to) - 1)) }}</p><section class="fp-history-summary" aria-label="三类独立统计"><div><span>任务完成</span><strong>{{ statistics.completed }} <small>项</small></strong></div><div><span>专注结束原因</span><strong>{{ statistics.userEnded }} <small>次手动结束</small></strong><p>自然到期 {{ statistics.expired }} 次</p></div><div><span>用户自述已启动</span><strong>{{ statistics.started }} <small>次</small></strong><p>用户自述未启动 {{ statistics.notStarted }} 次</p></div></section></template>
        <details class="fp-caption">
          <summary>查看统计口径</summary>
          <p>按浏览器时区，以开始日期本地午夜为起点，至结束日期次日的本地午夜，左闭右开（含起点，不含终点）。</p>
          <p>任务完成、专注结束和用户自述分别统计。专注只统计自然到期和手动结束，取消不计入结束。</p>
        </details>
      </section>
      <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复连接后请手动重试。</p>
      <div class="fp-master-detail fp-history-columns">
        <section aria-labelledby="history-list-title"><div class="fp-panel-heading"><h2 id="history-list-title">任务与反馈</h2><button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()">刷新任务列表</button></div>
          <p class="fp-caption">按最近创建排列 · 已加载 {{ state.items.length }} 项。选择任务可查看对应的行动反馈。</p>
          <p v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</p><p v-if="state.busy" role="status">正在读取任务列表…</p>
          <p v-if="state.listLoaded && !state.items.length" class="fp-caption">还没有可读取的任务。</p>
          <div class="fp-list"><button v-for="task in state.items" :key="task.id" class="fp-list-row" :class="{ 'is-selected': selected?.id === String(task.id) }" :aria-pressed="selected?.id === String(task.id)" :disabled="!!state.busy || busy.feedback || !state.online" @click="chooseTask(task.id)"><WorkspaceIcon name="history" /><span><strong>{{ task.title }}</strong><small>{{ formatHistoryTime(task.createdAt) }}<template v-if="task.category"> · {{ task.category }}</template></small></span><span class="fb-badge" :class="task.status === 'IN_PROGRESS' ? 'fb-badge-success' : task.status === 'CANCELLED' ? 'fb-badge-danger' : ''">{{ statusLabels[task.status] || task.status }}</span><WorkspaceIcon name="chevron" /></button></div>
          <div v-if="state.nextBeforeId !== null" class="fp-actions"><button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks({ more: true })">加载更多任务</button></div><p v-if="state.listLoaded && state.items.length && state.nextBeforeId === null" class="fp-caption">已到任务列表末尾。</p>
          <div class="fp-separated" :aria-busy="busy.feedback"><p v-if="busy.feedback" role="status">正在读取任务反馈…</p><p v-if="errors.feedback" class="fp-inline-feedback" role="alert">{{ errors.feedback }}</p>
            <template v-if="selected"><h3 class="fp-detail-title">{{ selected.title }}</h3><p class="fp-caption">当前{{ statusLabels[selected.status] }} · 最近 {{ feedback.length }} 条行动反馈</p><div class="fp-actions"><RouterLink class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: selected.id } }">打开任务详情</RouterLink><button class="fb-button fb-button-secondary" :disabled="busy.feedback || !state.online" @click="selectTask(selected.id)">刷新反馈</button></div></template>
            <p v-if="loadedFeedback && !feedback.length" class="fp-caption">此任务还没有用户自述反馈。</p><p v-if="!selected && !busy.feedback && !errors.feedback" class="fp-caption">选择一项任务查看反馈。</p>
            <p class="fp-caption">以下为所选任务最近最多 20 条行动反馈，独立于上方统计时间范围。</p>
            <section v-for="group in feedbackGroups" :key="group.date" class="feedback-day">
              <h3>{{ group.date }}</h3>
              <ul class="fp-feedback-list">
                <li v-for="row in group.items" :key="row.id">
                  <p>用户自述{{ row.reportedStarted ? '已启动' : '未启动' }} · {{ formatHistoryTime(row.createdAt) }}</p>
                  <p class="fp-caption">{{ row.sessionId ? '关联了一次专注' : '未关联专注' }}</p>
                  <div class="fp-actions">
                    <RouterLink v-if="isActionableTask(selected) && state.online" class="fb-button fb-button-secondary" :to="{ path: '/focusbuddy/focus', query: { taskId: selected.id } }">重新尝试</RouterLink>
                    <button class="fb-button fb-button-secondary" :disabled="busy.event || !state.online" :aria-pressed="evidence?.id === row.id" @click="openEvidence(row.id)">查看详情</button>
                    <RouterLink v-if="!row.reportedStarted && isActionableTask(selected) && state.online" class="fb-button fb-button-secondary"
                      :to="scheduleFromFeedback(row.id)">根据这条反馈调整日程</RouterLink>
                  </div>
                  <div v-if="inlineId === row.id" id="feedback-detail" />
                </li>
              </ul>
            </section>
          </div>
        </section>
        <Teleport :key="inlineId" defer :to="inlineId ? '#feedback-detail' : null" :disabled="!inlineId">
          <section class="fp-panel history-evidence" :class="{ 'has-event': route.query.eventId || busy.event || errors.event }" aria-labelledby="evidence-title" :aria-busy="busy.event"><h2 id="evidence-title">记录详情</h2><form v-if="debugMode" class="fp-actions fp-event-form" @submit.prevent="openEvidence()"><label for="history-event-id">原始事件编号<input id="history-event-id" v-model="eventIdInput" inputmode="numeric" maxlength="19" placeholder="输入事件编号" /></label><button class="fb-button fb-button-secondary" :disabled="busy.event || !state.online">读取详情</button></form>
            <p v-if="busy.event" role="status">正在读取详情…</p><p v-if="errors.event" class="fp-inline-feedback" role="alert">{{ errors.event }}</p><div v-if="route.query.eventId" class="fp-actions"><button class="fb-button fb-button-secondary" :disabled="busy.event || !state.online" @click="loadEvent(route.query.eventId)">刷新详情</button></div>
            <template v-if="evidence"><h3 class="fp-detail-title">{{ evidence.title }}</h3><dl class="fp-facts"><div><dt>记录类型</dt><dd>{{ evidence.label }}</dd></div><div><dt>记录时间</dt><dd>{{ formatHistoryTime(evidence.time) }}</dd></div><div><dt>当前任务状态</dt><dd>{{ statusLabels[evidence.taskStatus] }}</dd></div><div><dt>关联专注</dt><dd>{{ evidence.sessionId ? '关联了一次专注' : '未关联专注' }}</dd></div></dl><details class="fp-evidence-technical"><summary>查看记录字段</summary><dl class="fp-facts"><div v-for="row in evidence.facts" :key="row.label"><dt>{{ row.label }}</dt><dd>{{ row.value }}</dd></div></dl></details>
            <p class="fp-caption">来自已核验的任务事件。{{ isActionableTask({ status: evidence.taskStatus }) ? '重新尝试只会打开专注设置。' : '任务已结束，仅供回顾。' }}</p>
            <div class="fp-actions">
              <RouterLink v-if="isActionableTask({ status: evidence.taskStatus }) && state.online" class="fb-button fb-button-secondary" :to="{ path: '/focusbuddy/focus', query: { taskId: evidence.taskId } }">重新尝试</RouterLink>
              <RouterLink v-if="evidence.type === 'USER_REPORTED_NOT_STARTED' && isActionableTask({ status: evidence.taskStatus }) && state.online"
                class="fb-button fb-button-secondary" :to="scheduleFromFeedback(evidence.id)">根据这条反馈调整日程</RouterLink>
              <RouterLink class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: evidence.taskId } }">查看关联任务</RouterLink>
            </div></template>
            <p v-else-if="!busy.event && !errors.event" class="fp-caption">选择一条任务反馈查看详情。</p>
          </section>
        </Teleport>
      </div>
    </template>
  </div>
</template>

<style scoped>
.history-review, .feedback-day { margin-top: 20px; }
.history-review p { margin-top: 8px; }
.fp-statistics-range > * { min-width: 0; max-width: 100%; }
@media (max-width: 1100px) {
  #feedback-detail { margin-top: 16px; }
  .fp-history-columns > .history-evidence.has-event { grid-row: 1; }
}
.fp-statistics-range { margin-top: 16px; align-items: end; }
.fp-event-form label { display: grid; gap: 8px; font-size: 12px; min-width: 0; }
.fp-event-form input { max-width: 100%; min-width: 0; }
.fp-event-form { margin: 20px 0; align-items: end; }
.fp-event-form label { flex: 1 1 160px; }
.fp-detail-title, .fp-facts dd, .fp-list-row strong { overflow-wrap: anywhere; }
.fp-feedback-list { list-style: none; padding: 0; }
.fp-feedback-list li { padding: 16px 0; border-bottom: 1px solid var(--fb-border); overflow-wrap: anywhere; }
</style>
