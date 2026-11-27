<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { statusLabels, formatTaskDate } from '../../constants/focusbuddy.js'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import DeadlineInput from '../../components/focusbuddy/DeadlineInput.vue'
import { afterDeadline } from '../../constants/taskDeadlines.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'

const route = useRoute()
const router = useRouter()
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
const queueStatus = {
  pending: '待确认', saving: '保存中', saved: '已保存', discarded: '已放弃', error: '保存失败'
}
const detailRoute = taskId => ({ name: 'focusbuddy-task', params: { taskId } })

watch([() => state.user, () => state.busy, () => route.query.description], ([user, busy, description]) => {
  if (!user || busy || state.recoveryError || typeof description !== 'string') return
  state.description = description
  workspace.persistAssistantSession()
  const query = { ...route.query }
  delete query.description
  router.replace({ query, hash: route.hash })
}, { immediate: true })

function startNewConversation() {
  if (workspace.resetConversation()) confirmNewConversation.value = false
}

function requestNewConversation() {
  if (pendingItems.value.length) confirmNewConversation.value = true
  else startNewConversation()
}

const conversation = ref(null)
let followTail = true
function trackScroll() {
  const log = conversation.value
  if (log) followTail = log.scrollHeight - log.scrollTop - log.clientHeight < 48
}
watch([
  () => state.messages.length, () => state.chatPreview?.text,
  () => state.chatPreview?.tools.length, () => state.chatPreview?.stage?.stage
], () => {
  if (followTail && conversation.value) conversation.value.scrollTop = conversation.value.scrollHeight
}, { flush: 'post' })

const stageLabels = {
  THINKING: '正在思考…',
  TOOL_CALLING: '正在调用业务工具…',
  OUTPUT_VALIDATING: '正在校验输出…',
  OUTPUT_REPAIRING: '正在重新校验输出格式…',
  FINALIZING: '正在整理最终回复…'
}
const dispositionLabels = {
  PASSED: '正常通过',
  CLEANED_PASSED: '格式清洗后通过',
  REPAIRED_PASSED: '纠偏后通过',
  PARTIALLY_SUCCEEDED: '部分成功',
  REJECTED: '已拒绝'
}

function previewStageLabel(stage) {
  if (!Object.hasOwn(stageLabels, stage.stage)) return ''
  const base = stageLabels[stage.stage]
  return stage.round > 1 ? `第 ${stage.round} 轮 · ${base}` : base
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
  <div class="fp-page">
    <header class="fp-page-heading">
      <div><h1>AI 助手</h1><p>先描述想做的事，再把建议调整成你愿意开始的小步骤。</p></div>
      <div class="fp-header-actions">
        <button class="fb-button fb-button-secondary" type="button" :disabled="locked"
          :aria-expanded="confirmNewConversation" @click="requestNewConversation">新建对话</button>
      </div>
    </header>
    <p class="fp-live-identity">{{ state.user ? `本机开发身份 · ${state.user.displayName}` : '正在核对本机开发身份' }}</p>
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
      <p v-else-if="state.busy" role="status">{{ state.busy === 'chatting' ? '正在生成 AI 回复…' : state.busy === 'generating' ? '正在生成候选步骤…' : state.busy === 'saving' ? '正在确认保存结果…' : '正在读取身份和待确认请求…' }}</p>
    </div>

    <div class="fp-assistant-grid" :aria-busy="!!state.busy">
      <section aria-labelledby="description-heading">
        <div class="fp-panel-heading"><h2 id="description-heading">说说你想开始的事</h2><WorkspaceIcon name="spark" /></div>
        <div v-if="state.messages.length" ref="conversation" class="fp-conversation" @scroll="trackScroll">
          <div aria-label="正式对话记录" role="log" aria-live="polite" aria-relevant="additions">
            <article v-for="(entry, messageIndex) in state.messages" :key="messageIndex" class="fp-message" :class="{ 'fp-message-user': entry.role === 'user' }">
              <div class="fp-message-label"><WorkspaceIcon :name="entry.role === 'user' ? 'tasks' : 'spark'" />{{ entry.role === 'user' ? '你' : entry.evidence?.length ? '服务端回复 · 已核验事实' : 'AI 回复 · 建议' }}<span v-if="entry.status === 'pending'"> · 等待答复</span><span v-if="entry.status === 'failed'"> · 未获得有效答复</span><span v-if="entry.status === 'cancelled'"> · 已取消</span></div>
              <p v-if="!entry.evidence?.length" class="fp-message-text">{{ entry.text }}</p>
              <div v-for="(tool, toolIndex) in entry.tools" :key="tool.requestId ?? toolIndex" class="fp-quiet-note fp-tool-result" :class="{ 'fp-tool-error': tool.kind === 'error' }">
                <h3>{{ tool.name }} · {{ tool.savedTaskId || tool.kind === 'saved' ? '已保存' : tool.kind === 'candidate' ? '待确认动作' : tool.kind === 'error' ? '未完成' : '工具读取结果' }}</h3><p v-if="!tool.savedTaskId">{{ tool.summary }}</p>
                <template v-if="tool.kind === 'saved'"><p>任务 #{{ tool.task.id }} · {{ statusLabels[tool.task.status] }} · {{ tool.task.stepCount }} 个步骤</p><RouterLink :to="{ name: 'focusbuddy-task', params: { taskId: String(tool.task.id) } }">查看已保存任务</RouterLink></template>
                <template v-else-if="tool.task"><p>任务 #{{ tool.task.id }} · {{ statusLabels[tool.task.status] }} · 步骤 {{ tool.task.completedStepCount }} / {{ tool.task.stepCount }}</p><p v-if="tool.session">关联专注 #{{ tool.session.id }} · {{ ({ RUNNING: '运行中', PAUSED: '已暂停', ENDED: '已结束', CANCELLED: '已取消' })[tool.session.status] }} · 读取时剩余 {{ tool.session.remainingSeconds }} 秒</p><p v-else>此任务没有当前活跃专注。</p><RouterLink :to="{ name: 'focusbuddy-task', params: { taskId: String(tool.task.id) } }">查看真实任务详情</RouterLink></template>
                <p v-for="(preference, index) in tool.preferences" :key="index">回复风格：{{ preference.value }}</p>
                <template v-if="tool.candidate">
                  <p><strong>{{ tool.candidate.title }}</strong></p><p v-if="tool.candidate.category">类别：{{ tool.candidate.category }}</p>
                  <p v-if="tool.paths?.length > 1">已生成 {{ tool.paths.length }} 条完成路径</p>
                  <ol class="fp-candidate-steps"><li v-for="(step, index) in tool.candidate.steps" :key="index">{{ step }}</li></ol>
                  <template v-if="tool.savedTaskId">
                    <p>已保存 · 任务 #{{ tool.savedTaskId }}</p>
                    <RouterLink :to="detailRoute(tool.savedTaskId)">查看任务详情</RouterLink>
                  </template>
                  <button v-else class="fb-button fb-button-secondary" type="button" :disabled="locked || !state.online"
                    :aria-pressed="state.activeQueueId === tool.requestId" @click="workspace.useChatCandidate(tool.requestId)">
                    {{ state.activeQueueId === tool.requestId ? '当前右侧编辑中' : '在右侧查看并编辑' }}
                  </button>
                </template>
              </div>
              <p v-if="entry.summaryFailure" class="fp-caption">总结未完成 · {{ entry.summaryFailure }}</p>
              <section v-if="entry.evidence?.length" class="fp-quiet-note" aria-label="服务端已验证的历史引用"><h3>已核验的历史记录</h3><div v-for="record in entry.evidence" :key="record.eventId" class="fp-evidence-record"><p>事件 #{{ record.eventId }} · {{ formatTaskDate(record.eventTime) }}</p><RouterLink :to="{ name: 'focusbuddy-history', query: { taskId: String(record.taskId), eventId: record.eventId } }">读取此事件的真实详情</RouterLink><p>{{ record.title }} · 当前{{ statusLabels[record.status] }} · 用户自述{{ record.reportedStarted ? '已启动' : '未启动' }}</p></div></section>
              <p v-else-if="entry.role === 'assistant'" class="fp-caption">一般建议，本条回复没有已验证的历史引用。</p>
              <details v-if="entry.role === 'assistant' && entry.trace" class="fp-trace-summary">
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
            <div class="fp-message-label"><WorkspaceIcon name="spark" />生成中，尚未核验</div>
            <p v-if="state.chatPreview.stage" class="fp-caption fp-stage-label">{{ previewStageLabel(state.chatPreview.stage) }}</p>
            <p v-if="state.chatPreview.text" class="fp-message-text">{{ state.chatPreview.text }}</p>
            <ul v-if="state.chatPreview.tools.length" class="fp-caption">
              <li v-for="(tool, index) in state.chatPreview.tools" :key="index">{{ tool.name }} · {{ tool.phase === 'running' ? '执行中' : '已返回' }}</li>
            </ul>
          </article>
        </div>
        <form class="fp-chat-form" @submit.prevent="workspace.sendChat()">
          <label for="task-description">消息或任务描述</label>
          <textarea id="task-description" v-model="state.description" maxlength="2000" rows="6" :disabled="locked" placeholder="例如：明天要分享一篇论文，但我还不知道从哪里开始。" aria-describedby="description-help assistant-error" />
          <p id="description-help" class="fp-live-help">最多 2000 字。聊天和工具候选不会自动保存任务或启动计时。</p>
          <div class="fp-actions fp-separated">
            <button class="fb-button fb-button-primary" :disabled="locked || !state.online || !state.description.trim() || (canRecoverChat && !!state.chatRetry)" type="submit">{{ state.busy === 'chatting' ? '正在生成…' : '发送消息' }}<WorkspaceIcon name="arrow" /></button>
            <button v-if="state.busy === 'chatting'" class="fb-button fb-button-secondary" type="button" @click="workspace.cancelChat()">取消生成</button>
            <button class="fb-button fb-button-secondary" :disabled="locked || !state.online || !state.description.trim()" type="button" @click="workspace.generate({ forceNew: canRegenerateSuggestion })">{{ canRegenerateSuggestion ? '重新生成候选步骤' : '仅生成候选步骤' }}</button>
            <button v-if="state.suggestionRequest && !state.busy" class="fb-button fb-button-secondary" :disabled="locked || !state.online" type="button" @click="workspace.generate({ retry: true })">查询或重试这次生成</button>
            <button v-if="state.chatRetry && !state.busy" class="fb-button fb-button-secondary" :disabled="locked || !state.online" type="button" @click="workspace.sendChat({ retry: true })">{{ canRecoverChat ? '查询或重试这次对话' : '重试上条消息' }}</button>
          </div>
          <p v-if="state.chatRetry && !state.busy" class="fp-live-help">可手动重试上条消息，候选任务仍需确认保存。</p>
        </form>
      </section>

      <div class="fp-assistant-tasks">
        <section class="fp-panel fp-candidate-queue" aria-labelledby="queue-heading">
          <div class="fp-panel-heading fp-queue-heading">
            <div>
              <h2 id="queue-heading">待确认大任务</h2>
              <p class="fp-muted" role="status">已勾选 {{ checkedCount }} / 待确认 {{ pendingItems.length }}</p>
            </div>
            <div class="fp-header-actions">
              <button class="fb-button fb-button-secondary" type="button" :disabled="locked" @click="workspace.addManualQueueItem()">+ 手动新增</button>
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
                <span class="fb-badge" :class="'fp-queue-status-' + item.status">{{ queueStatus[item.status] }}{{ item.savedTaskId ? ' #' + item.savedTaskId : '' }}</span>
                <RouterLink v-if="item.savedTaskId" :to="detailRoute(item.savedTaskId)" :aria-label="'查看任务 #' + item.savedTaskId">查看</RouterLink>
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
              <RouterLink class="fb-button fb-button-secondary" :to="detailRoute(activeItem.savedTaskId)">查看任务 #{{ activeItem.savedTaskId }}</RouterLink>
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
            <p v-if="state.draft.category" class="fp-caption">任务类别：{{ state.draft.category }}</p>
            <fieldset :disabled="locked">
              <label for="task-title">任务名称</label><input id="task-title" v-model="state.draft.title" maxlength="200" aria-describedby="assistant-error" />
              <DeadlineInput class="fp-draft-deadline" v-model="state.draft.deadlineAt" label="任务截止时间（可选）" />
              <div class="fp-panel-heading fp-steps-heading"><span>微步骤 · {{ state.draft.steps.length }} / 5</span><button class="fb-button fp-small-button" :disabled="state.draft.steps.length >= 5" type="button" @click="workspace.addStep()"><WorkspaceIcon name="plus" />添加</button></div>
              <ol class="fp-editable-steps">
                <li v-for="(_, index) in state.draft.steps" :key="index">
                  <label class="fb-sr-only" :for="'task-step-' + index">第 {{ index + 1 }} 步</label>
                  <textarea :id="'task-step-' + index" v-model="state.draft.steps[index]" maxlength="500" rows="2" aria-describedby="assistant-error" />
                  <button class="fb-icon-button" :disabled="state.draft.steps.length <= 2" type="button" :aria-label="'移除第 ' + (index + 1) + ' 步'" @click="workspace.removeStep(index)"><WorkspaceIcon name="close" /></button>
                  <DeadlineInput class="fp-draft-deadline" :model-value="state.draft.stepDeadlines?.[index]"
                    :label="'第 ' + (index + 1) + ' 步截止时间（可选）'"
                    @update:model-value="workspace.setDraftStepDeadline(index, $event)" />
                  <p v-if="afterDeadline(state.draft.stepDeadlines?.[index], state.draft.deadlineAt)" class="fp-caption">
                    此步骤晚于任务截止时间，仍可保存。
                  </p>
                </li>
              </ol>
            </fieldset>
            <div v-if="state.suggestion && !state.pending" class="fp-advice"><span>建议先尝试</span><strong>{{ Math.ceil(state.suggestion.suggestedTimeboxSeconds / 60) }} 分钟</strong><p>{{ state.suggestion.reason }}</p></div>
            <p v-if="activeItem.error && activeItem.error !== state.error" class="fp-live-help">{{ activeItem.error }}</p>
            <p v-if="state.pending" class="fp-live-help">请先确认上次保存的结果。重试会使用原内容和请求键，避免重复创建任务。</p>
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
.fp-draft-deadline { margin-top: 8px; }
.fp-conversation { max-height: 640px; overflow-y: auto; }
.fp-message-text { white-space: pre-wrap; }
.fp-tool-result, .fp-evidence-record { margin-top: 16px; overflow-wrap: anywhere; }
.fp-tool-error { border-left: 2px solid var(--fb-text-muted); padding-left: 16px; }
.fp-candidate-steps { padding-left: 20px; margin: 12px 0; }
.fp-stage-label { margin: 0 0 8px; }
.fp-trace-summary { width: fit-content; max-width: 100%; margin-top: 12px; padding: 4px 10px; border: 1px solid var(--fb-border); border-radius: var(--fb-radius-control); }
.fp-trace-summary summary { margin-top: 0; cursor: pointer; }
.fp-trace-details { margin: 4px 0 0; }
</style>
