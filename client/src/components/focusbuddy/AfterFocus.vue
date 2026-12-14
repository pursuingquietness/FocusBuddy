<script setup>
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { queueWorkspaceMessage } from '../../composables/taskWorkspace.js'
import { isActionableTask, isBusinessId } from '../../constants/focusbuddy.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'

const props = defineProps({ focus: Object, session: Object, locked: Boolean })
const emit = defineEmits(['prepare'])
const router = useRouter()
const { state } = props.focus
const tasks = useTaskWorkspace({ taskId: () => String(props.session.taskId) })
const task = computed(() => tasks.state.user?.id === state.user?.id ? tasks.state.savedTask : null)
const available = computed(() => task.value?.steps.filter(step => step.status === 'TODO') || [])
const selected = ref(props.session.stepId ?? null)
const step = computed(() => available.value.find(item => item.id === selected.value))
const confirming = ref(false)
const warning = ref('')
const feedbackId = computed(() => {
  const row = state.feedback
  return row?.reportedStarted === false && row.sessionId === props.session.id && row.taskId === props.session.taskId
    && Number.isSafeInteger(row.id) && isBusinessId(String(row.id)) ? String(row.id) : null
})
const target = computed(() => ({ taskId: String(props.session.taskId),
  stepId: props.session.stepId == null ? undefined : String(props.session.stepId) }))
async function complete() {
  if (!step.value || props.locked) return
  confirming.value = false
  await tasks.completeStep(step.value.id)
  if (!tasks.state.error) await props.focus.refresh()
}
function refine() {
  try {
    const detail = task.value.steps.find(item => item.id === props.session.stepId)?.description
    queueWorkspaceMessage(window.sessionStorage, state.user, ['请帮我把这件事拆得更小，让第一步更容易开始。', task.value.title, detail].filter(Boolean).join('\n'), false)
    router.push({ name: 'focusbuddy-assistant' })
  } catch { warning.value = '无法暂存描述，请检查浏览器存储后重试。' }
}
</script>

<template>
  <p v-if="tasks.state.error || warning" class="fp-inline-feedback is-error" role="alert">{{ tasks.state.error || warning }}</p>
  <div v-if="isActionableTask(task)" class="fp-separated">
    <div v-if="feedbackId" class="fp-actions">
      <RouterLink v-if="!session.stepId || step" class="fb-button fb-button-secondary" @click="emit('prepare')" :to="{ path: '/focusbuddy/focus', query: { ...target, minutes: '2' } }">再试 2 分钟</RouterLink>
      <button class="fb-button" :disabled="locked" @click="refine">请 AI 细拆（先预填）</button>
      <RouterLink class="fb-button" :to="{ name: 'focusbuddy-schedule', query: { feedbackEventId: feedbackId } }">按这次反馈补排</RouterLink>
    </div>
    <p class="fp-caption">计时与反馈不会自动完成步骤。</p>
    <label v-if="!session.stepId && available.length">选择实际完成的步骤
      <select v-model="selected" :disabled="confirming || locked">
        <option :value="null">请选择</option>
        <option v-for="item in available" :key="item.id" :value="item.id">{{ item.description }}</option>
      </select>
    </label>
    <div v-if="step" class="fp-actions">
      <button v-if="!confirming" class="fb-button fb-button-secondary" :disabled="locked || !!tasks.state.busy" @click="confirming = true">标记此步骤完成</button>
      <div v-else class="fp-confirm" role="group" aria-label="确认完成步骤">
        <p>确认完成「{{ step.description }}」？完成后暂不能撤回。</p>
        <div class="fp-actions">
          <button class="fb-button fb-button-secondary" @click="confirming = false">取消</button>
          <button class="fb-button fb-button-primary" :disabled="locked" @click="complete">确认完成步骤</button>
        </div>
      </div>
    </div>
    <p v-if="tasks.state.notice" class="fp-caption" role="status">{{ tasks.state.notice }}</p>
    <div v-if="available.length" class="fp-actions">
      <RouterLink class="fb-button fb-button-secondary" @click="emit('prepare')" :to="{ path: '/focusbuddy/focus', query: { taskId: target.taskId, stepId: String(available[0].id) } }">准备下一个待办步骤</RouterLink>
    </div>
  </div>
</template>
<style scoped>
select { max-width: 100%; }
p { overflow-wrap: anywhere; }
</style>
