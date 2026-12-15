<script setup>
import TaskProgress from '../../components/focusbuddy/TaskProgress.vue'
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import ManualTask from '../../components/focusbuddy/ManualTask.vue'
import { useRoute, useRouter } from 'vue-router'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import api from '../../api/focusbuddy.js'
import { createTaskFeedback } from '../../composables/taskFeedback.js'
import { isActionableTask, statusLabels, formatTaskDate, formatHistoryTime, feedbackView, historyError } from '../../constants/focusbuddy.js'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineOrder from '../../components/focusbuddy/DeadlineOrder.vue'
import DeadlineLabel from '../../components/focusbuddy/DeadlineLabel.vue'
import DeadlineEditor from '../../components/focusbuddy/DeadlineEditor.vue'
import OrderMove from '../../components/focusbuddy/OrderMove.vue'
import { afterDeadline, orderedSteps } from '../../constants/taskDeadlines.js'
const route = useRoute()
const router = useRouter()
const copying = ref(false)
const stepConfirmation = ref(null)
watch(() => route.params.taskId, () => {
  copying.value = false
  stepConfirmation.value = null
  confirming.value = ''
})
const workspace = useTaskWorkspace({ taskId: () => route.params.taskId, deadlineScope: 'step' })
const state = workspace.state
const confirming = ref('')
const feedback = ref([]), feedbackError = ref(''), feedbackBusy = ref(false), feedbackLoaded = ref(false)
const directFeedback = createTaskFeedback(api, { storage: {
  getItem: key => window.sessionStorage.getItem(key),
  setItem: (key, value) => window.sessionStorage.setItem(key, value)
} })
const reports = directFeedback.state
const confirmedNotStarted = ref(null)
const pendingReports = computed(() => reports.owner === String(state.user?.id)
  ? reports.pending.filter(entry => entry.taskId === state.savedTask?.id) : [])
let feedbackRequest, disposed = false

function checkAccess() {
  if (!directFeedback.accessLost) return true
  state.error = reports.error
  state.savedTask = null
  state.user = null
  return false
}

async function reportAction(value, entry = null) {
  const id = state.savedTask?.id
  const owner = state.user?.id
  if (!id || locked.value || feedbackBusy.value || reports.owner !== String(owner)) return
  if (!entry && (!isActionableTask(state.savedTask) || pendingReports.value.length)) return
  if (entry && value && terminal.value) return
  confirmedNotStarted.value = null
  const row = entry ? await directFeedback.check(entry.key ?? entry.taskId, value) : await directFeedback.submit(id, value)
  if (disposed || state.savedTask?.id !== id || state.user?.id !== owner || !checkAccess()) return
  if (row?.taskId === id && row.sessionId == null && row.reportedStarted === false
      && Number.isSafeInteger(row.id) && row.id > 0) confirmedNotStarted.value = row
  if (row || (entry && !entry.key && !reports.error)) await loadFeedback()
}

async function loadFeedback() {
  feedbackRequest?.abort()
  feedback.value = []; feedbackError.value = ''; feedbackLoaded.value = false; feedbackBusy.value = false
  const id = state.savedTask?.id, owner = state.user?.id
  if (!id || !owner || disposed) return
  const request = new AbortController()
  feedbackRequest = request; feedbackBusy.value = true
  const current = () => !disposed && !request.signal.aborted && feedbackRequest === request && state.savedTask?.id === id && state.user?.id === owner
  try {
    if (!state.online) throw new Error('OFFLINE')
    const data = await directFeedback.load(id, { signal: request.signal, owner })
    if (!current() || !checkAccess()) return
    if (!data) {
      feedbackError.value = reports.error || '反馈暂时不可用，请重新读取。'
      return
    }
    feedback.value = feedbackView(data, String(id)); feedbackLoaded.value = true
  } catch (error) {
    if (current()) {
      feedbackError.value = historyError(error, 'feedback')
      if (error.code === 'IDENTITY_CHANGED' || error.code === 'FORBIDDEN' || error.response?.status === 403) { state.savedTask = null; state.user = null; state.error = feedbackError.value }
    }
  } finally { if (feedbackRequest === request) feedbackBusy.value = false }
}
watch([() => state.savedTask?.id, () => state.user?.id], () => {
  confirmedNotStarted.value = null
  directFeedback.reset()
  void loadFeedback()
})
onBeforeUnmount(() => { disposed = true; feedbackRequest?.abort(); directFeedback.reset() })
const terminal = computed(() => ['COMPLETED', 'CANCELLED'].includes(state.savedTask?.status))
const locked = computed(() => !!state.busy || reports.busy || !state.online)
const direct = computed(() => route.query.mode === 'direct' && isActionableTask(state.savedTask))
const reportLocked = computed(() => locked.value || terminal.value || feedbackBusy.value || !feedbackLoaded.value
  || reports.owner !== String(state.user?.id) || pendingReports.value.length > 0)
function toggleDirect() {
  const query = { ...route.query }
  if (direct.value) {
    delete query.mode
    delete query.stepId
    confirmedNotStarted.value = null
    reports.notice = ''
  } else query.mode = 'direct'
  router.replace({ query })
}
const originalSteps = computed(() => state.savedTask?.steps ?? [])
const groupDraft = ref([])
watch(() => state.stepOrdering?.links.join(','), () => { groupDraft.value = [...(state.stepOrdering?.links ?? [])] })
const groups = computed(() => {
  let group = 0
  const links = state.stepOrdering?.links ?? []
  return new Map(originalSteps.value.map((step, index) => {
    if (index > 0 && !links.includes(index)) group++
    return [step.id, group]
  }))
})
function persistedSteps(mode) {
  const ids = state.stepOrdering?.[mode === 'random' ? 'randomIds' : 'customIds']
  const byId = new Map(originalSteps.value.map(step => [step.id, step]))
  return ids ? ids.map(id => byId.get(id)) : originalSteps.value
}
const sortedSteps = computed(() => state.orderMode === 'deadline'
  ? orderedSteps(originalSteps.value, state.deadlineOrder) : persistedSteps(state.orderMode))
const todoSteps = computed(() => sortedSteps.value.filter(step => step.status === 'TODO'))
const linkedStep = computed(() => todoSteps.value.find(step => String(step.id) === route.query.stepId))
const directStep = computed(() => linkedStep.value ?? todoSteps.value[0])
function canExchange(first, second) {
  return first?.status === 'TODO' && second?.status === 'TODO' && groups.value.get(first.id) === groups.value.get(second.id)
}
const canShuffleSteps = computed(() => {
  const steps = persistedSteps('random')
  return !!state.stepOrdering && steps.some((step, index) => canExchange(step, steps[index + 1]))
})
const groupChanged = computed(() => [...groupDraft.value].sort().join(',') !== state.stepOrdering?.links.join(','))
async function confirmAction() {
  if (!['completeTask', 'cancelTask'].includes(confirming.value)) return
  await workspace[confirming.value]()
  if (!state.error) confirming.value = ''
}
</script>

<template>
  <div class="fp-page">
    <PageHeading title="任务详情">
      <RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-tasks' }">
        <WorkspaceIcon name="chevronLeft" />返回任务列表
      </RouterLink>
    </PageHeading>
    <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
    <div v-if="state.error" class="fp-inline-feedback" role="alert"><span>{{ state.error }}</span><button class="fb-button fb-button-secondary" :disabled="locked" @click="confirming = ''; workspace.open(route.params.taskId)">重新读取</button></div>
    <p v-if="state.notice" class="fp-caption" role="status">{{ state.notice }}</p>
    <p v-if="state.busy" class="fp-caption" role="status">{{ state.busy === 'updating' ? '正在更新任务…' : '正在读取任务…' }}</p>
    <div v-if="state.savedTask" class="task-detail-grid" :aria-busy="!!state.busy">
      <section class="fp-panel task-steps" aria-labelledby="saved-task-title">
        <div class="fp-panel-heading">
          <span class="fb-badge" :class="{ 'fb-badge-success': state.savedTask.status === 'COMPLETED',
            'fb-badge-danger': state.savedTask.status === 'CANCELLED' }">{{ statusLabels[state.savedTask.status] }}</span>
          <button class="fb-icon-button" title="刷新任务" aria-label="刷新任务" :disabled="locked"
            @click="confirming = ''; stepConfirmation = null; workspace.open(route.params.taskId)">
            <WorkspaceIcon name="reset" />
          </button>
        </div>
        <h2 id="saved-task-title">{{ state.savedTask.title }}</h2>
        <p class="task-meta"><span v-if="state.savedTask.category">{{ state.savedTask.category }} · </span>创建于 {{ formatTaskDate(state.savedTask.createdAt) }}</p>
        <TaskProgress :steps="originalSteps" />
        <div v-if="isActionableTask(state.savedTask)" class="fp-actions">
          <button class="fb-button fb-button-secondary" type="button" :disabled="reports.busy" :aria-expanded="direct" @click="toggleDirect">
            {{ direct ? '退出直接做' : '直接做（不计时）' }}
          </button>
        </div>
        <section v-if="direct || pendingReports.length || confirmedNotStarted || reports.notice" class="direct-card" aria-label="不计时行动反馈" :aria-busy="reports.busy">
          <template v-if="direct">
            <h3>直接做（不计时）</h3>
            <p v-if="route.query.stepId !== undefined && !linkedStep" class="fp-caption" role="status">
              指定步骤已完成或不存在。{{ directStep ? '已选择下一个待办步骤。' : '当前按整个任务进行。' }}
            </p>
            <p v-if="directStep" class="direct-target">第 {{ directStep.stepOrder }} 步 · {{ directStep.description }}</p>
            <p v-else class="direct-target">当前范围为整个任务，已无待办步骤。</p>
            <p class="fp-caption">只记录你是否开始行动，不会自动完成任务或步骤。</p>
            <div class="fp-actions" role="group" aria-label="这次有开始行动吗？">
              <button type="button" class="fb-button fb-button-primary" :disabled="reportLocked" @click="reportAction(true)">有开始</button>
              <button type="button" class="fb-button fb-button-secondary" :disabled="reportLocked" @click="reportAction(false)">还没有</button>
            </div>
          </template>
          <div v-for="entry in pendingReports" :key="entry.key ?? entry.taskId" class="fp-actions">
            <span>待核对反馈 · {{ entry.reportedStarted ? '有开始' : '还没有' }}</span>
            <button class="fb-button fb-button-secondary" :disabled="locked || feedbackBusy" @click="reportAction(false, entry)">核对反馈</button>
            <button v-if="entry.key && reports.retryKeys[entry.key] === true" class="fb-button fb-button-secondary"
              :disabled="terminal || locked || feedbackBusy" @click="reportAction(true, entry)">用原请求号重试这次反馈</button>
            <p v-if="!entry.key" class="fp-caption">没有请求号保护，只能核对近期反馈，无法安全重发。</p>
          </div>
          <p v-if="reports.error" class="fp-caption fp-alert-text" role="alert">{{ reports.error }}</p>
          <p v-if="reports.notice" class="fp-caption" role="status">{{ reports.notice }}</p>
          <RouterLink v-if="confirmedNotStarted && !terminal" class="fb-link"
            :to="{ name: 'focusbuddy-schedule', query: { feedbackEventId: String(confirmedNotStarted.id) } }">按这次反馈补排</RouterLink>
        </section>
        <details class="step-options">
          <summary>步骤排序与分组</summary>
          <div class="fp-actions">
            <DeadlineOrder label="微步骤排序方式" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode"
              :disabled="locked" @change="workspace.setSort" />
            <button v-if="!terminal" type="button" class="fb-button fb-button-secondary" :disabled="locked || !canShuffleSteps"
              @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排可互换步骤</button>
          </div>
          <details v-if="!terminal && state.stepOrdering" class="fp-order-rules">
            <summary>哪些步骤可以不按顺序做？</summary>
            <p class="fp-caption">默认保留步骤的原始先后。只把没有先后依赖的相邻步骤连在一起，同一组内的所有步骤都可互换。已完成步骤保留位置。</p>
            <fieldset :disabled="locked">
              <legend class="fb-sr-only">原始相邻步骤</legend>
              <label v-for="(step, index) in originalSteps.slice(0, -1)" :key="step.id">
                <input v-model="groupDraft" type="checkbox" :value="index + 1" />
                第 {{ step.stepOrder }} 步「{{ step.description }}」与第 {{ originalSteps[index + 1].stepOrder }} 步「{{ originalSteps[index + 1].description }}」可同组
              </label>
              <p v-if="groupChanged" class="fp-caption">保存新范围会将这个任务的自定义和随机顺序恢复为原始顺序。</p>
              <button type="button" class="fb-button fb-button-secondary" :disabled="!groupChanged"
                @click="workspace.reorder({ action: 'FLEXIBLE', links: groupDraft })">保存可互换范围</button>
            </fieldset>
          </details>
        </details>
        <ol id="steps" class="fp-step-list">
          <li v-for="(step, index) in sortedSteps" :key="step.id"
            :aria-current="direct && step.id === directStep?.id ? 'step' : undefined">
            <button class="fp-step-check" :disabled="locked || terminal || step.status === 'COMPLETED'"
              :aria-label="(step.status === 'COMPLETED' ? '已完成：' : '完成步骤：') + step.description" @click="confirming = ''; stepConfirmation = step.id">
              <WorkspaceIcon v-if="step.status === 'COMPLETED'" name="check" /><span v-else>{{ step.stepOrder }}</span>
            </button>
            <div class="fp-step-content">
              <span :class="{ 'fp-completed-text': step.status === 'COMPLETED' }">{{ step.description }}</span>
              <div v-if="!terminal" class="fp-actions step-tools">
                <DeadlineEditor compact :deadline="step.deadlineAt" :task-deadline="state.savedTask.deadlineAt"
                  :label="'编辑第 ' + step.stepOrder + ' 步截止时间'" :disabled="locked" @save="workspace.updateDeadline(step.id, $event)" />
                <template v-if="step.status === 'TODO'">
                  <RouterLink class="fb-button" :to="{ path: '/focusbuddy/focus', query: { taskId: String(state.savedTask.id), stepId: String(step.id) } }"><WorkspaceIcon name="timer" />去专注</RouterLink>
                  <RouterLink class="fb-button" :to="{ name: 'focusbuddy-assistant', query: { helpTask: String(state.savedTask.id), helpStep: String(step.id) } }">我卡住了</RouterLink>
                </template>
                <div v-if="stepConfirmation === step.id && step.status === 'TODO'" class="fp-confirm" role="group" aria-label="确认完成步骤">
                  <p>完成后暂不能撤回</p>
                  <div class="fp-actions">
                    <button class="fb-button fb-button-secondary" :disabled="locked" @click="stepConfirmation = null">取消</button>
                    <button class="fb-button fb-button-primary" :disabled="locked" @click="stepConfirmation = null; workspace.completeStep(step.id)">确认完成步骤</button>
                  </div>
                </div>
              </div>
              <p v-if="step.deadlineAt" class="fp-caption"><DeadlineLabel :deadline="step.deadlineAt" :actionable="!terminal && step.status === 'TODO'" /></p>
              <p v-if="afterDeadline(step.deadlineAt, state.savedTask.deadlineAt)" class="fp-caption">此步骤晚于任务截止时间。</p>
              <OrderMove v-if="!terminal && state.orderMode === 'custom' && step.status === 'TODO'" :label="step.description"
                :up="canExchange(step, sortedSteps[index - 1])" :down="canExchange(step, sortedSteps[index + 1])"
                :disabled="locked || !state.stepOrdering" @move="workspace.reorder({ action: 'MOVE', id: step.id, direction: $event })" />
            </div>
          </li>
        </ol>
      </section>
      <aside class="task-side">
        <section class="fp-panel task-controls" aria-labelledby="task-actions">
          <h2 id="task-actions">任务安排</h2>
          <div class="task-deadline">
            <DeadlineLabel :deadline="state.savedTask.deadlineAt" :actionable="!terminal" />
            <DeadlineEditor v-if="!terminal" :deadline="state.savedTask.deadlineAt" label="编辑任务截止时间"
              :disabled="locked" @save="workspace.updateDeadline(null, $event)" />
          </div>
          <template v-if="!terminal">
            <RouterLink class="fb-button fb-button-primary" :to="{ path: '/focusbuddy/focus', query: { taskId: String(state.savedTask.id) } }">
              <WorkspaceIcon name="timer" />专注整个任务
            </RouterLink>
            <RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-schedule', query: { taskId: String(state.savedTask.id) } }">
              <WorkspaceIcon name="calendar" />安排日程与估时
            </RouterLink>
            <div class="task-decisions">
              <button class="fb-button" :disabled="locked" @click="stepConfirmation = null; confirming = 'completeTask'">标记任务完成</button>
              <button class="fb-button cancel-task" :disabled="locked" @click="stepConfirmation = null; confirming = 'cancelTask'">取消任务</button>
            </div>
            <div v-if="confirming" class="fp-confirm" role="group" aria-label="确认任务操作">
              <p>{{ confirming === 'completeTask' ? '确认完成这项任务？尚未完成的微步骤会保留原状态，专注会话不会自动结束。' : '确认取消这项任务？若有未结束的专注会话，请先处理该会话。' }}</p>
              <div class="fp-actions">
                <button class="fb-button fb-button-secondary" :disabled="locked" @click="confirming = ''">返回</button>
                <button class="fb-button fb-button-primary" :disabled="locked" @click="confirmAction">{{ confirming === 'completeTask' ? '确认完成任务' : '确认取消任务' }}</button>
              </div>
            </div>
          </template>
          <p v-else class="fp-caption">任务{{ statusLabels[state.savedTask.status] }}，当前为只读状态。</p>
          <details class="task-more">
            <summary>更多操作</summary>
            <div class="fp-actions">
              <button class="fb-button fb-button-secondary" :disabled="locked" @click="copying = true">复制为新草稿</button>
              <RouterLink class="fb-link" :to="{ name: 'focusbuddy-assistant' }">创建另一个任务</RouterLink>
            </div>
          </details>
          <ManualTask v-if="copying" :owner="state.user.id" :source="state.savedTask" @close="copying = false"
            @saved="router.push({ name: 'focusbuddy-task', params: { taskId: $event } })" />
        </section>
        <section class="fp-panel" aria-labelledby="task-feedback-title" :aria-busy="feedbackBusy">
          <div class="fp-panel-heading">
            <h2 id="task-feedback-title">自述反馈</h2>
            <button class="fb-icon-button" title="刷新反馈" aria-label="刷新反馈" :disabled="feedbackBusy || locked" @click="loadFeedback">
              <WorkspaceIcon name="reset" />
            </button>
          </div>
          <p v-if="feedbackBusy" role="status">正在读取反馈…</p>
          <p v-if="feedbackError" class="fp-inline-feedback" role="alert">{{ feedbackError }}</p>
          <p v-if="feedbackLoaded && !feedback.length" class="fp-caption">此任务还没有自述反馈。</p>
          <ul class="fp-task-feedback">
            <li v-for="row in feedback" :key="row.id">
              <p>用户自述{{ row.reportedStarted ? '已启动' : '未启动' }} · {{ formatHistoryTime(row.createdAt) }}</p>
              <p class="fp-caption">{{ row.sessionId ? '关联了一次专注' : '未关联专注' }}</p>
              <p class="fp-feedback-link"><RouterLink class="fb-link" :to="{ name: 'focusbuddy-history', query: { taskId: String(state.savedTask.id), eventId: row.id } }">查看记录详情</RouterLink></p>
            </li>
          </ul>
          <div class="fp-actions"><RouterLink class="fb-link" :to="{ name: 'focusbuddy-history', query: { taskId: String(state.savedTask.id) } }">查看此任务的历史与统计</RouterLink></div>
        </section>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.task-detail-grid { display: grid; grid-template-columns: minmax(0, 1.8fr) minmax(310px, 1fr); gap: 26px; align-items: start; overflow-wrap: anywhere; }
.task-side { display: grid; gap: 20px; min-width: 0; font-size: 14px; }
.task-steps h2 { margin-top: 10px; font-size: clamp(21px, 2vw, 27px); }
.task-meta { margin: 8px 0 26px; font-size: 13px; color: var(--fb-text-muted); }
.direct-card { margin-top: 14px; padding: 16px; border: 1px solid var(--fb-border); border-radius: 14px; background: var(--fb-editor-bg); }
.direct-card p, .direct-card .fb-link { display: block; margin-top: 8px; }
.direct-target { font-weight: 600; }
.fp-step-list li[aria-current="step"] { border-color: var(--fb-primary); background: var(--fb-editor-bg); }
.fp-step-list li[aria-current="step"] .fp-step-check { color: var(--fb-primary); border-color: currentColor; }
.step-options, .task-more { margin-top: 22px; color: var(--fb-text-muted); font-size: 14px; }
.task-detail-grid summary { cursor: pointer; }
.fp-step-list { gap: 0; margin: 18px 0 0; font-size: 16px; }
.fp-step-list li { padding: 20px 0; border-top: 1px solid var(--fb-border); }
.fp-step-list li:last-child { padding-bottom: 0; }
.fp-step-content { flex: 1; }
.step-tools { margin-top: 8px; gap: 4px; }
.step-tools .fb-button { min-height: 34px; padding-inline: 10px; font-size: 13px; }
.step-tools .fb-button:not(.fb-button-primary):not(.fb-button-secondary) { color: var(--fb-primary); }
.step-tools .fp-confirm { flex-basis: 100%; }
.task-deadline, .task-decisions { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; }
.task-deadline { margin: 18px 0; color: var(--fb-text-muted); }
.task-controls > .fb-button { width: 100%; margin-top: 10px; }
.task-decisions { margin-top: 16px; gap: 4px; }
.task-decisions .fb-button { padding-inline: 8px; }
.task-decisions .cancel-task { color: var(--fb-danger-text); }
.task-more { padding-top: 16px; border-top: 1px solid var(--fb-border); }
@media (max-width: 1050px) { .task-detail-grid { grid-template-columns: minmax(0, 1fr); } }
.fp-step-content { min-width: 0; overflow-wrap: anywhere; }
.fp-order-rules { margin-block: 14px; overflow-wrap: anywhere; font-size: 13px; }
.fp-order-rules summary { cursor: pointer; font-weight: 500; }
.fp-order-rules fieldset { display: grid; gap: 8px; border: 0; margin: 10px 0 0; padding: 0; }
.fp-order-rules label { display: flex; align-items: flex-start; gap: 8px; }
.fp-order-rules button { justify-self: start; }
.fp-task-feedback { list-style: none; padding: 0; margin-top: 8px; }
.fp-task-feedback li { padding: 16px 0; border-bottom: 1px solid var(--fb-border); overflow-wrap: anywhere; }
.fp-feedback-link { margin-top: 8px; font-size: 13px; }
</style>
