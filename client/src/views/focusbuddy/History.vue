<script setup>
import { onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { statusLabels, isActionableTask, isBusinessId, formatHistoryTime, historyDateInput, historyTimeWindow, statisticsView, feedbackView, eventView, historyError } from '../../constants/focusbuddy.js'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
const route = useRoute(), router = useRouter()
const workspace = useTaskWorkspace({ list: true }), state = workspace.state
const today = new Date(), first = new Date(today), end = new Date(today)
first.setDate(first.getDate() - 6); end.setDate(end.getDate() + 1)
const fromDate = ref(historyDateInput(first)), toDate = ref(historyDateInput(end))
const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone
const statistics = ref(null), selected = ref(null), feedback = ref([]), evidence = ref(null), eventIdInput = ref('')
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
  if (!isBusinessId(id) || !Number.isSafeInteger(Number(id))) { errors.feedback = '任务编号无效，请从真实任务列表进入。'; busy.feedback = false; return }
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
  if (!isBusinessId(id)) { errors.event = '事件编号无效，请使用原始正整数编号。'; busy.event = false; return }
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
onMounted(loadStatistics)
onBeforeUnmount(() => { disposed = true; for (const request of requests.values()) request.abort() })
</script>

<template>
  <div class="fp-page">
    <header class="fp-page-heading"><div><h1>历史记录</h1><p>读取真实任务、反馈与事件，分清每一类事实。</p></div></header>
    <p class="fp-live-identity">{{ state.user ? '本机开发身份 · ' + state.user.displayName : '正在核对本机开发身份' }}</p>
    <div v-if="identityError" class="fp-inline-feedback" role="alert">{{ identityError }}<button class="fb-button fb-button-secondary" @click="reloadPage">重新载入页面</button></div>
    <template v-else>
      <section aria-labelledby="statistics-title" :aria-busy="busy.stats">
        <h2 id="statistics-title">基础统计</h2>
        <form class="fp-actions fp-statistics-range" @submit.prevent="loadStatistics"><label for="stats-from">开始日期（包含）<input id="stats-from" v-model="fromDate" type="date" min="0001-01-01" max="9999-12-31" required :disabled="busy.stats" /></label><label for="stats-to">结束日期（不包含）<input id="stats-to" v-model="toDate" type="date" min="0001-01-01" max="9999-12-31" required :disabled="busy.stats" /></label><button class="fb-button fb-button-primary" :disabled="busy.stats || !state.online">读取统计</button></form>
        <p class="fp-caption">日期按本地时区 {{ timezone }} 的零点转换；区间左闭右开，最多 366 天。此范围只作用于统计。</p>
        <p v-if="busy.stats" role="status">正在读取统计…</p><p v-if="errors.stats" class="fp-inline-feedback" role="alert">{{ errors.stats }}</p>
        <template v-if="statistics"><p class="fp-caption">本次统计：{{ formatHistoryTime(statistics.from) }}（包含）至 {{ formatHistoryTime(statistics.to) }}（不包含）</p><section class="fp-history-summary" aria-label="三类独立统计"><div><span>任务完成</span><strong>{{ statistics.completed }} <small>项</small></strong></div><div><span>专注结束原因</span><strong>{{ statistics.userEnded }} <small>次手动结束</small></strong><p>自然到期 {{ statistics.expired }} 次</p></div><div><span>用户自述已启动</span><strong>{{ statistics.started }} <small>次</small></strong><p>用户自述未启动 {{ statistics.notStarted }} 次</p></div></section></template>
        <p class="fp-caption">任务完成、时间盒结束与用户自述分别计数；计划或剩余时间不代表实际投入，不据此计算成功率。</p>
      </section>
      <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复连接后请手动重试。</p>
      <div class="fp-master-detail fp-history-columns">
        <section aria-labelledby="history-list-title"><div class="fp-panel-heading"><h2 id="history-list-title">任务与反馈</h2><button class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks()">刷新任务列表</button></div>
          <p class="fp-caption">任务按创建 ID 倒序 · 已加载 {{ state.items.length }} 项。逐项读取最近 20 条反馈，不是全站事件流，也不按上方日期筛选。</p>
          <p v-if="state.error" class="fp-inline-feedback" role="alert">{{ state.error }}</p><p v-if="state.busy" role="status">正在读取任务列表…</p>
          <p v-if="state.listLoaded && !state.items.length" class="fp-caption">还没有可读取的任务。</p>
          <div class="fp-list"><button v-for="task in state.items" :key="task.id" class="fp-list-row" :class="{ 'is-selected': selected?.id === String(task.id) }" :aria-pressed="selected?.id === String(task.id)" :disabled="!!state.busy || busy.feedback || !state.online" @click="chooseTask(task.id)"><WorkspaceIcon name="history" /><span><strong>{{ task.title }}</strong><small>{{ formatHistoryTime(task.createdAt) }}<template v-if="task.category"> · {{ task.category }}</template></small></span><span class="fb-badge">{{ statusLabels[task.status] || task.status }}</span><WorkspaceIcon name="chevron" /></button></div>
          <button v-if="state.nextBeforeId !== null" class="fb-button fb-button-secondary" :disabled="!!state.busy || !state.online" @click="workspace.loadTasks({ more: true })">加载更多任务</button><p v-if="state.listLoaded && state.items.length && state.nextBeforeId === null" class="fp-caption">已到任务列表末尾。</p>
          <div class="fp-separated" :aria-busy="busy.feedback"><p v-if="busy.feedback" role="status">正在读取任务反馈…</p><p v-if="errors.feedback" class="fp-inline-feedback" role="alert">{{ errors.feedback }}</p>
            <template v-if="selected"><h3 class="fp-detail-title">{{ selected.title }}</h3><p class="fp-caption">当前{{ statusLabels[selected.status] }} · 最近 {{ feedback.length }} 条自述，按事件 ID 倒序。</p><RouterLink :to="{ name: 'focusbuddy-task', params: { taskId: selected.id } }">打开任务详情</RouterLink><button class="fb-button" :disabled="busy.feedback || !state.online" @click="selectTask(selected.id)">刷新反馈</button></template>
            <p v-if="loadedFeedback && !feedback.length" class="fp-caption">此任务还没有用户自述反馈。</p><p v-if="!selected && !busy.feedback && !errors.feedback" class="fp-caption">选择任务，读取其真实反馈。</p>
            <ul class="fp-feedback-list">
              <li v-for="row in feedback" :key="row.id">
                <p>用户自述{{ row.reportedStarted ? '已启动' : '未启动' }} · {{ formatHistoryTime(row.createdAt) }}</p>
                <p class="fp-caption">事件 #{{ row.id }} · {{ row.sessionId ? '关联专注 #' + row.sessionId : '任务级自述，未关联专注' }}</p>
                <div class="fp-actions">
                  <button class="fb-button fb-button-secondary" :disabled="busy.event || !state.online" @click="openEvidence(row.id)">查看证据 #{{ row.id }}</button>
                  <RouterLink v-if="!row.reportedStarted && isActionableTask(selected) && state.online" class="fb-button fb-button-secondary"
                    :to="scheduleFromFeedback(row.id)">根据这条反馈调整日程</RouterLink>
                </div>
              </li>
            </ul>
          </div>
        </section>
        <section class="fp-panel" aria-labelledby="evidence-title" :aria-busy="busy.event"><h2 id="evidence-title">事件证据详情</h2><form class="fp-actions fp-event-form" @submit.prevent="openEvidence()"><label for="history-event-id">原始事件编号<input id="history-event-id" v-model="eventIdInput" inputmode="numeric" maxlength="19" placeholder="从反馈或助手引用复制编号" /></label><button class="fb-button fb-button-secondary" :disabled="busy.event || !state.online">读取证据</button></form>
          <p v-if="busy.event" role="status">正在复查事件可见性…</p><p v-if="errors.event" class="fp-inline-feedback" role="alert">{{ errors.event }}</p><button v-if="route.query.eventId" class="fb-button" :disabled="busy.event || !state.online" @click="loadEvent(route.query.eventId)">重新读取证据</button>
          <template v-if="evidence"><h3 class="fp-detail-title">{{ evidence.title }}</h3><dl class="fp-facts"><div><dt>原始事件</dt><dd>#{{ evidence.id }} · {{ evidence.label }}</dd></div><div><dt>事件发生时间</dt><dd>{{ formatHistoryTime(evidence.time) }}</dd></div><div><dt>当前任务状态</dt><dd>{{ statusLabels[evidence.taskStatus] }}</dd></div><div><dt>关联专注</dt><dd>{{ evidence.sessionId ? '#' + evidence.sessionId : '未关联专注' }}</dd></div><div v-for="row in evidence.facts" :key="row.label"><dt>{{ row.label }}</dt><dd>{{ row.value }}</dd></div></dl><RouterLink :to="{ name: 'focusbuddy-task', params: { taskId: evidence.taskId } }">打开关联任务 #{{ evidence.taskId }}</RouterLink><p class="fp-caption">来源：当前用户可见的后端事件详情。当前任务状态不代表事件发生时的状态。</p></template>
          <p v-else-if="!busy.event && !errors.event" class="fp-caption">从任务反馈进入，或输入助手引用的原始事件编号。没有通用事件列表。</p>
          <RouterLink v-if="evidence?.type === 'USER_REPORTED_NOT_STARTED' && isActionableTask({ status: evidence.taskStatus }) && state.online"
            class="fb-button fb-button-secondary" :to="scheduleFromFeedback(evidence.id)">根据这条反馈调整日程</RouterLink>
          <p class="fp-caption">不存在、已删除或无权限的证据统一不可见；刷新会重新核验，不以模型描述补全事实。</p>
        </section>
      </div>
    </template>
  </div>
</template>

<style scoped>
.fp-statistics-range { margin-top: 16px; align-items: end; }
.fp-statistics-range label, .fp-event-form label { display: grid; gap: 8px; font-size: 12px; min-width: 0; }
.fp-statistics-range input, .fp-event-form input { max-width: 100%; min-width: 0; }
.fp-event-form { margin: 20px 0; align-items: end; }
.fp-event-form label { flex: 1 1 160px; }
.fp-detail-title, .fp-facts dd, .fp-list-row strong { overflow-wrap: anywhere; }
.fp-feedback-list { list-style: none; padding: 0; }
.fp-feedback-list li { padding: 16px 0; border-bottom: 1px solid var(--fb-border); overflow-wrap: anywhere; }
</style>
