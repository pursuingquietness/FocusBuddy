<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { formatDeadline, isOverdue } from '../../constants/taskDeadlines.js'

const props = defineProps({ deadline: String, actionable: Boolean })
const now = ref(Date.now())
const overdue = computed(() => isOverdue(props.deadline, props.actionable, now.value))
let timer

function refresh() {
  clearTimeout(timer)
  now.value = Date.now()
  const remaining = Date.parse(props.deadline) - now.value
  if (props.actionable && remaining > 0) timer = setTimeout(refresh, Math.min(remaining, 2147483647))
}

watch(() => [props.deadline, props.actionable], refresh, { immediate: true })
onBeforeUnmount(() => clearTimeout(timer))
</script>

<template>
  <span v-if="deadline">
    截止 <time :datetime="deadline">{{ formatDeadline(deadline) }}</time>
    <strong v-if="overdue" class="fb-deadline-overdue">已逾期</strong>
  </span>
  <span v-else>未设截止时间</span>
</template>

<style scoped>
.fb-deadline-overdue {
  display: inline-flex; align-items: center; padding: 1px 6px; border-radius: 5px;
  background: var(--fb-danger-bg); border: 1px solid var(--fb-danger-border); color: var(--fb-danger-text);
  font-size: 12px; font-weight: 500; margin-inline-start: 6px; white-space: nowrap;
}
</style>
