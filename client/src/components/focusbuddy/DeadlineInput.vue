<script setup>
import { ref, watch } from 'vue'
import { fromLocalDeadline, toLocalDeadline } from '../../constants/taskDeadlines.js'
const props = defineProps({ modelValue: String, label: { type: String, required: true } })
const emit = defineEmits(['update:modelValue'])
const inputElement = ref(null)
watch(() => props.modelValue, () => inputElement.value?.setCustomValidity(''))

function update(event) {
  const input = event.target
  input.setCustomValidity('')
  if (input.validity.badInput) return
  try {
    emit('update:modelValue', fromLocalDeadline(input.value))
  } catch {
    input.setCustomValidity('此时间在当前时区无效，请重新选择日期与时间。')
  }
}
</script>

<template>
  <label class="fb-deadline-input">
    <span>{{ label }}</span>
    <input ref="inputElement" type="datetime-local" :value="toLocalDeadline(modelValue)" @input="update" />
  </label>
</template>

<style scoped>
.fb-deadline-input { display: grid; gap: 4px; min-width: 0; font-size: .875rem; }
.fb-deadline-input input { max-width: 100%; min-width: 0; box-sizing: border-box; font: inherit; }
</style>
