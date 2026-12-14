<script setup>
import { blockFocus } from '../../constants/scheduleWindows.js'
import { scheduleBlockKey, scheduleLocalTime } from '../../constants/scheduleTime.js'

const props = defineProps({
  items: Array, blocks: { type: Array, required: true }, date: { type: String, required: true },
  zone: { type: String, required: true }, labelFor: { type: Function, required: true },
  locked: { type: Set, default: () => new Set() }, moveOnly: Boolean, editable: Boolean, disabled: Boolean
})
defineEmits(['edit', 'remove'])

function time(instant) {
  const local = scheduleLocalTime(instant, props.zone)
  return local.startsWith(props.date) ? local.slice(11, 16) : local.replace('T', ' ').slice(5, 16)
}
</script>

<template>
  <ol v-if="blocks.length" class="schedule-timeline">
    <li v-for="(block, index) in blocks" :key="scheduleBlockKey(block) + '/' + index">
      <div class="schedule-slot"><time :datetime="block.startsAt">{{ time(block.startsAt) }}</time>–<time :datetime="block.endsAt">{{ time(block.endsAt) }}</time></div>
      <div class="schedule-description">
        <RouterLink v-if="block.ref" class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(block.ref.taskId) } }">{{ labelFor(block.ref) }}</RouterLink>
        <span v-else>休息</span>
        <span v-if="locked.has(scheduleBlockKey(block))" class="fb-badge">受保护</span>
        <span v-else-if="block.manual" class="fb-badge">手动安排</span>
      </div>
      <RouterLink v-if="items && blockFocus(block, items)" class="fb-button fb-button-secondary" :to="blockFocus(block, items)">去专注</RouterLink>
      <div v-if="editable && !locked.has(scheduleBlockKey(block))" class="fp-actions">
        <button type="button" class="fb-button fb-button-secondary" :disabled="disabled" :aria-label="'编辑 ' + labelFor(block.ref)" @click="$emit('edit', block)">编辑</button>
        <button v-if="!moveOnly" type="button" class="fb-button fb-button-secondary" :disabled="disabled" :aria-label="'移除 ' + labelFor(block.ref)" @click="$emit('remove', block)">移除</button>
      </div>
    </li>
  </ol>
  <p v-else class="fp-caption">暂无时间块。</p>
</template>

<style scoped>
.schedule-timeline { display: grid; padding: 0; list-style: none; }
.schedule-timeline li { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 16px; padding: 12px 0; border-bottom: 1px solid var(--fb-border); }
.schedule-slot { font-variant-numeric: tabular-nums; font-size: 13px; color: var(--fb-text-muted); }
.schedule-description { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 10px; flex: 1 1 180px; overflow-wrap: anywhere; }
</style>
