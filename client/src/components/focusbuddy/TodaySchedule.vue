<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { scheduleLocalTime } from '../../constants/scheduleTime.js'
import { formatMinutes } from '../../constants/todayPlan.js'

const props = defineProps({ owner: Number, now: { type: Number, required: true } })
const emit = defineEmits(['loaded'])
onMounted(read)
const result = ref(null), busy = ref(false), failed = ref(false)
const confirmed = computed(() => result.value?.todayPlan?.confirmed ?? null)
const upcomingSteps = computed(() => confirmed.value?.flatSteps?.slice(0, 4) ?? [])
const request = new AbortController()
onBeforeUnmount(() => request.abort())

async function read() {
  if (busy.value || !props.owner) return
  busy.value = true
  failed.value = false
  result.value = null
  emit('loaded', null)
  try {
    const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
    const date = scheduleLocalTime(Date.now(), zone).slice(0, 10)
    const { data } = await readCurrentUser(api, options => api.getTodayPlan(date, zone, options), props.owner, { signal: request.signal })
    result.value = { date: data.date || date, zone: data.zone || zone, todayPlan: data, items: [], blocks: [] }
    emit('loaded', result.value)
  } catch {
    if (!request.signal.aborted) failed.value = true
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <button class="fb-text-button" :disabled="busy || !owner" @click="read">
    {{ busy ? '读取中…' : result || failed ? '刷新' : '读取计划' }}
  </button>
  <p v-if="failed" class="fp-caption" role="alert">暂时无法读取今日计划，请稍后重试。</p>
  <template v-if="result">
    <p v-if="!confirmed" class="fp-caption">今天还没有已确认的今日计划。</p>
    <template v-else-if="!upcomingSteps.length">
      <p class="fp-caption">今日计划已安排的 {{ confirmed.completedItems?.length || 0 }} 项步骤已完成。</p>
    </template>
    <div v-else class="tp-home-preview">
      <p class="fp-caption">剩余 {{ confirmed.flatSteps.length }} 步 · 预计 {{ formatMinutes(confirmed.plannedRemainingMinutes) }}</p>
      <ol class="tp-home-list">
        <li v-for="step in upcomingSteps" :key="`${step.ref.taskId}-${step.ref.stepId ?? 't'}`">
          <span class="tp-home-step-title">{{ step.label }}</span>
          <span class="tp-home-step-min">{{ step.minutes }} 分钟</span>
        </li>
      </ol>
    </div>
  </template>
</template>

<style scoped>
.tp-home-preview { display: grid; gap: 8px; }
.tp-home-list { list-style: decimal inside; display: grid; gap: 6px; font-size: 13px; margin: 0; padding: 0; }
.tp-home-list li { display: flex; justify-content: space-between; align-items: baseline; gap: 8px; }
.tp-home-step-title { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tp-home-step-min { color: var(--fb-text-muted); font-size: 12px; white-space: nowrap; font-variant-numeric: tabular-nums; }
</style>
