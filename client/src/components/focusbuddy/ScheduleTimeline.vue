<script setup>
import { blockFocus } from '../../constants/scheduleWindows.js'
import { scheduleBlockKey, scheduleLocalTime } from '../../constants/scheduleTime.js'

const props = defineProps({
  primaryFocusKey: String, highlightedKey: String, activeFocusSession: Boolean,
  conflictKeys: { type: Set, default: () => new Set() },
  confirmed: { type: Array, default: () => [] }, now: { type: Number, default: Date.now },
  carryovers: { type: Array, default: () => [] }, feedbackTarget: Object, items: Array, blocks: { type: Array, required: true }, date: { type: String, required: true },
  zone: { type: String, required: true }, labelFor: { type: Function, required: true },
  locked: { type: Set, default: () => new Set() }, moveOnly: Boolean, editable: Boolean, disabled: Boolean
})
defineEmits(['edit', 'remove'])

function active(block) {
  return (props.carryovers.includes(block) || props.confirmed.some(row => scheduleBlockKey(row) === scheduleBlockKey(block)))
    && Date.parse(block.startsAt) <= props.now && props.now < Date.parse(block.endsAt)
}
function canEdit(block) {
  return props.editable && !props.carryovers.includes(block) && !props.locked.has(scheduleBlockKey(block))
    && (!props.moveOnly || (props.feedbackTarget && block.ref?.taskId === props.feedbackTarget.taskId
      && block.ref.stepId === props.feedbackTarget.stepId))
}
function time(instant) {
  const local = scheduleLocalTime(instant, props.zone)
  return local.startsWith(props.date) ? local.slice(11, 16) : local.replace('T', ' ').slice(5, 16)
}
</script>

<template>
  <ol v-if="blocks.length" class="schedule-timeline">
    <li v-for="(block, index) in blocks" :key="scheduleBlockKey(block) + '/' + index"
      :data-block-key="scheduleBlockKey(block)"
      :class="{ active: active(block), 'is-highlighted': highlightedKey === scheduleBlockKey(block) }">
      <div class="schedule-slot"><time :datetime="block.startsAt">{{ time(block.startsAt) }}</time>–<time :datetime="block.endsAt">{{ time(block.endsAt) }}</time></div>
      <div class="schedule-description">
        <RouterLink v-if="block.ref" class="fb-link" :to="{ name: 'focusbuddy-task', params: { taskId: String(block.ref.taskId) } }">{{ labelFor(block.ref) }}</RouterLink>
        <span v-else>休息</span>
        <span v-if="conflictKeys.has(scheduleBlockKey(block))" class="fb-badge conflict">冲突</span>
        <span v-if="active(block)" class="fb-badge">进行中</span>
        <span v-if="carryovers.includes(block)" class="fb-badge">跨日已确认</span>
        <span v-if="block.manual" class="fb-badge">手动安排</span>
      </div>
      <RouterLink v-if="items && !activeFocusSession && (primaryFocusKey === undefined || primaryFocusKey === scheduleBlockKey(block))
        && (!editable || carryovers.includes(block) || confirmed.some(row => scheduleBlockKey(row) === scheduleBlockKey(block)))
        && blockFocus(block, items)" class="fb-button" :class="primaryFocusKey ? 'fb-button-primary' : 'fb-button-secondary'"
        :to="blockFocus(block, items)">{{ primaryFocusKey ? '开始专注' : '去专注' }}</RouterLink>
      <div v-if="canEdit(block)" class="fp-actions">
        <button type="button" class="fb-button fb-button-secondary" :disabled="disabled" :aria-label="'编辑 ' + labelFor(block.ref)" @click="$emit('edit', block)">编辑</button>
        <button v-if="!moveOnly" type="button" class="fb-button fb-button-secondary" :disabled="disabled" :aria-label="'移除 ' + labelFor(block.ref)" @click="$emit('remove', block)">移除</button>
      </div>
    </li>
  </ol>
  <p v-else class="fp-caption">暂无时间块。</p>
</template>

<style scoped>
.is-highlighted { outline: 2px solid #326895; outline-offset: -2px; }
.conflict { color: var(--fb-warning-text); background: var(--fb-warning-bg); }
.schedule-timeline { display: grid; padding: 0; list-style: none; }
.schedule-timeline li { display: flex; flex-wrap: wrap; align-items: center; gap: 10px 16px; padding: 12px 0; border-bottom: 1px solid var(--fb-border); }
.schedule-timeline li.active { background: #15957518; border-left: 3px solid #159575; padding-left: 10px; }
.schedule-slot { font-variant-numeric: tabular-nums; font-size: 13px; color: var(--fb-text-muted); }
.schedule-description { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 10px; flex: 1 1 180px; overflow-wrap: anywhere; }
</style>
