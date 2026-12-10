<script setup>
import DateTimePicker from './DateTimePicker.vue'
import { fromLocalDeadline, toLocalDeadline } from '../../constants/taskDeadlines.js'
defineProps({ modelValue: String, label: { type: String, required: true }, disabled: Boolean, compact: Boolean })
const emit = defineEmits(['update:modelValue'])

function validate(value) {
  try {
    fromLocalDeadline(value)
    return ''
  } catch {
    return '此时间在本地不存在，请选择其他日期或时间。'
  }
}
</script>

<template>
  <DateTimePicker :model-value="toLocalDeadline(modelValue)" :label="label" :disabled="disabled" :compact="compact" :validate="validate"
    @update:model-value="emit('update:modelValue', fromLocalDeadline($event))" />
</template>
