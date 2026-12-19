<script setup>
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { scheduleInstant, scheduleLocalTime, scheduleBlockKey } from '../../constants/scheduleTime.js'
import { snapInstantToMinutes } from '../../constants/scheduleEdit.js'
import { blockFocus } from '../../constants/scheduleWindows.js'

const props = defineProps({
  fullDay: { type: Boolean, default: false },
  primaryFocusKey: { type: String, default: null },
  canEditWindows: { type: Boolean, default: false },
  highlightedKey: { type: String, default: null },
  conflictKeys: { type: Set, default: () => new Set() },
  activeFocusSession: { type: Boolean, default: false },
  showBreakAction: { type: Boolean, default: false },
  date: String, zone: String, now: Number, windows: Array, blocks: Array, confirmed: Array,
  locked: Set, items: Array, labelFor: Function, carryovers: Array, dragItem: Object,
  editable: Boolean, disabled: Boolean, moveOnly: Boolean, feedbackTarget: Object
})
const emit = defineEmits(['candidate', 'edit', 'remove', 'focus', 'window-create', 'window-resize', 'add-break', 'locate-windows'])
const windowsEditable = computed(() => props.canEditWindows && !props.disabled && !props.moveOnly)
const axis = ref(null)
const ghost = shallowRef(null)
const minute = 60000
const scale = 2
const todayInZone = computed(() => scheduleLocalTime(props.now, props.zone).slice(0, 10))
const today = computed(() => props.date === todayInZone.value)
const rows = computed(() => [...props.blocks, ...props.carryovers].sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt)))
const range = computed(() => {
  const hour = 60 * minute
  const local = clock => Date.parse(scheduleInstant(props.date + 'T' + clock, props.zone))
  const points = [...props.windows, ...rows.value].flatMap(row => [Date.parse(row.startsAt), Date.parse(row.endsAt)])
  if (props.fullDay) {
    const origin = local('00:00')
    const tomorrow = new Date(Date.parse(props.date + 'T00:00Z') + 24 * hour).toISOString().slice(0, 10)
    const end = Date.parse(scheduleInstant(tomorrow + 'T00:00', props.zone))
    return { origin, hours: Math.max(24, Math.ceil((Math.max(end, ...points) - origin) / hour)) }
  }
  if (!points.length) {
    if (!today.value) return { origin: local('09:00'), hours: (local('18:00') - local('09:00')) / hour }
    points.push(props.now - hour, props.now + 5 * hour)
  } else if (today.value) points.push(props.now)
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
const heights = ref(new Map())
const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(entries => {
  for (const { target } of entries) heights.value.set(target.dataset.blockKey, target.offsetHeight)
})
const vMeasure = {
  mounted(el) {
    const key = el.dataset?.blockKey
    if (!key) return
    heights.value.set(key, el.offsetHeight)
    observer?.observe(el)
  },
  unmounted(el) {
    const key = el.dataset?.blockKey
    if (!key) return
    observer?.unobserve(el)
    heights.value.delete(key)
  }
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
    bottom = top + (heights.value.get(key) || 128) + 8
    const item = block.ref && props.items.find(item => item.ref.taskId === block.ref.taskId
      && (item.ref.stepId ?? null) === (block.ref.stepId ?? null))
    return { key, block, top, bottom, active, canEdit, completed: item?.completed,
      focus: confirmed && blockFocus(block, props.items),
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
  if (gesture) clean()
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
function startWindow(event, slot = null, edge = 'create') {
  if (!windowsEditable.value || props.dragItem || gesture || event.button !== 0 || event.isPrimary === false) return
  if (!slot && (event.pointerType === 'touch' || (event.target !== axis.value && !event.target.matches('.available, .tick')))) return
  event.preventDefault()
  begin(event, slot, edge, true)
}
function begin(event, block, mode, isWindow = false) {
  if (gesture || props.disabled || event.button !== 0 || (props.moveOnly && mode !== 'move')) return
  ghost.value = null
  gesture = { id: event.pointerId, block, mode, anchor: at(event), isWindow }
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
  if (gesture.isWindow) {
    if (!windowsEditable.value || props.dragItem) return clean()
    const minimum = 5 * minute
    if (!block) {
      const origin = range.value.origin + anchor / scale * minute
      const startsAt = snap(origin + Math.min(0, delta))
      const end = snap(origin + Math.max(0, delta))
      const endsAt = new Date(Math.max(Date.parse(end), Date.parse(startsAt) + minimum)).toISOString()
      return show(event, { startsAt, endsAt })
    }
    const startsAt = mode === 'start' ? snap(Date.parse(block.startsAt) + delta) : block.startsAt
    const endsAt = mode === 'end' ? snap(Date.parse(block.endsAt) + delta) : block.endsAt
    if (Date.parse(endsAt) - Date.parse(startsAt) < minimum) {
      ghost.value = null
      return
    }
    return show(event, { original: block, startsAt, endsAt })
  }
  const from = Date.parse(block.startsAt), to = Date.parse(block.endsAt)
  const startsAt = mode === 'end' ? block.startsAt : snap(from + delta)
  const endsAt = mode === 'start' ? block.endsAt : mode === 'end' ? snap(to + delta)
    : new Date(Date.parse(startsAt) + to - from).toISOString()
  show(event, { ref: block.ref, startsAt, endsAt, editingKey: scheduleBlockKey(block) })
}
function finish(event) {
  if (event.pointerId !== gesture.id) return
  move(event)
  if (ghost.value && !props.disabled) {
    if (!gesture.isWindow) emit('candidate', ghost.value.candidate)
    else if (windowsEditable.value && !props.dragItem) {
      emit(gesture.block ? 'window-resize' : 'window-create', ghost.value.candidate)
    }
  }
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
onBeforeUnmount(() => {
  observer?.disconnect()
  clean()
})
</script>

<template>
  <div class="board" @dragover="dragOver" @drop.prevent="drop" @dragleave.self="ghost = null">
    <div ref="axis" class="axis" :class="{ 'has-handles': windowsEditable }" @pointerdown="startWindow($event)"
      :style="{ height: range.hours * 60 * scale + 'px', marginBottom: Math.max(0, (cards.at(-1)?.bottom ?? 0) - range.hours * 60 * scale) + 'px' }">
      <div v-for="slot in windows" :key="slot.startsAt" class="available" :style="span(slot)">
        <template v-if="windowsEditable">
          <button type="button" class="win-handle win-handle-start" aria-label="调整可用时段开始时间"
            @pointerdown.stop="startWindow($event, slot, 'start')" @click="$event.detail === 0 && emit('locate-windows')" />
          <button type="button" class="win-handle win-handle-end" aria-label="调整可用时段结束时间"
            @pointerdown.stop="startWindow($event, slot, 'end')" @click="$event.detail === 0 && emit('locate-windows')" />
        </template>
      </div>
      <div v-if="!windows.length && !rows.length" class="empty">
        <button type="button" class="fb-text-button" @click="emit('locate-windows')">设置可用时段</button>
      </div>
      <div v-for="n in range.hours + 1" :key="n" class="tick" :style="{ top: (n - 1) * 60 * scale + 'px' }">
        <span>{{ time(range.origin + (n - 1) * 3600000) }}</span>
      </div>
      <div v-if="ghost && gesture?.isWindow" class="preview" :style="span(ghost.candidate)" />
      <div v-for="row in cards" :key="row.key" :class="{ active: row.active, fixed: !row.canEdit,
        completed: row.completed, conflict: conflictKeys.has(row.key) }">
        <div class="bar" :style="span(row.block)" @click="row.canEdit && !disabled && emit('edit', row.block)" />
        <article v-measure :data-block-key="row.key" :class="{ 'is-highlighted': highlightedKey === row.key }" :style="{ top: row.top + 'px' }">
          <span v-if="conflictKeys.has(row.key)" class="fb-badge">冲突</span>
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
            <button v-if="row.focus && row.key === primaryFocusKey && !activeFocusSession" type="button"
              class="fb-button fb-button-primary" @click="emit('focus', row.focus)">开始专注</button>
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
  <button v-if="showBreakAction && editable && !disabled && !moveOnly" type="button"
    class="fb-text-button" @click="emit('add-break')">＋ 添加休息</button>
</template>

<style scoped>
.board { max-height: 68vh; overflow: auto; padding: 24px 6px 30px 55px; font-size: 12px; }
.axis { position: relative; min-width: 245px; background: #f8fbff; font-variant-numeric: tabular-nums; }
.available,.tick,.now,.bar,article { position: absolute; inset-inline: 0; }
.available { background: #e2f4ee; border: 1px solid #b9e1d5; box-sizing: border-box; }
.empty { position: absolute; inset-inline: 0; top: min(50%, 26vh); text-align: center; pointer-events: none; }
.empty button { pointer-events: auto; }
.preview { position: absolute; inset-inline: 0; background: #437bad22; outline: 1px dashed #437bad; pointer-events: none; }
.has-handles article { right: 26px; }
.win-handle { position: absolute; right: 0; width: 24px; height: 14px; border: none; background: #a5d9ca; color: #234f45; touch-action: none; cursor: ns-resize; }
.win-handle::after { content: ''; display: block; width: 14px; margin: auto; border-top: 2px solid; }
.win-handle-start { top: -1px; transform: translateY(-50%); }
.win-handle-end { bottom: -1px; transform: translateY(50%); }
.tick { border-top: 1px dashed #83959680; pointer-events: none; }
.tick span,.now span { position: absolute; width: 48px; right: 100%; transform: translateY(-50%); }
.bar { left: 4px; right: auto; width: 14px; border-radius: 6px; background: #437bad; cursor: pointer; }
article { left: 26px; min-height: 58px; padding: 5px 7px; background: #eef5fc; color: #203b55; border-left: 3px solid #437bad; border-radius: 5px; overflow-wrap: anywhere; }
.fixed .bar { cursor: default; }
.active article { background: #dcecfb; }
.completed article { color: #617080; background: #f3f5f7; }
.completed strong { font-weight: 400; text-decoration: line-through; }
.conflict .bar { background: var(--fb-warning-dot); }
.conflict article { border-color: var(--fb-warning-dot); background: var(--fb-warning-bg); }
.conflict .fb-badge { color: var(--fb-warning-text); }
.is-highlighted { outline: 3px solid #326895; outline-offset: 1px; }
strong { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; font-size: 14px; overflow: hidden; }
.tools { display: flex; flex-wrap: wrap; gap: 3px; margin-top: 3px; }
.tools button:not(.fb-button) { background: #ffffffc9; border: 1px solid #cedae4; border-radius: 5px; padding: 3px 5px; color: inherit; font: inherit; cursor: pointer; }
.handle { touch-action: none; cursor: ns-resize; user-select: none; }
.now { border-top: 2px solid #c85340; pointer-events: none; right: 90%; }
.now span { color: #ac301a; background: white; }
output { position: fixed; z-index: 9999; pointer-events: none; background: #183e42; color: white; border-radius: 8px; padding: 8px; font-size: 13px; }
@media (max-width: 480px) {
  .board { padding-left: 44px; }
  .tick span,.now span { width: 40px; }
  .axis { min-width: 0; }
  .bar { left: 2px; width: 10px; }
  article { left: 18px; }
}
</style>
