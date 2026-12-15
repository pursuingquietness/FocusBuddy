<script setup>
import { ref, watch } from 'vue'
import WorkspaceIcon from './WorkspaceIcon.vue'
import DeadlineInput from './DeadlineInput.vue'
import { afterDeadline } from '../../constants/taskDeadlines.js'

const props = defineProps({ deadline: String, label: String, compact: Boolean, taskDeadline: String, disabled: Boolean })
const emit = defineEmits(['save'])
const editing = ref(false)
const draft = ref(null)

function open() {
  draft.value = props.deadline ?? null
  editing.value = true
}
watch(() => props.deadline, () => { editing.value = false })
</script>

<template>
  <button v-if="!editing" class="fb-button" :class="{ 'fb-button-secondary': !compact }" type="button"
    :aria-label="label" :disabled="disabled" @click="open">
    <WorkspaceIcon v-if="compact" name="calendar" />{{ compact ? '截止时间' : label }}
  </button>
  <form v-else class="fb-deadline-edit" @submit.prevent="emit('save', draft)">
    <fieldset :disabled="disabled">
      <DeadlineInput v-model="draft" :label="label" :disabled="disabled" />
      <p v-if="afterDeadline(draft, taskDeadline)" class="fp-caption">此步骤晚于任务截止时间，仍可保存。</p>
      <div class="fp-actions">
        <button class="fb-button fb-button-primary" type="submit" :disabled="draft === (deadline ?? null)">保存</button>
        <button class="fb-button" type="button" :disabled="draft === null" @click="draft = null">清除时间</button>
        <button class="fb-button" type="button" @click="editing = false">返回</button>
      </div>
    </fieldset>
  </form>
</template>

<style scoped>
.fb-deadline-edit { min-width: 0; max-width: 100%; flex-basis: 100%; }
.fb-deadline-edit fieldset { margin: 0; border: 0; padding: 0; min-width: 0; }
</style>
