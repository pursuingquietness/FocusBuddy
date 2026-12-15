<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { scheduleLocalTime } from '../../constants/scheduleTime.js'
import { scheduleItems } from '../../constants/scheduleWindows.js'
import ScheduleTimeline from './ScheduleTimeline.vue'

const props = defineProps({ owner: Number, now: { type: Number, required: true } })
const emit = defineEmits(['loaded'])
onMounted(read)
const result = ref(null), busy = ref(false), failed = ref(false)
const upcoming = computed(() => result.value?.blocks
  .filter(block => Date.parse(block.endsAt) > props.now).slice(0, 4) ?? [])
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
    const today = z => scheduleLocalTime(Date.now(), z).slice(0, 10)
    let date = today(zone)
    const fetchDay = z => readCurrentUser(api, options => api.getSchedule(date, z, options), props.owner, { signal: request.signal })
    let { data } = await fetchDay(zone)
    if (today(data.zone) !== date) {
      date = today(data.zone)
      data = (await fetchDay(data.zone)).data
    }
    const items = scheduleItems(data.tasks)
    const blocks = [...data.confirmed, ...data.carryovers].filter(block => Date.parse(block.endsAt) > Date.now()
      && scheduleLocalTime(block.startsAt, data.zone).slice(0, 10) <= date)
      .sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt))
    result.value = { date, zone: data.zone, items, blocks }
    emit('loaded', result.value)
  } catch { if (!request.signal.aborted) failed.value = true }
  finally { busy.value = false }
}
function label(ref) {
  return result.value.items.find(item => item.ref.taskId === ref.taskId && item.ref.stepId == ref.stepId)?.label || '关联任务不可用'
}
</script>

<template>
  <button class="fb-text-button" :disabled="busy || !owner" @click="read">
    {{ busy ? '读取中…' : result || failed ? '刷新' : '读取日程' }}
  </button>
  <p v-if="failed" class="fp-caption" role="alert">暂时无法读取日程，请稍后重试。</p>
  <template v-if="result">
    <p v-if="!upcoming.length" class="fp-caption">今天没有尚未结束的已确认安排。</p>
    <ScheduleTimeline v-else v-bind="result" :blocks="upcoming" :label-for="label" />
  </template>
</template>
