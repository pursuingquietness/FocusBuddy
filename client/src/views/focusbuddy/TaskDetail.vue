<script setup>
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import ManualTask from '../../components/focusbuddy/ManualTask.vue'
import { useRoute, useRouter } from 'vue-router'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { statusLabels, formatTaskDate, formatHistoryTime, feedbackView, historyError } from '../../constants/focusbuddy.js'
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
watch(() => route.params.taskId, () => { copying.value = false; stepConfirmation.value = null })
const workspace = useTaskWorkspace({ taskId: () => route.params.taskId, deadlineScope: 'step' })
const state = workspace.state
const confirming = ref('')
const feedback = ref([]), feedbackError = ref(''), feedbackBusy = ref(false), feedbackLoaded = ref(false)
let feedbackRequest, disposed = false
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
    const { data } = await readCurrentUser(api, options => api.listFeedback(String(id), options), String(owner), { signal: request.signal })
    if (!current()) return
    feedback.value = feedbackView(data, String(id)); feedbackLoaded.value = true
  } catch (error) {
    if (current()) {
      feedbackError.value = historyError(error, 'feedback')
      if (error.code === 'IDENTITY_CHANGED' || error.code === 'FORBIDDEN' || error.response?.status === 403) { state.savedTask = null; state.user = null; state.error = feedbackError.value }
    }
  } finally { if (feedbackRequest === request) feedbackBusy.value = false }
}
watch(() => state.savedTask?.id, loadFeedback)
onBeforeUnmount(() => { disposed = true; feedbackRequest?.abort() })
const terminal = computed(() => ['COMPLETED', 'CANCELLED'].includes(state.savedTask?.status))
const locked = computed(() => !!state.busy || !state.online)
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
      <RouterLink v-if="state.savedTask && !terminal" class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-schedule', query: { taskId: String(state.savedTask.id) } }">安排日程与估时</RouterLink>
      <RouterLink v-else class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-assistant' }">创建另一个任务</RouterLink>
    </PageHeading>
    <p v-if="!state.online" class="fp-caption" role="status">网络已断开，恢复后请手动重试。</p>
    <div v-if="state.error" class="fp-inline-feedback" role="alert"><span>{{ state.error }}</span><button class="fb-button fb-button-secondary" :disabled="locked" @click="confirming = ''; workspace.open(route.params.taskId)">重新读取</button></div>
    <p v-if="state.notice" class="fp-caption" role="status">{{ state.notice }}</p>
    <p v-if="state.busy" class="fp-caption" role="status">{{ state.busy === 'updating' ? '正在更新任务…' : '正在读取任务…' }}</p>
    <section v-if="state.savedTask" class="fp-panel" aria-labelledby="saved-task-title" :aria-busy="!!state.busy">
      <div class="fp-panel-heading">
        <RouterLink v-if="!terminal" class="fb-link" :to="{ name: 'focusbuddy-assistant' }">创建另一个任务</RouterLink>
        <div class="fp-header-actions">
          <span class="fb-badge" :class="state.savedTask.status === 'IN_PROGRESS' ? 'fb-badge-success' : state.savedTask.status === 'CANCELLED' ? 'fb-badge-danger' : ''">{{ statusLabels[state.savedTask.status] || state.savedTask.status }}</span>
          <button class="fb-button fb-button-secondary" :disabled="locked" @click="copying = true">复制为新草稿</button>
        </div>
      </div>
      <ManualTask v-if="copying" :owner="state.user.id" :source="state.savedTask" @close="copying = false"
        @saved="router.push({ name: 'focusbuddy-task', params: { taskId: $event } })" />
      <h2 id="saved-task-title" class="fp-detail-title">{{ state.savedTask.title }}</h2>
      <p class="fp-muted">创建于 {{ formatTaskDate(state.savedTask.createdAt) }}</p>
      <div class="fp-panel-heading fp-deadline-bar">
        <DeadlineLabel :deadline="state.savedTask.deadlineAt" :actionable="!terminal" />
        <DeadlineEditor v-if="!terminal" :deadline="state.savedTask.deadlineAt" label="编辑任务截止时间"
          :disabled="locked" @save="workspace.updateDeadline(null, $event)" />
      </div>
      <div class="fp-separated fp-actions">
        <DeadlineOrder label="微步骤排序方式" :model-value="state.orderMode === 'deadline' ? state.deadlineOrder : state.orderMode"
          :disabled="locked" @change="workspace.setSort" />
        <button v-if="!terminal" type="button" class="fb-button fb-button-secondary" :disabled="locked || !canShuffleSteps"
          @click="workspace.reorder({ action: 'SHUFFLE' })">随机重排可互换步骤</button>
      </div>
      <details v-if="!terminal && state.stepOrdering" class="fp-order-rules">
        <summary>设置可互换步骤</summary>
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
      <ol id="steps" class="fp-step-list">
        <li v-for="(step, index) in sortedSteps" :key="step.id">
          <button class="fp-step-check" :disabled="locked || terminal || step.status === 'COMPLETED'"
            :aria-label="(step.status === 'COMPLETED' ? '已完成：' : '完成步骤：') + step.description" @click="stepConfirmation = step.id">
            <WorkspaceIcon v-if="step.status === 'COMPLETED'" name="check" /><span v-else>{{ step.stepOrder }}</span>
          </button>
          <div class="fp-step-content">
            <span :class="{ 'fp-completed-text': step.status === 'COMPLETED' }">{{ step.description }}</span>
            <div v-if="!terminal && step.status === 'TODO'" class="fp-actions">
              <RouterLink class="fb-button fb-button-secondary" :to="{ path: '/focusbuddy/focus', query: { taskId: String(state.savedTask.id), stepId: String(step.id) } }">去专注</RouterLink>
              <RouterLink class="fb-link" :to="{ name: 'focusbuddy-assistant', query: { helpTask: String(state.savedTask.id), helpStep: String(step.id) } }">我卡住了</RouterLink>
              <div v-if="stepConfirmation === step.id" class="fp-confirm" role="group" aria-label="确认完成步骤">
                <p>完成后暂不能撤回</p>
                <div class="fp-actions">
                  <button class="fb-button fb-button-secondary" :disabled="locked" @click="stepConfirmation = null">取消</button>
                  <button class="fb-button fb-button-primary" :disabled="locked" @click="stepConfirmation = null; workspace.completeStep(step.id)">确认完成步骤</button>
                </div>
              </div>
            </div>
            <p class="fp-caption"><DeadlineLabel :deadline="step.deadlineAt" :actionable="!terminal && step.status === 'TODO'" /></p>
            <p v-if="afterDeadline(step.deadlineAt, state.savedTask.deadlineAt)" class="fp-caption">此步骤晚于任务截止时间。</p>
            <DeadlineEditor v-if="!terminal" :deadline="step.deadlineAt" :task-deadline="state.savedTask.deadlineAt"
              :label="'编辑第 ' + step.stepOrder + ' 步截止时间'" :disabled="locked" @save="workspace.updateDeadline(step.id, $event)" />
            <OrderMove v-if="!terminal && state.orderMode === 'custom' && step.status === 'TODO'" :label="step.description"
              :up="canExchange(step, sortedSteps[index - 1])" :down="canExchange(step, sortedSteps[index + 1])"
              :disabled="locked || !state.stepOrdering" @move="workspace.reorder({ action: 'MOVE', id: step.id, direction: $event })" />
          </div>
        </li>
      </ol>
      <div v-if="!terminal" class="fp-separated"><h3>任务操作</h3><div class="fp-actions"><RouterLink class="fb-button fb-button-primary" :to="{ path: '/focusbuddy/focus', query: { taskId: String(state.savedTask.id) } }">为此任务安排专注</RouterLink><button class="fb-button fb-button-secondary" :disabled="locked" @click="confirming = 'completeTask'">标记任务完成</button><button class="fb-button" :disabled="locked" @click="confirming = 'cancelTask'">取消任务</button></div><div v-if="confirming" class="fp-confirm" role="group" aria-label="确认任务操作"><p>{{ confirming === 'completeTask' ? '确认完成这项任务？尚未完成的微步骤会保留原状态，专注会话不会自动结束。' : '确认取消这项任务？若有未结束的专注会话，请先处理该会话。' }}</p><div class="fp-actions"><button class="fb-button fb-button-secondary" :disabled="locked" @click="confirming = ''">返回</button><button class="fb-button fb-button-primary" :disabled="locked" @click="confirmAction">{{ confirming === 'completeTask' ? '确认完成任务' : '确认取消任务' }}</button></div></div></div>
      <p v-else class="fp-caption">任务已{{ state.savedTask.status === 'COMPLETED' ? '完成' : '取消' }}，当前为只读状态。</p>
      <section class="fp-separated" aria-labelledby="task-feedback-title" :aria-busy="feedbackBusy"><div class="fp-panel-heading"><h3 id="task-feedback-title">用户自述反馈</h3><button class="fb-button fb-button-secondary" :disabled="feedbackBusy || locked" @click="loadFeedback">刷新反馈</button></div><p v-if="feedbackBusy" role="status">正在读取反馈…</p><p v-if="feedbackError" class="fp-inline-feedback" role="alert">{{ feedbackError }}</p><p v-if="feedbackLoaded && !feedback.length" class="fp-caption">此任务还没有自述反馈。</p><ul class="fp-task-feedback"><li v-for="row in feedback" :key="row.id"><p>用户自述{{ row.reportedStarted ? '已启动' : '未启动' }} · {{ formatHistoryTime(row.createdAt) }}</p><p class="fp-caption">{{ row.sessionId ? '关联了一次专注' : '未关联专注' }}</p><p class="fp-feedback-link"><RouterLink class="fb-link" :to="{ name: 'focusbuddy-history', query: { taskId: String(state.savedTask.id), eventId: row.id } }">查看记录详情</RouterLink></p></li></ul><div class="fp-actions"><RouterLink class="fb-link" :to="{ name: 'focusbuddy-history', query: { taskId: String(state.savedTask.id) } }">查看此任务的历史与统计</RouterLink></div></section>
      <div class="fp-actions fp-separated"><button class="fb-button fb-button-secondary" :disabled="locked" @click="confirming = ''; workspace.open(route.params.taskId)">刷新任务</button><RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-tasks' }">返回任务列表</RouterLink></div>
    </section>
  </div>
</template>

<style scoped>
.fp-deadline-bar { margin-top: 14px; flex-wrap: wrap; font-size: 13px; color: var(--fb-text-muted); }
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
