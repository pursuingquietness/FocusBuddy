<script setup>
import { computed } from 'vue'
const props = defineProps({ steps: { type: Array, required: true } })
const completed = computed(() => props.steps.filter(step => step.status === 'COMPLETED').length)
</script>

<template>
  <div v-if="steps.length" class="step-progress">
    <span>步骤进度</span>
    <strong>已完成 {{ completed }} / {{ steps.length }} 步</strong>
    <progress aria-label="已完成的步骤" :value="completed" :max="steps.length" />
  </div>
</template>

<style scoped>
.step-progress { display: flex; justify-content: space-between; gap: 10px; flex-wrap: wrap; font-size: 14px; color: var(--fb-text-muted); }
.step-progress strong { font-weight: 500; color: var(--fb-text); font-variant-numeric: tabular-nums; }
progress { flex-basis: 100%; width: 100%; height: 7px; border: 0; border-radius: 8px; overflow: hidden; background: var(--fb-sidebar-bg); accent-color: #478878; }
progress::-webkit-progress-bar { background: var(--fb-sidebar-bg); }
progress::-webkit-progress-value { background: #478878; border-radius: 8px; }
progress::-moz-progress-bar { background: #478878; }
</style>
