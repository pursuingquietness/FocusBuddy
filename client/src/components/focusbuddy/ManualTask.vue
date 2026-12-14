<script setup>
import { computed, inject, onMounted, ref, watch } from 'vue'
import { DRAFT_SHELF } from '../../composables/draftShelf.js'
import { useTaskWorkspace } from '../../composables/useTaskWorkspace.js'
import { copyTaskDraft } from '../../composables/taskWorkspace.js'
import DeadlineInput from './DeadlineInput.vue'

const props = defineProps({ description: String, source: Object, owner: { required: true } })
const emit = defineEmits(['close', 'saved'])
const dialog = ref(null)
const shelf = inject(DRAFT_SHELF)
const failure = ref('')
const workspace = useTaskWorkspace({ manual: true, onSaved: id => emit('saved', id) })
const { state } = workspace
const assistantRequest = computed(() => state.pending?.candidate || state.pending?.queueId)
const tooLong = computed(() => [...state.draft.title.trim()].length > 200)
onMounted(() => dialog.value.showModal())
watch(() => state.user, user => {
  if (!user) return
  if (user.id !== props.owner) {
    failure.value = '账号已变化，请刷新页面后再操作。'
    return
  }
  if (state.pending || state.recoveryError) return
  try {
    if (props.source) state.draft = copyTaskDraft(props.source)
    else state.draft.title = props.description || ''
  } catch {
    failure.value = '无法完整复制，请核对标题、分类、截止时间和 2–5 个步骤。原任务已保留。'
  }
})
function save() {
  if (!state.pending && !state.draft.category?.trim()) delete state.draft.category
  workspace.confirm()
}
</script>

<template>
  <dialog ref="dialog" class="fb-dialog" aria-labelledby="manual-title" @cancel.prevent="!state.busy && emit('close')">
    <form @submit.prevent="save">
      <div class="fp-panel-heading">
        <h2 id="manual-title">{{ state.pending ? '核对上次保存' : source ? '复制为新草稿' : '手动创建任务' }}</h2>
        <button type="button" class="fb-button" :disabled="!!state.busy" @click="emit('close')">关闭</button>
      </div>
      <p v-if="state.notice && !assistantRequest" role="status">{{ state.notice }}</p>
      <p v-if="state.busy" role="status">{{ state.busy === 'saving' ? '正在保存…' : '正在核对账号…' }}</p>
      <p v-if="failure || state.error" class="fp-inline-feedback is-error" role="alert">{{ failure || state.error }}</p>
      <p v-if="shelf.state.error" class="fp-inline-feedback is-error" role="alert">{{ shelf.state.error }}</p>
      <p v-else-if="shelf.state.enabled && !state.pending" class="fp-caption">本机草稿恢复已开启，关闭后可在 AI 助手中预览草稿。</p>
      <template v-if="state.user && !failure && !state.recoveryError">
        <RouterLink v-if="assistantRequest" class="fb-button fb-button-primary" :to="{ name: 'focusbuddy-assistant' }">回助手核对原请求</RouterLink>
        <template v-else-if="!state.savedTask">
          <p class="fp-caption" v-if="!state.pending">{{ source ? '保存将新建任务，原任务不变。请检查是否有已过期的截止时间。' : '填写标题和 2–5 个步骤，无需调用 AI。' }}</p>
          <fieldset :disabled="!!state.busy || !!state.pending">
            <label>任务标题<textarea v-model="state.draft.title" required rows="2" autofocus /></label>
            <p v-if="tooLong" role="alert">标题超过 200 字，请编辑后保存。原文已保留。</p>
            <div v-for="(_, i) in state.draft.steps" :key="i" class="step">
              <label>步骤 {{ i + 1 }}<textarea v-model="state.draft.steps[i]" required rows="2" maxlength="500" /></label>
              <button v-if="state.draft.steps.length > 2" type="button" class="fb-button" :aria-label="'移除步骤 ' + (i + 1)" @click="workspace.removeStep(i)">移除</button>
            </div>
            <button v-if="state.draft.steps.length < 5" type="button" class="fb-button fb-button-secondary" @click="workspace.addStep()">＋ 添加步骤</button>
            <details :open="!!source || !!state.pending">
              <summary>分类与截止时间（选填）</summary>
              <label>分类<input v-model="state.draft.category" maxlength="64" /></label>
              <DeadlineInput v-model="state.draft.deadlineAt" label="任务截止时间" />
              <DeadlineInput v-for="(_, i) in state.draft.steps" :key="i" :label="'步骤 ' + (i + 1) + ' 截止时间'"
                :model-value="state.draft.stepDeadlines?.[i]" @update:model-value="workspace.setDraftStepDeadline(i, $event)" />
            </details>
          </fieldset>
          <p v-if="!state.online">网络已断开，请恢复后重试。</p>
          <button class="fb-button fb-button-primary fp-full" :disabled="!!state.busy || !state.online || tooLong">{{ state.pending ? '按原请求重试保存' : '确认保存新任务' }}</button>
        </template>
        <RouterLink v-else class="fb-button" :to="{ name: 'focusbuddy-task', params: { taskId: String(state.savedTask.id) } }">查看已保存任务</RouterLink>
      </template>
    </form>
  </dialog>
</template>

<style scoped>
.fb-dialog { width: min(520px, 94vw); }
form, fieldset, label { display: grid; gap: 12px; min-width: 0; }
fieldset { border: 0; padding: 0; margin: 0; }
label, summary { font-size: 13px; font-weight: 500; gap: 6px; }
details > * + * { margin-top: 10px; }
summary { cursor: pointer; margin-bottom: 10px; }
.step { display: flex; align-items: flex-end; gap: 8px; }
.step label { flex: 1; }
textarea, input { box-sizing: border-box; width: 100%; padding: 9px 12px; border-radius: var(--fb-editor-radius); background: var(--fb-editor-bg); border: 1px solid var(--fb-editor-border); resize: vertical; }
[role=alert] { color: var(--fb-danger-text); }
</style>
