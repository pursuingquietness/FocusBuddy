<script setup>
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'
import WorkspaceIcon from './WorkspaceIcon.vue'
import { historyDateInput } from '../../constants/focusbuddy.js'
import { buildCalendarDays, deadlinePresets, formatDisplayDate, formatDisplayDateTime, parseLocalDateTime } from '../../constants/datePicker.js'

const props = defineProps({
  modelValue: String,
  label: String,
  placeholder: { type: String, default: '选择日期与时间' },
  disabled: Boolean,
  clearable: { type: Boolean, default: true },
  showPresets: { type: Boolean, default: true },
  defaultDate: String,
  dateOnly: Boolean,
  compact: Boolean,
  min: { type: String, default: '0001-01-01' },
  max: { type: String, default: '9999-12-31' },
  validate: Function
})
const emit = defineEmits(['update:modelValue'])
const id = useId()
const root = ref(null), trigger = ref(null), panel = ref(null)
const opened = ref(false), position = ref({}), error = ref('')
const picked = ref(''), year = ref(0), month = ref(0), hour = ref(18), minute = ref(0)
const focusedDay = ref('')
const presets = ref([])
const weekdays = ['一', '二', '三', '四', '五', '六', '日']
const hours = Array.from({ length: 24 }, (_, index) => index)
const minutes = [...Array.from({ length: 12 }, (_, index) => index * 5), 59]
const pad = value => String(value).padStart(2, '0')
const validDate = date => !!formatDisplayDate(date) && date >= props.min && date <= props.max
const display = computed(() => props.dateOnly ? formatDisplayDate(props.modelValue) : formatDisplayDateTime(props.modelValue))
const compactDisplay = computed(() => {
  if (!display.value) return ''
  const time = props.dateOnly ? null : parseLocalDateTime(props.modelValue)
  const date = time?.date ?? props.modelValue
  const shortDate = Number(date.slice(0, 4)) === new Date().getFullYear() ? date.slice(5) : date
  return time ? `${shortDate} ${pad(time.hour)}:${pad(time.minute)}` : shortDate
})
const days = computed(() => buildCalendarDays(year.value, month.value))
const tabbableDay = computed(() => days.value.find(day => day.dateStr === focusedDay.value && validDate(day.dateStr))?.dateStr
  ?? days.value.find(day => day.inMonth && validDate(day.dateStr))?.dateStr)
const validMinute = computed(() => Number.isInteger(minute.value) && minute.value >= 0 && minute.value <= 59)
const monthKey = (y, m) => `${String(y).padStart(4, '0')}-${pad(m)}`
const visibleMonth = computed(() => monthKey(year.value, month.value))
const canGoBack = computed(() => visibleMonth.value > props.min.slice(0, 7))
const canGoForward = computed(() => visibleMonth.value < props.max.slice(0, 7))

function showMonth(date) {
  const [y, m] = date.split('-').map(Number)
  year.value = y
  month.value = m
}

function moveMonth(delta) {
  const next = month.value - 1 + delta
  year.value += Math.floor(next / 12)
  month.value = (next + 12) % 12 + 1
}

function changeYear(event) {
  const value = event.target.valueAsNumber
  if (Number.isInteger(value) && value >= Number(props.min.slice(0, 4)) && value <= Number(props.max.slice(0, 4))) {
    const next = monthKey(value, month.value)
    showMonth(next < props.min.slice(0, 7) ? props.min : next > props.max.slice(0, 7) ? props.max : next)
  }
  event.target.value = year.value
}

function placePanel() {
  if (!panel.value) return
  const bounds = trigger.value.getBoundingClientRect()
  const width = panel.value.offsetWidth
  const height = panel.value.offsetHeight
  const inset = 12
  const gap = 8
  const viewport = document.documentElement
  const left = Math.max(inset, Math.min(bounds.left, viewport.clientWidth - width - inset))
  const below = bounds.bottom + gap, above = bounds.top - gap - height
  const bottomLimit = viewport.clientHeight - height - inset
  const top = below <= bottomLimit ? below : above >= inset ? above : Math.min(below, bottomLimit)
  position.value = { left: `${left}px`, top: `${Math.max(inset, top)}px` }
}

function stopListening() {
  document.removeEventListener('pointerdown', onOutsidePointer)
  window.removeEventListener('resize', placePanel)
  window.removeEventListener('scroll', placePanel, true)
}

function close(restoreFocus = false) {
  opened.value = false
  stopListening()
  if (restoreFocus) trigger.value?.focus()
}

function onOutsidePointer(event) {
  if (!root.value?.contains(event.target)) close()
}

function onFocusOut(event) {
  if (opened.value && event.relatedTarget && !root.value?.contains(event.relatedTarget)) close()
}

async function toggle() {
  if (opened.value) return close()
  const now = new Date()
  const parsed = parseLocalDateTime(props.modelValue)
  const selected = props.dateOnly ? props.modelValue : parsed?.date
  const today = historyDateInput(now)
  picked.value = [selected, props.defaultDate, today].find(validDate) || (today < props.min ? props.min : props.max)
  focusedDay.value = picked.value
  showMonth(picked.value)
  hour.value = parsed?.hour ?? 18
  minute.value = parsed?.minute ?? 0
  presets.value = props.dateOnly
    ? [{ label: '今天', value: today }, { label: '明天', value: deadlinePresets(now)[2].value.slice(0, 10) }]
    : deadlinePresets(now)
  error.value = ''
  opened.value = true
  document.addEventListener('pointerdown', onOutsidePointer)
  window.addEventListener('resize', placePanel)
  window.addEventListener('scroll', placePanel, { passive: true, capture: true })
  await nextTick()
  if (!opened.value) return
  placePanel()
  panel.value?.focus({ preventScroll: true })
}

function commit(value) {
  error.value = props.validate?.(value) || ''
  if (error.value) return
  // An unchanged selection keeps the seconds of an existing schedule value.
  const current = props.dateOnly ? props.modelValue : props.modelValue?.slice(0, 16)
  if (!value || value !== current) emit('update:modelValue', value)
  if (opened.value) close(true)
  else trigger.value?.focus()
}

function chooseDay(date) {
  if (props.dateOnly) return commit(date)
  picked.value = date
  error.value = ''
  showMonth(date)
}

async function moveDay(event, date) {
  const offset = { ArrowLeft: -1, ArrowRight: 1, ArrowUp: -7, ArrowDown: 7 }[event.key]
  if (offset == null) return
  event.preventDefault()
  const day = new Date(date + 'T00:00:00Z')
  day.setUTCDate(day.getUTCDate() + offset)
  const next = day.toISOString().slice(0, 10)
  if (!validDate(next)) return
  showMonth(next)
  focusedDay.value = next
  await nextTick()
  panel.value?.querySelector(`[data-day="${next}"]`)?.focus({ preventScroll: true })
}

function chooseTime(label, value) {
  if (label === '小时') hour.value = value
  else minute.value = value
  error.value = ''
}

function confirm() {
  if (validMinute.value) commit(`${picked.value}T${pad(hour.value)}:${pad(minute.value)}`)
}

watch(() => props.disabled, disabled => { if (disabled && opened.value) close() })
onBeforeUnmount(() => { if (opened.value) stopListening() })
</script>

<template>
  <div ref="root" class="fb-date-picker" @focusout="onFocusOut">
    <span v-if="label && !compact" :id="id + '-label'" class="fb-picker-label">{{ label }}</span>
    <div v-if="compact" :class="{ 'fb-picker-compact-pill': display }">
      <button ref="trigger" type="button" :class="display ? 'fb-picker-compact-trigger' : 'fb-picker-icon-trigger'"
        :aria-label="label || placeholder" :title="label || placeholder" aria-haspopup="dialog"
        :aria-expanded="opened" :aria-controls="opened ? id + '-panel' : undefined" :disabled="disabled"
        @click="toggle" @keydown.esc="opened && close(true)">
        <WorkspaceIcon name="clock" /><span v-if="display">{{ compactDisplay }}</span>
      </button>
      <button v-if="display && clearable && modelValue && !disabled" type="button" class="fb-picker-compact-clear"
        aria-label="清除时间" @click="commit('')"><WorkspaceIcon name="close" /></button>
    </div>
    <div v-else class="fb-picker-control">
      <button :id="id + '-trigger'" ref="trigger" type="button" class="fb-picker-trigger" :disabled="disabled"
        :aria-labelledby="label ? id + '-label ' + id + '-trigger' : undefined" aria-haspopup="dialog"
        :aria-expanded="opened" :aria-controls="opened ? id + '-panel' : undefined" @click="toggle"
        @keydown.esc="opened && close(true)">
        <WorkspaceIcon name="calendar" />
        <span :class="{ 'is-placeholder': !display }">{{ display || placeholder }}</span>
        <WorkspaceIcon name="chevronDown" />
      </button>
      <button v-if="clearable && modelValue && !disabled" class="fb-picker-clear" type="button" aria-label="清除时间" @click="commit('')">
        <WorkspaceIcon name="close" />
      </button>
    </div>
    <div v-if="opened" :id="id + '-panel'" ref="panel" class="fb-picker-panel" :class="{ 'is-date-only': dateOnly }"
      :style="position" role="dialog" :aria-label="label || placeholder" tabindex="-1" @keydown.esc.stop.prevent="close(true)">
      <div v-if="showPresets" class="fb-picker-presets">
        <button v-for="preset in presets" :key="preset.label" type="button" :disabled="!validDate(preset.value.slice(0, 10))"
          @click="commit(preset.value)">{{ preset.label }}</button>
      </div>
      <div class="fb-picker-body">
        <div class="fb-picker-calendar">
          <div class="fb-picker-month">
            <button type="button" aria-label="上个月" :disabled="!canGoBack" @click="moveMonth(-1)"><WorkspaceIcon name="chevronLeft" /></button>
            <div class="fb-picker-month-name">
              <input :value="year" type="number" :min="Number(min.slice(0, 4))" :max="Number(max.slice(0, 4))"
                aria-label="年份" @change="changeYear" @keydown.enter.prevent="changeYear" />年
              <span aria-live="polite">{{ month }} 月</span>
            </div>
            <button type="button" aria-label="下个月" :disabled="!canGoForward" @click="moveMonth(1)"><WorkspaceIcon name="chevronRight" /></button>
          </div>
          <div class="fb-picker-days">
            <span v-for="weekday in weekdays" :key="weekday" aria-hidden="true">{{ weekday }}</span>
            <button v-for="day in days" :key="day.dateStr" type="button" :data-day="day.dateStr" :tabindex="tabbableDay === day.dateStr ? 0 : -1" :disabled="!validDate(day.dateStr)"
              :class="{ 'is-outside': !day.inMonth, 'is-today': day.isToday }" :aria-label="formatDisplayDate(day.dateStr)"
              :aria-current="day.isToday ? 'date' : undefined" :aria-pressed="picked === day.dateStr"
              @click="chooseDay(day.dateStr)" @focus="focusedDay = day.dateStr" @keydown="moveDay($event, day.dateStr)">{{ day.day }}</button>
          </div>
        </div>
        <div v-if="!dateOnly" class="fb-picker-time">
          <div class="fb-picker-time-title"><WorkspaceIcon name="clock" />时间</div>
          <div class="fb-picker-time-columns">
            <div v-for="column in [{ label: '小时', values: hours, selected: hour }, { label: '分钟', values: minutes, selected: minute }]" :key="column.label">
              <span>{{ column.label }}</span>
              <div class="fb-picker-time-options" role="group" :aria-label="column.label">
                <button v-for="value in column.values" :key="value" type="button" :aria-pressed="column.selected === value"
                  @click="chooseTime(column.label, value)">{{ pad(value) }}</button>
              </div>
            </div>
          </div>
          <label class="fb-picker-minute">自定义分钟
            <input v-model.number="minute" type="number" min="0" max="59" step="1" :aria-invalid="!validMinute"
              @input="error = ''" @keydown.enter.prevent="confirm" />
          </label>
        </div>
      </div>
      <p v-if="error || (!dateOnly && !validMinute)" class="fb-picker-error" role="alert">{{ error || '请输入 0 至 59 之间的整数分钟。' }}</p>
      <div v-if="!dateOnly || clearable" class="fb-picker-actions">
        <button v-if="clearable" type="button" class="fb-button" @click="commit('')">清空</button>
        <button v-if="!dateOnly" type="button" class="fb-button fb-button-primary" :disabled="!validMinute" @click="confirm">确定</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.fb-date-picker { display: grid; gap: 4px; min-width: 0; font-size: 13px; }
.fb-picker-label { font-size: 12px; color: var(--fb-text); }
.fb-picker-control { display: flex; gap: 4px; min-width: 0; }
.fb-date-picker .fb-picker-icon-trigger, .fb-date-picker .fb-picker-compact-clear { width: 28px; height: 28px; color: var(--fb-text-muted); }
.fb-picker-compact-pill { display: inline-flex; align-items: center; justify-self: start; border-radius: 999px; background: var(--fb-sidebar-bg); white-space: nowrap; }
.fb-date-picker .fb-picker-compact-trigger { min-height: 28px; gap: 4px; padding: 0 6px; border-radius: 999px; font-size: 12px; font-variant-numeric: tabular-nums; }
.fb-picker-icon-trigger svg, .fb-picker-compact-pill svg { width: 15px; height: 15px; }
.fb-date-picker .fb-picker-trigger, .fb-date-picker .fb-picker-clear { min-height: 38px; border-color: var(--fb-editor-border); background: var(--fb-editor-bg); border-radius: var(--fb-editor-radius); }
.fb-date-picker .fb-picker-trigger { flex: 1; min-width: 0; justify-content: flex-start; padding: 6px 10px; text-align: left; }
.fb-picker-trigger span { min-width: 0; flex: 1; overflow-wrap: anywhere; }
.fb-picker-trigger svg, .fb-picker-clear svg, .fb-picker-time-title svg { width: 16px; height: 16px; color: var(--fb-text-muted); }
.fb-picker-trigger .is-placeholder { color: var(--fb-text-muted); }
.fb-picker-clear { width: 38px; flex-shrink: 0; }
.fb-date-picker :is(.fb-picker-trigger, .fb-picker-clear):hover:not(:disabled) { border-color: var(--fb-editor-hover); background: var(--fb-bg); }
.fb-date-picker .fb-picker-trigger:disabled { color: var(--fb-text-muted); background: var(--fb-sidebar-bg); }
.fb-picker-panel {
  position: fixed;
  z-index: 40;
  top: 12px;
  left: 12px;
  width: min(534px, calc(100vw - 24px));
  max-height: calc(100dvh - 24px);
  overflow: auto;
  padding: 14px;
  border: 1px solid var(--fb-border);
  border-radius: var(--fb-radius-card);
  background: var(--fb-bg);
  box-shadow: var(--fb-shadow-popover);
  overscroll-behavior: contain;
}
.fb-picker-panel:focus { outline: none; }
.fb-picker-panel.is-date-only { width: min(306px, calc(100vw - 24px)); }
.fb-picker-presets { display: flex; flex-wrap: wrap; gap: 6px; padding-bottom: 12px; margin-bottom: 12px; border-bottom: 1px solid var(--fb-border); }
.fb-picker-presets button { padding: 4px 8px; min-height: 30px; background: var(--fb-sidebar-bg); }
.fb-picker-body { display: grid; grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr); gap: 16px; }
.is-date-only .fb-picker-body { grid-template-columns: minmax(0, 1fr); }
.fb-picker-month { display: flex; justify-content: space-between; gap: 4px; align-items: center; margin-bottom: 6px; }
.fb-picker-month button { width: 32px; height: 32px; }
.fb-picker-month-name { display: flex; align-items: center; gap: 4px; white-space: nowrap; }
.fb-picker-days { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); gap: 3px; text-align: center; font-variant-numeric: tabular-nums; }
.fb-picker-days span { padding: 3px 0; color: var(--fb-text-muted); }
.fb-picker-days button { height: 32px; border-radius: 6px; }
.fb-picker-days .is-outside { color: var(--fb-text-muted); }
.fb-picker-days .is-today { border-color: var(--fb-editor-focus); }
.fb-picker-time { border-left: 1px solid var(--fb-border); padding-left: 14px; }
.fb-picker-time-title { display: flex; gap: 6px; align-items: center; min-height: 32px; font-weight: 500; }
.fb-picker-time-columns { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.fb-picker-time-columns span, .fb-picker-minute { font-size: 12px; color: var(--fb-text-muted); }
.fb-picker-time-options { display: grid; grid-template-columns: repeat(auto-fit, minmax(30px, 1fr)); gap: 3px; max-height: 168px; overflow-y: auto; padding: 4px; scrollbar-width: thin; font-variant-numeric: tabular-nums; }
.fb-picker-time-options button { min-height: 30px; border-radius: 6px; }
.fb-picker-panel button[aria-pressed="true"] { background: var(--fb-primary); color: var(--fb-primary-text); }
.fb-picker-minute { display: flex; align-items: center; gap: 8px; margin-top: 8px; }
.fb-date-picker .fb-picker-panel :is(.fb-picker-month-name, .fb-picker-minute) input[type="number"] { width: 64px; min-height: 32px; padding: 3px 6px; border: 1px solid var(--fb-editor-border); border-radius: var(--fb-radius-control); background: var(--fb-editor-bg); color: var(--fb-text); font: inherit; }
.fb-date-picker .fb-picker-panel :is(.fb-picker-month-name, .fb-picker-minute) input:focus-visible { outline: 2px solid var(--fb-editor-focus); outline-offset: 2px; }
.fb-picker-actions { display: flex; justify-content: flex-end; gap: 8px; border-top: 1px solid var(--fb-border); margin-top: 12px; padding-top: 12px; }
.fb-picker-error { margin-top: 10px; color: var(--fb-danger-text); font-size: 12px; }
@media (max-width: 760px) {
  .fb-date-picker .fb-picker-trigger, .fb-date-picker .fb-picker-clear { min-height: 40px; }
  .fb-picker-panel { width: min(360px, calc(100vw - 24px)); padding: 12px; }
  .fb-picker-body { grid-template-columns: minmax(0, 1fr); gap: 12px; }
  .fb-picker-time { border-left: 0; border-top: 1px solid var(--fb-border); padding: 8px 0 0; }
  .fb-picker-time-options { max-height: 103px; }
}
</style>
