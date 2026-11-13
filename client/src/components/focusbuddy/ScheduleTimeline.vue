<script setup>
import { scheduleBlockKey, scheduleLocalTime } from '../../constants/scheduleTime.js'

const props = defineProps({
  blocks: { type: Array, required: true }, date: { type: String, required: true },
  zone: { type: String, required: true }, labelFor: { type: Function, required: true },
  locked: { type: Set, default: () => new Set() }, editable: Boolean, disabled: Boolean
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
        <RouterLink v-if="block.ref" :to="{ name: 'focusbuddy-task', params: { taskId: String(block.ref.taskId) } }">{{ labelFor(block.ref) }}</RouterLink>
        <span v-else>休息</span>
        <span v-if="locked.has(scheduleBlockKey(block))" class="fp-caption">受保护</span>
        <span v-else-if="block.manual" class="fp-caption">手动安排</span>
      </div>
      <div v-if="editable && !locked.has(scheduleBlockKey(block))" class="fp-actions">
        <button type="button" class="fb-button fb-button-secondary" :disabled="disabled" :aria-label="'编辑 ' + labelFor(block.ref)" @click="$emit('edit', block)">编辑</button>
        <button type="button" class="fb-button fb-button-secondary" :disabled="disabled" :aria-label="'移除 ' + labelFor(block.ref)" @click="$emit('remove', block)">移除</button>
      </div>
    </li>
  </ol>
  <p v-else class="fp-caption">暂无时间块。</p>
</template>

<style scoped>
.schedule-timeline { display: grid; padding: 0; list-style: none; }
.schedule-timeline li { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 18px; padding: 12px 0; border-bottom: 1px solid var(--fb-border); }
.schedule-slot { font-variant-numeric: tabular-nums; }
.schedule-description { display: grid; flex: 1 1 180px; overflow-wrap: anywhere; }
.schedule-timeline button { min-height: 44px; }
</style>
