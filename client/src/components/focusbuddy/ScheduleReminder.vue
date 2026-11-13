<script setup>
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import WorkspaceIcon from './WorkspaceIcon.vue'
import { scheduleLocalTime } from '../../constants/scheduleTime.js'

const props = defineProps({ reminders: { type: Object, required: true } })
const router = useRouter()
const state = props.reminders.state
const notice = computed(() => state.due)
const snooze = ref(5)
const plannedTime = computed(() => notice.value
  ? scheduleLocalTime(notice.value.startsAt, notice.value.zone).slice(0, 16).replace('T', ' ') : '')

watch(() => state.snoozeOptions, options => {
  if (!options.includes(snooze.value)) snooze.value = options[0] ?? 5
})

async function openFocus() {
  const item = notice.value
  if (!item || !await props.reminders.act('OPEN')) return
  await router.push({ path: '/focusbuddy/focus', query: {
    taskId: String(item.taskId), ...(item.stepId == null ? {} : { stepId: String(item.stepId) })
  } })
}
</script>

<template>
  <aside v-if="notice" class="schedule-reminder" aria-label="日程提醒">
    <div class="schedule-reminder-heading">
      <div role="status" aria-atomic="true">
        <p class="fp-overline">日程提醒</p>
        <p class="schedule-reminder-title">{{ notice.taskTitle }}</p>
        <p v-if="notice.stepTitle" class="schedule-reminder-step">{{ notice.stepTitle }}</p>
        <p class="fp-caption">计划开始 <time :datetime="notice.startsAt">{{ plannedTime }}</time> · {{ notice.zone }}</p>
      </div>
      <button type="button" class="fb-icon-button" aria-label="关闭这条提醒" :disabled="state.busy" @click="reminders.act('DISMISS')"><WorkspaceIcon name="close" /></button>
    </div>
    <div class="fp-actions schedule-reminder-actions">
      <button type="button" class="fb-button fb-button-primary" :disabled="state.busy" @click="openFocus">开始专注</button>
      <label v-if="state.snoozeOptions.length">延后
        <select v-model.number="snooze" aria-label="稍后提醒时长" :disabled="state.busy">
          <option v-for="minutes in state.snoozeOptions" :key="minutes" :value="minutes">{{ minutes }} 分钟</option>
        </select>
      </label>
      <button v-if="state.snoozeOptions.length" type="button" class="fb-button fb-button-secondary" :disabled="state.busy" @click="reminders.act('SNOOZE', snooze)">稍后提醒</button>
      <button type="button" class="fb-button fb-button-secondary" :disabled="state.busy" @click="reminders.act('SKIP')">跳过</button>
    </div>
    <p v-if="state.error" class="fp-caption" role="alert">{{ state.error }}</p>
  </aside>
</template>

<style scoped>
.schedule-reminder { position: sticky; top: 12px; z-index: 4; margin-bottom: 18px; padding: 14px 16px; border: 1px solid var(--fb-border); border-radius: var(--fb-radius-control); background: var(--fb-sidebar-bg); }
.schedule-reminder-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; overflow-wrap: anywhere; }
.schedule-reminder-heading p { margin: 0 0 4px; }
.schedule-reminder-title { font-weight: 650; }
.schedule-reminder-step { font-size: .9rem; }
.schedule-reminder-actions { margin-top: 8px; }
.schedule-reminder-actions label { display: flex; align-items: center; gap: 6px; font-size: .85rem; }
.schedule-reminder-actions select { padding: 6px 8px; border: 1px solid var(--fb-border); border-radius: 6px; color: inherit; background: white; }
.schedule-reminder button, .schedule-reminder select { min-height: 44px; }
</style>
