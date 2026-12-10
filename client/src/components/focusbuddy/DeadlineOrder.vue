<script setup>
const props = defineProps({ modelValue: String, label: String, disabled: Boolean })
const emit = defineEmits(['change'])

function change(event) {
  const next = event.target.value
  event.target.value = props.modelValue
  emit('change', next)
}
</script>

<template>
  <label class="fb-deadline-order">
    {{ label }}
    <select :value="modelValue" :disabled="disabled" @change="change">
      <option value="asc">截止时间 · 从近到远</option>
      <option value="desc">截止时间 · 从远到近</option>
      <option value="custom">自定义顺序</option>
      <option value="random">随机结果</option>
    </select>
  </label>
</template>

<style scoped>
.fb-deadline-order { display: inline-flex; gap: 8px; flex-wrap: wrap; align-items: center; font-size: 12px; color: var(--fb-text-muted); }
.fb-deadline-order select { width: auto; min-width: 184px; max-width: 100%; color: var(--fb-text); }
</style>
