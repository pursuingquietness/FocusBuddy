<script setup>
import { computed } from 'vue'
const props = defineProps({ steps: Array, completed: Number, total: Number, compact: Boolean })
const progress = computed(() => {
  if (props.steps?.length) {
    return { completed: props.steps.filter(step => step.status === 'COMPLETED').length, total: props.steps.length }
  }
  const { completed, total } = props
  return Number.isInteger(completed) && Number.isInteger(total) && total > 0 && completed >= 0 && completed <= total
    ? { completed, total } : null
})
</script>

<template>
  <span v-if="progress && compact" class="compact-progress">已完成 {{ progress.completed }}/{{ progress.total }} 步</span>
  <div v-else-if="progress" class="step-progress">
    <span>步骤进度</span>
    <strong>已完成 {{ progress.completed }} / {{ progress.total }} 步</strong>
    <progress aria-label="已完成的步骤" :value="progress.completed" :max="progress.total" />
  </div>
</template>

<style scoped>
.compact-progress { font-variant-numeric: tabular-nums; }
.step-progress { display: flex; justify-content: space-between; gap: 10px; flex-wrap: wrap; font-size: 14px; color: var(--fb-text-muted); }
.step-progress strong { font-weight: 500; color: var(--fb-text); font-variant-numeric: tabular-nums; }
progress { flex-basis: 100%; width: 100%; height: 7px; border: 0; border-radius: 8px; overflow: hidden; background: var(--fb-sidebar-bg); accent-color: #478878; }
progress::-webkit-progress-bar { background: var(--fb-sidebar-bg); }
progress::-webkit-progress-value { background: #478878; border-radius: 8px; }
progress::-moz-progress-bar { background: #478878; }
</style>
