<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { statusLabels, formatTaskDate } from '../../constants/focusbuddy.js'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineInput from '../../components/focusbuddy/DeadlineInput.vue'
import { afterDeadline } from '../../constants/taskDeadlines.js'
import { claimWorkspaceAutoSend } from '../../composables/taskWorkspace.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'

const route = useRoute()
const router = useRouter()
const debugMode = computed(() => route.query.debug === '1')
const workspace = useTaskWorkspace({ streamChat: true, assistantSession: true })
const state = workspace.state
const canRecoverChat = import.meta.env?.DEV && import.meta.env.VITE_FOCUSBUDDY_AGENT_JOBS_ENABLED === 'true'
const canRegenerateSuggestion = computed(() => !!state.suggestionRequest || state.suggestionSettled)
const isPending = item => item?.status === 'pending' || item?.status === 'error'
const pendingItems = computed(() => state.candidateQueue.filter(isPending))
const activeItem = computed(() => state.candidateQueue.find(item => item.id === state.activeQueueId))
const activePath = computed(() => activeItem.value?.paths[activeItem.value.selectedPathIndex])
const checkedCount = computed(() => pendingItems.value.filter(item => item.checked).length)
const savedQueueCount = computed(() => state.candidateQueue.filter(item => item.status === 'saved').length)
const locked = computed(() => !state.user || !!state.busy || !!state.pending || state.recoveryError)
const maySave = computed(() => !!state.user && !state.busy && state.online && !state.recoveryError && isPending(activeItem.value))
const maySaveChecked = computed(() => maySave.value && checkedCount.value > 0 && (!state.pending || activeItem.value.checked))
const confirmNewConversation = ref(false)
const panelOpen = ref(false)
const panelToggle = ref(null)
const descriptionInput = ref(null)
const canSend = computed(() => !locked.value && state.online && !!state.description.trim() && !(canRecoverChat && state.chatRetry))
const prompts = [
  '明天要分享一篇论文，但我还不知道从哪里开始',
  '想推进一个拖延很久的项目，帮我想几种轻松开始的做法',
  '帮我规划今天下午的两项重要任务'
]
watch(() => state.candidateQueue.length, (length, previous = 0) => {
  if (length > previous) panelOpen.value = true
}, { immediate: true })
watch(() => state.pending, pending => {
  if (pending) panelOpen.value = true
}, { immediate: true })

function onToggleChatCandidate(requestId, pathIndex) {
  if (workspace.toggleChatCandidate(requestId, pathIndex)) panelOpen.value = true
}

function generateSuggestion(options) {
  panelOpen.value = true
  return workspace.generate(options)
}

function choosePrompt(prompt) {
  state.description = prompt
  descriptionInput.value?.focus()
}

function sendWithShortcut(event) {
  if (event.isComposing || !canSend.value) return
  event.preventDefault()
  void workspace.sendChat()
}

function sizeStep(input) {
  input.style.height = 'auto'
  input.style.height = Math.min(input.scrollHeight + input.offsetHeight - input.clientHeight, 96) + 'px'
}
const vSizeStep = {
  mounted: sizeStep,
  updated(input, { value, oldValue }) { if (value !== oldValue) sizeStep(input) }
}
const queueStatus = {
  pending: '待确认', saving: '保存中', saved: '已保存', discarded: '已放弃', error: '保存失败'
}
const detailRoute = taskId => ({ name: 'focusbuddy-task', params: { taskId } })

// Claim the entry before waiting for identity and session recovery.
const entryDescription = route.query.description
let autoSendEntry = claimWorkspaceAutoSend(globalThis.history?.state)
let consumedDescription
const navigationHistory = router.options.history
const popLocation = ref(navigationHistory.location)
// Back/forward can change the URL before an asynchronous route guard finishes.
onBeforeUnmount(navigationHistory.listen(location => {
  autoSendEntry = false
  popLocation.value = location
}))
watch([() => state.user, () => state.busy, () => route.query.description, () => route.fullPath, popLocation], ([user, busy, description]) => {
  if (typeof description !== 'string') consumedDescription = undefined
  if (!user || busy || state.recoveryError || typeof description !== 'string') return
  if (navigationHistory.location !== route.fullPath) return
  if (consumedDescription === description) return
  consumedDescription = description
  const shouldAutoSend = autoSendEntry && description === entryDescription
  autoSendEntry = false
  const query = { ...route.query }
  delete query.description
  void router.replace({ query, hash: route.hash, state: { autoSend: false, workspaceEntryId: null } })
  void workspace.consumeWorkspaceDescription(description, { autoSend: shouldAutoSend })
}, { immediate: true })

function startNewConversation() {
  if (workspace.resetConversation()) {
    confirmNewConversation.value = false
    panelOpen.value = false
    followTail = true
  }
}

function requestNewConversation() {
  if (pendingItems.value.length) confirmNewConversation.value = true
  else startNewConversation()
}

const conversation = ref(null)
const thinkingBody = ref(null)
let followTail = true
function trackScroll() {
  const log = conversation.value
  if (log) followTail = log.scrollHeight - log.scrollTop - log.clientHeight < 48
}
watch([
  () => state.chatPreview?.text, () => state.chatPreview?.stage?.stage,
  () => state.chatPreview?.thinkingSteps?.length, () => state.chatPreview?.thinkingSteps?.at(-1)?.text?.length
], () => {
  if (followTail && conversation.value) conversation.value.scrollTop = conversation.value.scrollHeight
}, { flush: 'post' })
watch([
  () => state.chatPreview?.thinkingOpen, () => state.chatPreview?.thinkingSteps?.length,
  () => state.chatPreview?.thinkingSteps?.at(-1)?.text?.length
], () => {
  if (state.chatPreview?.thinkingOpen && thinkingBody.value) thinkingBody.value.scrollTop = thinkingBody.value.scrollHeight
}, { flush: 'post' })
watch(() => state.messages.length, () => {
  const log = conversation.value
  if (!followTail || !log) return
  const last = state.messages.at(-1)
  const lastArticle = log.querySelector('[role="log"] > article:last-of-type')
  if (last?.role === 'assistant' && lastArticle && lastArticle.offsetHeight > log.clientHeight - 24) {
    log.scrollTop = Math.max(0, lastArticle.offsetTop - 12)
  } else {
    log.scrollTop = log.scrollHeight
  }
}, { flush: 'post' })

const stageLabels = {
  THINKING: '正在思考…',
  TOOL_CALLING: '正在查看你的任务信息…',
  OUTPUT_VALIDATING: '正在整理回复…',
  OUTPUT_REPAIRING: '正在整理回复…',
  FINALIZING: '正在整理回复…'
}
const dispositionLabels = {
  PASSED: '正常通过',
  CLEANED_PASSED: '格式清洗后通过',
  REPAIRED_PASSED: '纠偏后通过',
  PARTIALLY_SUCCEEDED: '部分成功',
  REJECTED: '已拒绝'
}

function previewStageLabel(stage) {
  if (!stage || !Object.hasOwn(stageLabels, stage.stage)) return ''
  const base = stage.stage === 'TOOL_CALLING' && state.chatPreview?.tools?.some(tool => tool.name === '任务候选')
    ? '正在构思拆分方案…' : stageLabels[stage.stage]
  return debugMode.value && stage.round > 1 ? `第 ${stage.round} 轮 · ${base}` : base
}

function formatDurationMs(ms) {
  return ms >= 1000 ? `${(ms / 1000).toFixed(2)}s` : `${ms}ms`
}

function formatTokenUsage(trace) {
  if (trace.totalTokens == null) return '未上报'
  if (trace.promptTokens != null && trace.completionTokens != null) {
    return `${trace.totalTokens}（输入 ${trace.promptTokens} / 输出 ${trace.completionTokens}）`
  }
  return String(trace.totalTokens)
}
</script>

<template>
  <div class="fp-page fp-assistant-page">
    <header class="fp-page-heading">
      <div><h1>AI 助手</h1><p>先描述想做的事，再把建议调整成你愿意开始的小步骤。</p></div>
      <div class="fp-header-actions">
        <button ref="panelToggle" class="fb-button fb-button-secondary" type="button" :aria-expanded="panelOpen"
          @click="panelOpen = !panelOpen">{{ panelOpen ? '收起任务栏' : `任务草案 (${state.candidateQueue.length})` }}</button>
        <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="workspace.addManualQueueItem()">+ 手动新增</button>
        <button class="fb-button fb-button-secondary" type="button" :disabled="locked"
          :aria-expanded="confirmNewConversation" @click="requestNewConversation">新建对话</button>
      </div>
    </header>
    <div v-if="confirmNewConversation" class="fp-inline-feedback fp-new-conversation" role="group" aria-label="确认新建对话">
      <span>新建对话将清除本页的聊天记录和未保存草稿。</span>
      <div class="fp-header-actions">
        <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="startNewConversation">确认新建</button>
        <button class="fb-button" type="button" @click="confirmNewConversation = false">取消</button>
      </div>
    </div>
    <div class="fp-live-feedback" aria-live="polite">
      <p v-if="!state.online" role="status">网络已断开。恢复连接后请手动重试。</p>
      <div v-if="state.error" id="assistant-error" class="fp-inline-feedback" role="alert">
        <span>{{ state.error }}</span>
        <button v-if="!state.busy && (!state.user || state.recoveryError)" class="fb-button fb-button-secondary" @click="workspace.open()">重新读取</button>
      </div>
      <p v-if="state.notice" role="status">{{ state.notice }}</p>
      <p v-if="state.batchSaveProgress" role="status">正在保存第 {{ state.batchSaveProgress.current }} / {{ state.batchSaveProgress.total }} 项任务…</p>
      <p v-else-if="state.busy" role="status">{{ state.busy === 'chatting' ? '正在生成 AI 回复…' : state.busy === 'generating' ? '正在生成候选步骤…' : state.busy === 'saving' ? '正在确认保存结果…' : '正在加载…' }}</p>
    </div>

    <div class="fp-assistant-grid" :class="{ 'has-panel': panelOpen }" :aria-busy="!!state.busy">
      <section class="fp-chat-pane" aria-label="助手对话">
        <div ref="conversation" class="fp-conversation" @scroll="trackScroll">
          <div v-if="!state.messages.length && !state.chatPreview" class="fp-chat-empty">
            <WorkspaceIcon name="spark" />
            <h2>说说卡住你的那件事，我们先聊聊不同切入方案</h2>
            <div class="fp-prompt-chips">
              <button v-for="prompt in prompts" :key="prompt" type="button" :disabled="locked"
                @click="choosePrompt(prompt)">{{ prompt }}</button>
            </div>
          </div>
          <div aria-label="对话记录" role="log" aria-live="polite" aria-relevant="additions">
            <article v-for="(entry, messageIndex) in state.messages" :key="messageIndex" class="fp-message" :class="{ 'fp-message-user': entry.role === 'user' }">
              <div class="fp-message-label"><WorkspaceIcon :name="entry.role === 'user' ? 'tasks' : 'spark'" />{{ entry.role === 'user' ? '你' : 'AI 助手' }}<span v-if="entry.status === 'pending'"> · 等待答复</span><span v-if="entry.status === 'failed'"> · 未获得有效答复</span><span v-if="entry.status === 'cancelled'"> · 已取消</span></div>
              <details v-if="entry.role === 'assistant' && entry.thinking?.length" class="fp-thinking-details">
                <summary>查看思考过程</summary>
                <div class="fp-thinking-body">
                  <template v-for="(step, stepIndex) in entry.thinking" :key="stepIndex">
                    <div v-if="step.kind === 'thought'" class="fp-thinking-step"><span class="fp-thinking-step-label">{{ step.label }}</span><p class="fp-thinking-text">{{ step.text }}</p></div>
                    <p v-else class="fp-thinking-tool">{{ step.name }} · 已完成</p>
                  </template>
                </div>
              </details>
              <p v-if="!entry.evidence?.length" class="fp-message-text">{{ entry.text }}</p>
              <div v-for="(tool, toolIndex) in entry.tools" :key="tool.requestId ?? toolIndex" class="fp-quiet-note fp-tool-result" :class="{ 'fp-tool-error': tool.kind === 'error' }">
                <h3>{{ tool.savedTaskId || tool.kind === 'saved' ? '任务已保存' : tool.kind === 'candidate' ? '任务建议' : tool.kind === 'error' ? '未能完成此操作' : tool.name }}</h3><p v-if="!tool.savedTaskId">{{ tool.summary }}</p>
                <template v-if="tool.kind === 'saved'"><p>{{ statusLabels[tool.task.status] }} · {{ tool.task.stepCount }} 个步骤</p><RouterLink :to="{ name: 'focusbuddy-task', params: { taskId: String(tool.task.id) } }">查看已保存任务</RouterLink></template>
                <template v-else-if="tool.task"><p>{{ statusLabels[tool.task.status] }} · 步骤 {{ tool.task.completedStepCount }} / {{ tool.task.stepCount }}</p><p v-if="tool.session">专注 · {{ ({ RUNNING: '运行中', PAUSED: '已暂停', ENDED: '已结束', CANCELLED: '已取消' })[tool.session.status] }} · 读取时剩余 {{ tool.session.remainingSeconds }} 秒</p><p v-else>此任务暂无进行中的专注。</p><RouterLink :to="{ name: 'focusbuddy-task', params: { taskId: String(tool.task.id) } }">查看任务详情</RouterLink></template>
                <p v-for="(preference, index) in tool.preferences" :key="index">回复风格：{{ preference.value }}</p>
                <template v-if="tool.candidate">
                  <template v-if="tool.paths?.length > 1">
                    <strong>{{ tool.candidate.title }}</strong>
                    <p>勾选想尝试的路径，即可编辑任务草案。</p>
                    <ul class="fp-chat-paths">
                      <li v-for="(path, pathIndex) in tool.paths" :key="pathIndex" class="fp-chat-path-row">
                        <label class="fp-chat-choice">
                          <input type="checkbox" :checked="!!path.savedTaskId || workspace.isChatCandidateSelected(tool.requestId, pathIndex)"
                            :disabled="locked || !state.online || !!path.savedTaskId || !!state.pending"
                            @change="onToggleChatCandidate(tool.requestId, pathIndex)" />
                          <span class="fp-chat-path-copy">
                            <span class="fb-badge">{{ path.label }}</span>
                            <span class="fp-path-approach">{{ path.approach }}</span>
                            <span class="fp-path-preview">{{ path.steps.join(' → ') }}</span>
                          </span>
                        </label>
                        <div v-if="path.savedTaskId" class="fp-chat-path-actions">
                          <span class="fb-badge fp-queue-status-saved">已保存</span>
                          <RouterLink :to="detailRoute(path.savedTaskId)">查看任务详情</RouterLink>
                        </div>
                      </li>
                    </ul>
                  </template>
                  <div v-else class="fp-chat-single">
                    <label class="fp-chat-choice">
                      <input type="checkbox" :checked="!!tool.savedTaskId || workspace.isChatCandidateSelected(tool.requestId)"
                        :disabled="locked || !state.online || !!tool.savedTaskId || !!state.pending"
                        @change="onToggleChatCandidate(tool.requestId)" />
                      <strong>{{ tool.paths?.[0]?.title || tool.candidate.title }}</strong>
                    </label>
                    <ol class="fp-candidate-steps"><li v-for="(step, index) in tool.paths?.[0]?.steps || tool.candidate.steps" :key="index">{{ step }}</li></ol>
                    <div v-if="tool.savedTaskId" class="fp-chat-path-actions">
                      <span class="fb-badge fp-queue-status-saved">已保存</span>
                      <RouterLink :to="detailRoute(tool.savedTaskId)">查看任务详情</RouterLink>
                    </div>
                  </div>
                  <p v-if="tool.candidate.category">类别：{{ tool.candidate.category }}</p>
                </template>
              </div>
              <p v-if="entry.summaryFailure" class="fp-caption">总结未完成 · {{ entry.summaryFailure }}</p>
              <section v-if="entry.evidence?.length" class="fp-quiet-note" aria-label="相关历史记录"><h3>相关历史记录</h3><div v-for="record in entry.evidence" :key="record.eventId" class="fp-evidence-record"><p>{{ formatTaskDate(record.eventTime) }}</p><RouterLink :to="{ name: 'focusbuddy-history', query: { taskId: String(record.taskId), eventId: record.eventId } }">查看记录详情</RouterLink><p>{{ record.title }} · 当前{{ statusLabels[record.status] }} · 用户自述{{ record.reportedStarted ? '已启动' : '未启动' }}</p></div></section>
              <details v-if="debugMode && entry.role === 'assistant' && entry.trace" class="fp-trace-summary">
                <summary class="fp-caption">
                  执行摘要 · 耗时 {{ formatDurationMs(entry.trace.totalMs) }}
                  <template v-if="entry.trace.firstRoundModelTtftMs != null"> · 首轮 TTFT {{ formatDurationMs(entry.trace.firstRoundModelTtftMs) }}</template>
                  · 处置状态 {{ dispositionLabels[entry.trace.disposition] }}
                </summary>
                <p class="fp-caption fp-trace-details">
                  耗时 {{ formatDurationMs(entry.trace.totalMs) }}
                  <template v-if="entry.trace.firstRoundModelTtftMs != null"> · 首轮模型 TTFT {{ formatDurationMs(entry.trace.firstRoundModelTtftMs) }}</template>
                  · 模型轮次 {{ entry.trace.modelRounds }} · 工具调用 {{ entry.trace.toolCalls }}
                  <template v-if="entry.trace.repairAttempts > 0"> · 纠偏次数 {{ entry.trace.repairAttempts }}</template>
                  <template v-if="entry.trace.formatCleaned"> · 已清洗围栏</template>
                  · Token {{ formatTokenUsage(entry.trace) }} · 处置状态 {{ dispositionLabels[entry.trace.disposition] }}
                </p>
              </details>
            </article>
          </div>
          <article v-if="state.chatPreview" class="fp-message" aria-label="生成预览" aria-live="off">
            <div class="fp-message-label"><WorkspaceIcon name="spark" />AI 助手 · 正在生成</div>
            <div v-if="state.chatPreview.stage || state.chatPreview.thinkingSteps.length" class="fp-thinking-panel">
              <button type="button" class="fp-thinking-toggle" :aria-expanded="state.chatPreview.thinkingOpen" @click="workspace.togglePreviewThinking()">
                <span>{{ state.chatPreview.text ? '已思考 · 查看思考过程' : (previewStageLabel(state.chatPreview.stage) || '正在思考…') }}</span>
                <span>{{ state.chatPreview.thinkingOpen ? '收起' : '展开' }}</span>
              </button>
              <div v-show="state.chatPreview.thinkingOpen && state.chatPreview.thinkingSteps.length" ref="thinkingBody" class="fp-thinking-body">
                <template v-for="(step, idx) in state.chatPreview.thinkingSteps" :key="idx">
                  <div v-if="step.kind === 'thought'" class="fp-thinking-step"><span class="fp-thinking-step-label">{{ step.label }}</span><p class="fp-thinking-text">{{ step.text }}</p></div>
                  <p v-else class="fp-thinking-tool">{{ step.name }} · {{ step.phase === 'running' ? '进行中…' : '已完成' }}</p>
                </template>
              </div>
            </div>
            <p v-if="state.chatPreview.text" class="fp-message-text">{{ state.chatPreview.text }}</p>
          </article>
        </div>
        <form class="fp-chat-form" @submit.prevent="workspace.sendChat()">
          <label for="task-description">消息或任务描述</label>
          <textarea id="task-description" ref="descriptionInput" v-model="state.description" maxlength="2000" rows="2" :disabled="locked"
            placeholder="想先从哪件事聊起？" aria-describedby="description-help assistant-error"
            @keydown.ctrl.enter="sendWithShortcut" @keydown.meta.enter="sendWithShortcut" />
          <p id="description-help" class="fp-live-help">Ctrl / ⌘ + Enter 发送 · 任务草案需确认后保存</p>
          <div class="fp-actions">
            <button class="fb-button fb-button-primary" :disabled="!canSend" type="submit">{{ state.busy === 'chatting' ? '正在生成…' : '发送消息' }}<WorkspaceIcon name="arrow" /></button>
            <button v-if="state.busy === 'chatting'" class="fb-button fb-button-secondary" type="button" @click="workspace.cancelChat()">取消生成</button>
            <button class="fb-button fb-button-secondary" :disabled="locked || !state.online || !state.description.trim()" type="button" @click="generateSuggestion({ forceNew: canRegenerateSuggestion })">{{ canRegenerateSuggestion ? '重新生成候选步骤' : '仅生成候选步骤' }}</button>
            <button v-if="state.suggestionRequest && !state.busy" class="fb-button fb-button-secondary" :disabled="locked || !state.online" type="button" @click="generateSuggestion({ retry: true })">查询或重试这次生成</button>
            <button v-if="state.chatRetry && !state.busy" class="fb-button fb-button-secondary" :disabled="locked || !state.online" type="button" @click="workspace.sendChat({ retry: true })">{{ canRecoverChat ? '查询或重试这次对话' : '重试上条消息' }}</button>
          </div>
          <p v-if="state.chatRetry && !state.busy" class="fp-live-help">可手动重试上条消息，候选任务仍需确认保存。</p>
        </form>
      </section>

      <div v-if="panelOpen" class="fp-assistant-tasks">
        <section class="fp-panel fp-candidate-queue" aria-labelledby="queue-heading">
          <div class="fp-panel-heading fp-queue-heading">
            <div>
              <h2 id="queue-heading">待确认任务</h2>
              <p class="fp-muted" role="status">已勾选 {{ checkedCount }} / 待确认 {{ pendingItems.length }}</p>
            </div>
            <div class="fp-header-actions">
              <button class="fb-button fb-button-secondary" type="button" @click="panelOpen = false; panelToggle?.focus()">收起</button>
              <RouterLink v-if="savedQueueCount" class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-tasks' }">前往我的任务</RouterLink>
            </div>
          </div>
          <ul v-if="state.candidateQueue.length" class="fp-queue-list">
            <li v-for="item in state.candidateQueue" :key="item.id" class="fp-queue-item"
              :class="{ 'is-selected': item.id === state.activeQueueId }">
              <label v-if="isPending(item)" class="fp-queue-check">
                <input type="checkbox" :checked="item.checked" :disabled="locked" @change="workspace.toggleQueueChecked(item.id)" />
                <span class="fb-sr-only">勾选 {{ item.paths[item.selectedPathIndex].draft.title.trim() || '未命名任务' }}</span>
              </label>
              <button class="fp-queue-select" type="button" :disabled="locked" :aria-pressed="item.id === state.activeQueueId"
                aria-controls="focused-task-editor" @click="workspace.selectQueueItem(item.id)">
                <strong>{{ item.paths[item.selectedPathIndex].draft.title.trim() || '未命名任务' }}</strong>
                <span class="fp-queue-meta">
                  <span class="fb-badge">{{ item.paths[item.selectedPathIndex].label || '单一路径' }}</span>
                  <span>{{ item.paths[item.selectedPathIndex].draft.steps.length }} 步</span>
                </span>
              </button>
              <div class="fp-queue-state">
                <span class="fb-badge" :class="'fp-queue-status-' + item.status">{{ queueStatus[item.status] }}</span>
                <RouterLink v-if="item.savedTaskId" :to="detailRoute(item.savedTaskId)" aria-label="查看已保存任务详情">查看</RouterLink>
              </div>
            </li>
          </ul>
          <p v-else class="fp-caption">发送消息生成候选，或手动新增任务。</p>
        </section>

        <section id="focused-task-editor" class="fp-panel fp-draft" aria-labelledby="candidate-heading">
          <div class="fp-panel-heading"><h2 id="candidate-heading">聚焦编辑区</h2><span v-if="state.pending" class="fb-badge">保存结果待确认</span></div>
          <p v-if="!activeItem" class="fp-caption">从队列选择一项任务开始编辑。</p>
          <template v-else-if="activeItem.status === 'saved'">
            <h3 class="fp-detail-title">{{ state.draft.title }}</h3>
            <p v-if="activePath.label" class="fp-caption">{{ activePath.label }} · {{ activePath.approach }}</p>
            <p v-if="state.draft.deadlineAt" class="fp-caption">任务截止时间 {{ formatTaskDate(state.draft.deadlineAt) }}</p>
            <ol class="fp-candidate-steps">
              <li v-for="(step, index) in state.draft.steps" :key="index">
                {{ step }}<small v-if="state.draft.stepDeadlines?.[index]" class="fp-caption"> · {{ formatTaskDate(state.draft.stepDeadlines[index]) }}</small>
              </li>
            </ol>
            <div class="fp-actions">
              <RouterLink class="fb-button fb-button-secondary" :to="detailRoute(activeItem.savedTaskId)">查看任务详情</RouterLink>
              <button v-if="pendingItems.length" class="fb-button fb-button-secondary" type="button" :disabled="locked"
                @click="workspace.selectQueueItem(pendingItems[0].id)">编辑下一个待确认任务</button>
            </div>
          </template>
          <template v-else-if="activeItem.status === 'discarded'">
            <h3 class="fp-detail-title">{{ state.draft.title.trim() || '未命名任务' }}</h3>
            <div class="fp-actions">
              <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="workspace.restoreQueueItem(activeItem.id)">恢复编辑</button>
            </div>
          </template>
          <form v-else @submit.prevent="workspace.confirm()">
            <div v-if="activeItem.paths.length > 1" class="fp-path-switcher" role="radiogroup"
              aria-labelledby="path-switcher-label" aria-describedby="assistant-path-approach">
              <h3 id="path-switcher-label">完成路径</h3>
              <div class="fp-path-options">
                <label v-for="(path, index) in activeItem.paths" :key="index" class="fp-path-option"
                  :class="{ 'is-selected': index === activeItem.selectedPathIndex }">
                  <input type="radio" name="assistant-completion-path" :checked="index === activeItem.selectedPathIndex"
                    :disabled="locked" @change="workspace.selectQueuePath(activeItem.id, index)" />
                  <span>{{ path.label }}</span>
                </label>
              </div>
              <p id="assistant-path-approach" class="fp-path-approach" aria-live="polite">{{ activePath.approach }}</p>
            </div>
            <div v-else-if="activePath.label || activePath.approach" class="fp-path-banner">
              <span v-if="activePath.label" class="fb-badge">{{ activePath.label }}</span>
              <p v-if="activePath.approach" class="fp-path-approach">{{ activePath.approach }}</p>
            </div>
            <p v-if="state.draft.category" class="fp-caption">任务类别：{{ state.draft.category }}</p>
            <fieldset :disabled="locked">
              <label for="task-title">任务名称</label>
              <div class="fp-title-row">
                <input id="task-title" v-model="state.draft.title" maxlength="200" aria-describedby="assistant-error" />
                <DeadlineInput compact v-model="state.draft.deadlineAt" :disabled="locked" label="任务截止时间（可选）" />
              </div>
              <div class="fp-panel-heading fp-steps-heading"><span>微步骤 · {{ state.draft.steps.length }} / 5</span><button class="fb-button fp-small-button" :disabled="state.draft.steps.length >= 5" type="button" @click="workspace.addStep()"><WorkspaceIcon name="plus" />添加</button></div>
              <ol class="fp-editable-steps">
                <li v-for="(step, index) in state.draft.steps" :key="index">
                  <div class="fp-step-row">
                    <label :for="'task-step-' + index"><span class="fb-sr-only">步骤 </span>{{ index + 1 }}</label>
                    <textarea :id="'task-step-' + index" v-model="state.draft.steps[index]" v-size-step="step" maxlength="500"
                      rows="1" aria-describedby="assistant-error" @focus="sizeStep($event.target)" />
                    <div class="fp-step-actions">
                      <DeadlineInput compact :model-value="state.draft.stepDeadlines?.[index]" :disabled="locked"
                        :label="'第 ' + (index + 1) + ' 步截止时间（可选）'"
                        @update:model-value="workspace.setDraftStepDeadline(index, $event)" />
                      <button class="fb-icon-button" :disabled="state.draft.steps.length <= 2" type="button" :aria-label="'移除第 ' + (index + 1) + ' 步'" @click="workspace.removeStep(index)"><WorkspaceIcon name="close" /></button>
                    </div>
                  </div>
                  <p v-if="afterDeadline(state.draft.stepDeadlines?.[index], state.draft.deadlineAt)" class="fp-caption">
                    此步骤晚于任务截止时间，仍可保存。
                  </p>
                </li>
              </ol>
            </fieldset>
            <div v-if="state.suggestion && !state.pending" class="fp-advice"><span>建议先尝试</span><strong>{{ Math.ceil(state.suggestion.suggestedTimeboxSeconds / 60) }} 分钟</strong><p>{{ state.suggestion.reason }}</p></div>
            <p v-if="activeItem.error && activeItem.error !== state.error" class="fp-live-help">{{ activeItem.error }}</p>
            <p v-if="state.pending" class="fp-live-help">上次保存结果待确认，可以用原内容重试。</p>
            <div class="fp-save-actions">
              <button class="fb-button fb-button-primary" :disabled="!maySave" type="submit">保存当前任务</button>
              <button class="fb-button fb-button-secondary" :disabled="!maySaveChecked" type="button"
                @click="workspace.confirmSelected()">确认保存已勾选任务 ({{ checkedCount }})</button>
              <button class="fb-button fp-discard-task" :disabled="locked" type="button"
                @click="workspace.discardQueueItem(activeItem.id)">放弃此任务</button>
            </div>
          </form>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.fp-message-text { white-space: pre-wrap; }
.fp-tool-result, .fp-evidence-record { margin-top: 16px; overflow-wrap: anywhere; }
.fp-tool-result { padding: 14px 16px; border: 1px solid var(--fb-border); border-radius: var(--fb-radius-card); background: var(--fb-sidebar-bg); }
.fp-tool-error { border-left: 2px solid var(--fb-text-muted); padding-left: 16px; }
.fp-candidate-steps { padding-left: 20px; margin: 12px 0; }
.fp-stage-label { margin: 0 0 8px; }
.fp-trace-summary { width: fit-content; max-width: 100%; margin-top: 12px; padding: 4px 10px; border: 1px solid var(--fb-border); border-radius: var(--fb-radius-control); }
.fp-trace-summary summary { margin-top: 0; cursor: pointer; }
.fp-trace-details { margin: 4px 0 0; }
</style>
