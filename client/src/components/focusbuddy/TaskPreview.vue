<script setup>
import { computed, ref, watch } from 'vue'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { statusLabels, isActionableTask } from '../../constants/focusbuddy.js'
import TaskProgress from './TaskProgress.vue'
import DeadlineLabel from './DeadlineLabel.vue'
import WorkspaceIcon from './WorkspaceIcon.vue'

const props = defineProps({ task: { type: Object, required: true }, owner: Number, online: Boolean })
defineEmits(['close'])
const detail = ref(null)
const error = ref('')
const retry = ref(0)
const next = computed(() => detail.value?.steps.filter(step => step.status === 'TODO')
  .sort((a, b) => a.stepOrder - b.stepOrder)[0])

watch([() => props.task, () => props.owner, () => props.online, retry], async ([task, owner, online], _, cleanup) => {
  detail.value = null
  error.value = ''
  if (!online) return
  const request = new AbortController()
  cleanup(() => request.abort())
  try {
    const { data } = await readCurrentUser(api, options => api.getTask(String(task.id), options), owner, { signal: request.signal })
    if (request.signal.aborted) return
    if (data?.id !== task.id || !Array.isArray(data.steps) || !Object.hasOwn(statusLabels, data.status)) {
      throw new Error('INVALID_RESPONSE')
    }
    detail.value = data
  } catch (failure) {
    if (request.signal.aborted) return
    if (failure.code === 'IDENTITY_CHANGED' || failure.code === 'FORBIDDEN' || failure.response?.status === 403) {
      error.value = '账号或访问权限已变化，请刷新页面。'
    } else if (failure.response?.status === 404) {
      error.value = '任务不可用，请刷新任务列表。'
    } else error.value = '暂时无法读取任务，请稍后重试。'
  }
}, { immediate: true })
</script>

<template>
  <aside class="fp-panel task-preview" aria-label="任务预览" @keydown.esc="$emit('close')">
    <div class="fp-panel-heading">
      <span class="preview-label">任务预览</span>
      <button type="button" class="fb-icon-button" aria-label="关闭预览" @click="$emit('close')"><WorkspaceIcon name="close" /></button>
    </div>
    <div aria-live="polite">
      <p v-if="!online" role="status">网络已断开，恢复连接后将重新读取。</p>
      <div v-else-if="error" role="alert">
        <p>{{ error }}</p>
        <button class="fb-button fb-button-secondary" @click="retry++">重试</button>
      </div>
      <p v-else-if="!detail" role="status">正在读取任务…</p>
      <template v-else>
        <h2>{{ detail.title }}</h2>
        <div class="preview-meta">
          <span class="fb-badge">{{ statusLabels[detail.status] }}</span>
          <DeadlineLabel :deadline="detail.deadlineAt" :actionable="isActionableTask(detail)" />
        </div>
        <TaskProgress :steps="detail.steps" />
        <template v-if="isActionableTask(detail)">
          <div v-if="next" class="next-step">
            <h3>下一步</h3>
            <p>{{ next.description }}</p>
            <DeadlineLabel v-if="next.deadlineAt" :deadline="next.deadlineAt" actionable />
          </div>
          <p v-else class="fp-caption">没有待办步骤。整项任务仍需在详情页单独确认完成。</p>
          <RouterLink class="fb-button fb-button-primary" :to="{ path: '/focusbuddy/focus',
            query: { taskId: String(task.id), stepId: next ? String(next.id) : undefined } }">
            <WorkspaceIcon name="timer" />{{ next ? '专注这一步' : '专注整个任务' }}
          </RouterLink>
          <RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-task', params: { taskId: String(task.id) },
            query: { mode: 'direct', ...(next ? { stepId: String(next.id) } : {}) } }">直接做（不计时）</RouterLink>
        </template>
        <p v-else class="fp-caption">任务{{ statusLabels[detail.status] }}，可查看步骤与反馈记录。</p>
      </template>
    </div>
    <RouterLink class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-task', params: { taskId: String(task.id) } }">
      查看任务详情 <WorkspaceIcon name="arrow" />
    </RouterLink>
  </aside>
</template>

<style scoped>
.task-preview { position: sticky; top: 12px; max-height: calc(100dvh - 130px); overflow: auto; overflow-wrap: anywhere; }
.preview-label, .preview-meta { font-size: 13px; color: var(--fb-text-muted); }
.task-preview h2 { margin: 14px 0; font-size: 22px; }
.preview-meta { display: flex; gap: 10px; flex-wrap: wrap; align-items: center; margin-bottom: 26px; }
.next-step { border-top: 1px solid var(--fb-border); padding-top: 22px; margin-top: 24px; color: var(--fb-text-muted); font-size: 13px; }
.next-step h3 { color: var(--fb-primary); }
.next-step p { margin: 8px 0; color: var(--fb-text); font-size: 17px; }
.task-preview .fb-button { width: 100%; margin-top: 14px; }
.task-preview .fb-button-primary { margin-top: 24px; }
@media (prefers-reduced-motion: no-preference) { .task-preview { animation: fb-enter 180ms ease-out; } }
</style>
