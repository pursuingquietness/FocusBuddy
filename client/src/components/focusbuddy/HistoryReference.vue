<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import { eventView, formatHistoryTime, isActionableTask, statusLabels } from '../../constants/focusbuddy.js'

const props = defineProps({ record: Object, owner: Number })
const verified = ref(null)
const busy = ref(false)
const warning = ref('')
const actionable = computed(() => verified.value && isActionableTask({ status: verified.value.taskStatus }))
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
async function verify() {
  if (busy.value || !props.owner) return
  busy.value = true
  warning.value = ''
  verified.value = null
  const { eventId, taskId, reportedStarted, eventTime } = props.record
  try {
    const result = await readCurrentUser(api, options => api.getEvent(eventId, options), props.owner, { signal: controller.signal })
    const event = eventView(result.data, eventId)
    if (event.taskId !== String(taskId) || Date.parse(event.time) !== Date.parse(eventTime)
        || event.type !== (reportedStarted ? 'USER_REPORTED_STARTED' : 'USER_REPORTED_NOT_STARTED')) throw new Error('INVALID_REFERENCE')
    verified.value = event
  } catch (error) {
    warning.value = error.response?.status === 404 ? '记录已失效或不可见。' : '暂时无法核实这条记录，请稍后再试。'
  } finally { busy.value = false }
}
</script>

<template>
  <div class="fp-evidence-record">
    <p>{{ formatHistoryTime(record.eventTime) }} · {{ record.title }} · 用户自述{{ record.reportedStarted ? '已启动' : '未启动' }}</p>
    <div class="fp-actions">
      <RouterLink class="fb-link" :to="{ name: 'focusbuddy-history', query: { taskId: String(record.taskId), eventId: record.eventId } }">查看记录详情</RouterLink>
      <button class="fb-button fb-button-secondary" :disabled="busy" @click="verify">{{ busy ? '核对中…' : '核对可用操作' }}</button>
      <template v-if="actionable">
        <RouterLink class="fb-button fb-button-secondary" :to="{ path: '/focusbuddy/focus', query: { taskId: verified.taskId } }">重新尝试</RouterLink>
        <RouterLink v-if="!record.reportedStarted" class="fb-button fb-button-secondary" :to="{ name: 'focusbuddy-schedule', query: { feedbackEventId: verified.id } }">按反馈补排</RouterLink>
      </template>
    </div>
    <p v-if="warning" class="fp-alert-text" role="alert">{{ warning }}</p>
    <p v-else-if="verified && !actionable">任务已{{ statusLabels[verified.taskStatus] }}，仅供回顾。</p>
  </div>
</template>
