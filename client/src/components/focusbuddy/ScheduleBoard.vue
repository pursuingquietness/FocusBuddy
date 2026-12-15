<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { scheduleLocalTime, scheduleBlockKey } from '../../constants/scheduleTime.js'
import { snapInstantToMinutes } from '../../constants/scheduleEdit.js'
import { blockFocus } from '../../constants/scheduleWindows.js'

const props = defineProps({
  date: String, zone: String, now: Number, windows: Array, blocks: Array, confirmed: Array,
  locked: Set, items: Array, labelFor: Function, carryovers: Array, dragItem: Object,
  editable: Boolean, disabled: Boolean, moveOnly: Boolean, feedbackTarget: Object
})
const emit = defineEmits(['candidate', 'edit', 'remove', 'focus'])
const axis = ref(null)
const ghost = ref(null)
const minute = 60000
const scale = 2
const todayInZone = computed(() => scheduleLocalTime(props.now, props.zone).slice(0, 10))
const today = computed(() => props.date === todayInZone.value)
const rows = computed(() => [...props.blocks, ...props.carryovers].sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt)))
const range = computed(() => {
  const points = [...props.windows, ...rows.value].flatMap(row => [Date.parse(row.startsAt), Date.parse(row.endsAt)])
  if (today.value) points.push(props.now)
  if (!points.length) return null
  const first = Math.min(...points)
  const origin = first - Number(scheduleLocalTime(first, props.zone).slice(14, 16)) * minute
    - ((first % minute + minute) % minute)
  return { origin, hours: Math.max(1, Math.ceil((Math.max(...points) - origin) / 3600000)) }
})
function y(ms) { return (ms - range.value.origin) / minute * scale }
function span(row) {
  return { top: y(Date.parse(row.startsAt)) + 'px', height: (Date.parse(row.endsAt) - Date.parse(row.startsAt)) / minute * scale + 'px' }
}
function time(ms) {
  const local = scheduleLocalTime(ms, props.zone)
  return (local.startsWith(props.date) ? '' : local.slice(5, 10) + ' ') + local.slice(11, 16)
}
const cards = computed(() => {
  let bottom = 0
  const official = new Set(props.confirmed.map(scheduleBlockKey))
  return rows.value.map(block => {
    const key = scheduleBlockKey(block)
    const carry = props.carryovers.includes(block)
    const confirmed = carry || official.has(key)
    const active = confirmed && Date.parse(block.startsAt) <= props.now && props.now < Date.parse(block.endsAt)
    const protectedBlock = props.locked.has(key)
    const target = props.feedbackTarget
    const canEdit = props.editable && !carry && !protectedBlock && (!props.moveOnly ||
      (target && block.ref?.taskId === target.taskId && block.ref.stepId === target.stepId))
    const top = Math.max(bottom, y(Date.parse(block.startsAt)))
    bottom = top + 94
    return { key, block, top, active, canEdit, focus: confirmed && blockFocus(block, props.items),
      state: carry ? '跨日已确认' : props.editable && !protectedBlock ? '草稿' : '' }
  })
})
let gesture
function snap(ms) { return snapInstantToMinutes(ms, props.date, props.zone) }
function at(event) { return event.clientY - axis.value.getBoundingClientRect().top }
function show(event, candidate) {
  ghost.value = { candidate, x: Math.max(4, Math.min(event.clientX + 12, window.innerWidth - 270)),
    y: Math.max(4, event.clientY - 52), minutes: +((Date.parse(candidate.endsAt) - Date.parse(candidate.startsAt)) / minute).toFixed(2) }
}
function dragOver(event) {
  const item = props.dragItem
  if (!item || props.disabled || props.moveOnly || !range.value) return
  event.preventDefault()
  const startsAt = snap(range.value.origin + Math.round(at(event) / scale * minute))
  show(event, { ref: item.ref, startsAt, endsAt: new Date(Date.parse(startsAt) + item.minutes * minute).toISOString() })
}
function drop(event) {
  if (!props.dragItem || props.disabled || props.moveOnly) return
  dragOver(event)
  if (ghost.value) emit('candidate', ghost.value.candidate)
  clean()
}
function begin(event, block, mode) {
  if (gesture || props.disabled || event.button !== 0 || (props.moveOnly && mode !== 'move')) return
  gesture = { id: event.pointerId, block, mode, anchor: at(event) }
  window.addEventListener('pointermove', move)
  window.addEventListener('pointerup', finish)
  window.addEventListener('pointercancel', clean)
  window.addEventListener('keydown', escape)
  window.addEventListener('blur', clean)
}
function move(event) {
  if (event.pointerId !== gesture.id) return
  const { block, mode, anchor } = gesture
  const delta = Math.round((at(event) - anchor) / scale * minute)
  if (!ghost.value && Math.abs(delta) < minute) return
  const from = Date.parse(block.startsAt), to = Date.parse(block.endsAt)
  const startsAt = mode === 'end' ? block.startsAt : snap(from + delta)
  const endsAt = mode === 'start' ? block.endsAt : mode === 'end' ? snap(to + delta)
    : new Date(Date.parse(startsAt) + to - from).toISOString()
  show(event, { ref: block.ref, startsAt, endsAt, editingKey: scheduleBlockKey(block) })
}
function finish(event) {
  if (event.pointerId !== gesture.id) return
  move(event)
  if (ghost.value && !props.disabled) emit('candidate', ghost.value.candidate)
  clean()
}
function escape(event) { if (event.key === 'Escape') clean() }
function clean() {
  gesture = null
  ghost.value = null
  window.removeEventListener('pointermove', move)
  window.removeEventListener('pointerup', finish)
  window.removeEventListener('pointercancel', clean)
  window.removeEventListener('keydown', escape)
  window.removeEventListener('blur', clean)
}
onBeforeUnmount(clean)
</script>

<template>
  <p v-if="!range" class="fp-caption">保存可用时段后，即可在时间轴上安排任务。</p>
  <div v-else class="board" @dragover="dragOver" @drop.prevent="drop" @dragleave.self="ghost = null">
    <div ref="axis" class="axis" :style="{ height: range.hours * 60 * scale + 'px', marginBottom: Math.max(0, (cards.at(-1)?.top ?? 0) + 94 - range.hours * 60 * scale) + 'px' }">
      <div v-for="slot in windows" :key="slot.startsAt" class="available" :style="span(slot)" />
      <div v-for="n in range.hours + 1" :key="n" class="tick" :style="{ top: (n - 1) * 60 * scale + 'px' }">
        <span>{{ time(range.origin + (n - 1) * 3600000) }}</span>
      </div>
      <div v-for="row in cards" :key="row.key" :class="{ active: row.active, fixed: !row.canEdit }">
        <div class="bar" :style="span(row.block)" @click="row.canEdit && !disabled && emit('edit', row.block)" />
        <article :style="{ top: row.top + 'px' }">
          <strong :title="labelFor(row.block.ref)">{{ labelFor(row.block.ref) }}</strong>
          <div>{{ time(row.block.startsAt) }}–{{ time(row.block.endsAt) }}{{ row.state ? ' · ' + row.state : '' }}{{ row.active ? ' · 进行中' : '' }}{{ row.block.manual ? ' · 手动' : '' }}</div>
          <div class="tools">
            <template v-if="row.canEdit">
              <button v-for="mode in (moveOnly ? ['move'] : ['start','move','end'])" :key="mode" type="button"
                class="handle" :disabled="disabled" :aria-label="{ start:'拉伸上边', move:'移动', end:'拉伸下边' }[mode]"
                @pointerdown.prevent="begin($event, row.block, mode)" @click="$event.detail === 0 && emit('edit', row.block)">
                {{ { start:'↥', move:'移动', end:'↧' }[mode] }}
              </button>
              <button :disabled="disabled" @click="emit('edit', row.block)">编辑</button>
              <button v-if="!moveOnly" :disabled="disabled" @click="emit('remove', row.block)">移除</button>
            </template>
            <button v-if="row.focus" @click="emit('focus', row.focus)">去专注</button>
          </div>
        </article>
      </div>
      <div v-if="today" class="now" :style="{ top: y(now) + 'px' }"><span>{{ time(now) }}</span></div>
    </div>
    <Teleport to="body">
      <output v-if="ghost && (dragItem || gesture)" :style="{ left: ghost.x + 'px', top: ghost.y + 'px' }">
        {{ time(ghost.candidate.startsAt) }}–{{ time(ghost.candidate.endsAt) }} · {{ ghost.minutes }} 分钟
      </output>
    </Teleport>
  </div>
</template>

<style scoped>
.board { max-height: 68vh; overflow: auto; padding: 24px 6px 30px 55px; font-size: 12px; }
.axis { position: relative; min-width: 245px; background: var(--fb-border); font-variant-numeric: tabular-nums; }
.available,.tick,.now,.bar,article { position: absolute; inset-inline: 0; }
.available { background: #e2f4ee; }
.tick { border-top: 1px dashed #83959680; }
.tick span,.now span { position: absolute; width: 48px; right: 100%; transform: translateY(-50%); }
.bar { right: auto; width: 8%; background: #437bad; cursor: pointer; }
article { left: 10%; padding: 5px 7px; background: #f8fbff; color: #203b55; border-left: 3px solid #437bad; border-radius: 5px; }
.fixed .bar { background: #717b88; cursor: default; }
.fixed article { border-color: #717b88; background: #f4f5f7; }
.active .bar { background: #007962; }
.active article { border-color: #007962; background: #ccf4e6; }
strong { display: block; font-size: 14px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.tools { display: flex; gap: 3px; margin-top: 3px; }
button { background: #ffffffc9; border: 1px solid #cedae4; border-radius: 5px; padding: 3px 5px; color: inherit; font: inherit; cursor: pointer; }
.handle { touch-action: none; cursor: ns-resize; user-select: none; }
.now { border-top: 2px solid #b94832; pointer-events: none; right: 90%; }
.now span { color: #ac301a; background: white; }
output { position: fixed; z-index: 9999; pointer-events: none; background: #183e42; color: white; border-radius: 8px; padding: 8px; font-size: 13px; }
@media (max-width: 480px) {
  .board { padding-left: 44px; }
  .tick span,.now span { width: 40px; }
  .axis { min-width: 0; }
  article { left: 8%; }
}
</style>
