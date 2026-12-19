<script setup>
import { computed, inject, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import api, { readCurrentUser } from '../../api/focusbuddy.js'
import PageHeading from '../../components/focusbuddy/PageHeading.vue'
import WorkspaceIcon from '../../components/focusbuddy/WorkspaceIcon.vue'
import { FOCUS_SESSION } from '../../composables/useFocusSession.js'
import { isActiveSession } from '../../constants/focusbuddy.js'
import { scheduleLocalTime } from '../../constants/scheduleTime.js'
import {
  BUDGET_PRESETS,
  QUICK_ADJUST_EXAMPLES,
  appendNextStep,
  focusLocationForStep,
  formatMinutes,
  formatShortDeadline,
  moveGroupOrder,
  parseTaskIdsQuery,
  removeGroupFromItems,
  removeStepFromGroup
} from '../../constants/todayPlan.js'

const route = useRoute()
const router = useRouter()
const accountId = route.meta.accountId
const focus = inject(FOCUS_SESSION, null)
const activeFocusSession = computed(() => isActiveSession(focus?.state.session) || !!focus?.state.pendingStart)
const browserZone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'

function routeDate(value) {
  if (typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) && Number.isFinite(Date.parse(value))
    && new Date(value).toISOString().startsWith(value)) {
    return value
  }
  return scheduleLocalTime(Date.now(), browserZone).slice(0, 10)
}

function shiftDate(iso, days) {
  const [y, m, d] = iso.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10)
}

const date = ref(routeDate(route.query.date))
const todayDate = computed(() => scheduleLocalTime(Date.now(), zone.value).slice(0, 10))
const view = ref(null)
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const conflictNotice = ref(false)
const notice = ref('')

const budgetMinutes = ref(120)
const customBudget = ref('120')
const preferenceText = ref('')
const useAi = ref(false)
const adjustText = ref('')
const unplannedOpen = ref(false)

// Inline estimate editor state: { taskId, stepId, label, previousMinutes, value }
const estimateEditor = ref(null)

const preselectedTaskIds = computed(() => parseTaskIdsQuery(route.query.taskIds ?? route.query.taskId))
const zone = computed(() => view.value?.zone || browserZone)
const activePlan = computed(() => view.value?.draft ?? view.value?.confirmed ?? null)
const isDraft = computed(() => !!view.value?.draft)
const eligibleTasks = computed(() => (view.value?.tasks ?? []).filter(task => task.eligible))
const firstPlannedStepKey = computed(() => {
  const first = activePlan.value?.flatSteps?.[0]
  return first ? `${first.ref.taskId}:${first.ref.stepId ?? 't'}` : null
})

let readController = null
let readSeq = 0
let writeController = null
let writeSeq = 0
const pendingKeys = new Map()

function newRequestKey() {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  const bytes = new Uint8Array(16)
  if (globalThis.crypto?.getRandomValues) {
    globalThis.crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < 16; i++) bytes[i] = Math.floor(Math.random() * 256)
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = [...bytes].map(b => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

function requestKeyFor(action, targetDate, payload) {
  const sig = `${action}:${targetDate}:${JSON.stringify(payload)}`
  if (!pendingKeys.has(sig)) pendingKeys.set(sig, newRequestKey())
  return { sig, key: pendingKeys.get(sig) }
}

function shouldClearPendingKey(failure) {
  const status = failure?.response?.status
  return status === 400 || status === 403 || status === 404 || status === 409
}

function startWrite() {
  if (writeController) writeController.abort()
  writeController = new AbortController()
  return {
    reqDate: date.value,
    reqSeq: ++writeSeq,
    signal: writeController.signal
  }
}

function isCurrentWrite(reqDate, reqSeq) {
  return reqDate === date.value && reqSeq === writeSeq
}

function syncFormFromView(data) {
  const sourceBudget = data.draft?.budgetMinutes ?? data.confirmed?.budgetMinutes ?? data.budgetMinutes ?? 120
  budgetMinutes.value = sourceBudget
  customBudget.value = String(sourceBudget)
  const sourcePref = data.draft?.preferenceText ?? data.confirmed?.preferenceText ?? data.preferenceText ?? ''
  if (!preferenceText.value && sourcePref) preferenceText.value = sourcePref
}

function handleError(failure, fallbackMessage) {
  if (failure?.name === 'AbortError' || failure?.code === 'ERR_CANCELED') return
  const status = failure?.response?.status
  const message = failure?.response?.data?.message || fallbackMessage
  if (status === 409) {
    conflictNotice.value = true
  }
  error.value = message
}

async function loadPlan() {
  if (readController) readController.abort()
  readController = new AbortController()
  const seq = ++readSeq
  loading.value = true
  error.value = ''
  conflictNotice.value = false
  try {
    const result = await readCurrentUser(
      api,
      options => api.getTodayPlan(date.value, browserZone, options),
      accountId,
      { signal: readController.signal }
    )
    if (seq !== readSeq) return
    view.value = result.data
    syncFormFromView(result.data)
  } catch (failure) {
    if (seq === readSeq) handleError(failure, '暂时无法读取今日计划，请稍后重试。')
  } finally {
    if (seq === readSeq) loading.value = false
  }
}

watch(() => route.query.date, value => {
  const next = routeDate(value)
  if (next !== date.value) date.value = next
})

watch(date, () => {
  if (writeController) writeController.abort()
  writeSeq++
  busy.value = false
  view.value = null
  pendingKeys.clear()
  error.value = ''
  conflictNotice.value = false
  estimateEditor.value = null
  notice.value = ''
  preferenceText.value = ''
  adjustText.value = ''
  void loadPlan()
}, { immediate: true })

onBeforeUnmount(() => {
  if (readController) readController.abort()
  if (writeController) writeController.abort()
})

function selectBudgetPreset(minutes) {
  budgetMinutes.value = minutes
  customBudget.value = String(minutes)
}

function onCustomBudgetInput(raw) {
  customBudget.value = raw
  const parsed = Number(raw)
  if (Number.isInteger(parsed) && parsed >= 5 && parsed <= 720) {
    budgetMinutes.value = parsed
  }
}

function parsedBudgetOrError() {
  const num = Number(customBudget.value)
  if (!Number.isInteger(num) || num < 5 || num > 720) {
    error.value = '今日可专注时长须为 5–720 的整数分钟。'
    return null
  }
  budgetMinutes.value = num
  return num
}

async function runGenerate() {
  if (!view.value || busy.value || loading.value) return
  const budget = parsedBudgetOrError()
  if (budget == null) return
  const payload = {
    version: view.value.version,
    basis: view.value.basis,
    zone: zone.value,
    budgetMinutes: budget,
    preferenceText: preferenceText.value.trim(),
    priorityTaskIds: preselectedTaskIds.value,
    ai: useAi.value && view.value.aiAvailable
  }
  const { reqDate, reqSeq, signal } = startWrite()
  const { sig, key } = requestKeyFor('generate', reqDate, payload)
  busy.value = true
  error.value = ''
  notice.value = ''
  conflictNotice.value = false
  try {
    const data = await api.generateTodayPlan(reqDate, payload, key, { signal })
    pendingKeys.delete(sig)
    if (!isCurrentWrite(reqDate, reqSeq)) return
    view.value = data
    syncFormFromView(data)
    notice.value = '已生成今日计划草案，请核对后确认。'
  } catch (failure) {
    if (shouldClearPendingKey(failure)) pendingKeys.delete(sig)
    if (isCurrentWrite(reqDate, reqSeq)) handleError(failure, '生成今日计划失败，请重试。')
  } finally {
    if (isCurrentWrite(reqDate, reqSeq)) busy.value = false
  }
}

async function runAdjust(presetText) {
  if (!view.value || busy.value || loading.value) return
  const instruction = (typeof presetText === 'string' ? presetText : adjustText.value).trim()
  if (!instruction) {
    error.value = '请输入调整要求，例如「把 Redis 放前面」或「只剩一小时了」。'
    return
  }
  const payload = {
    version: view.value.version,
    basis: view.value.basis,
    zone: zone.value,
    instruction,
    ai: useAi.value && view.value.aiAvailable
  }
  const { reqDate, reqSeq, signal } = startWrite()
  const { sig, key } = requestKeyFor('adjust', reqDate, payload)
  busy.value = true
  error.value = ''
  notice.value = ''
  conflictNotice.value = false
  try {
    const data = await api.adjustTodayPlan(reqDate, payload, key, { signal })
    pendingKeys.delete(sig)
    if (!isCurrentWrite(reqDate, reqSeq)) return
    view.value = data
    syncFormFromView(data)
    adjustText.value = ''
    notice.value = '已按你的要求调整剩余计划并保留已完成进度，请确认。'
  } catch (failure) {
    if (shouldClearPendingKey(failure)) pendingKeys.delete(sig)
    if (isCurrentWrite(reqDate, reqSeq)) handleError(failure, '调整今日计划失败，请检查表达后重试。')
  } finally {
    if (isCurrentWrite(reqDate, reqSeq)) busy.value = false
  }
}

async function submitReorder(nextRefs, successNotice) {
  if (!view.value || busy.value || loading.value) return
  const budget = activePlan.value?.budgetMinutes ?? budgetMinutes.value
  const { reqDate, reqSeq, signal } = startWrite()
  busy.value = true
  error.value = ''
  notice.value = ''
  conflictNotice.value = false
  try {
    const data = await api.reorderTodayPlan(reqDate, {
      version: view.value.version,
      basis: view.value.basis,
      zone: zone.value,
      budgetMinutes: budget,
      items: nextRefs
    }, { signal })
    if (!isCurrentWrite(reqDate, reqSeq)) return
    view.value = data
    if (successNotice) notice.value = successNotice
  } catch (failure) {
    if (isCurrentWrite(reqDate, reqSeq)) handleError(failure, '更新顺序失败，请核对步骤顺序与时长预算。')
  } finally {
    if (isCurrentWrite(reqDate, reqSeq)) busy.value = false
  }
}

function moveGroup(index, delta) {
  if (!activePlan.value) return
  void submitReorder(moveGroupOrder(activePlan.value.groups, index, delta), '已更新任务顺序，请确认今日计划。')
}

function removeGroup(taskId) {
  if (!activePlan.value) return
  void submitReorder(removeGroupFromItems(activePlan.value.groups, taskId), '已移出该任务，剩余安排待确认。')
}

function removeStep(taskId, stepId) {
  if (!activePlan.value) return
  void submitReorder(removeStepFromGroup(activePlan.value.groups, taskId, stepId), '已调整步骤，剩余安排待确认。')
}

function addTaskStepToPlan(taskOption) {
  if (!view.value) return
  const groups = activePlan.value?.groups ?? []
  const nextRefs = appendNextStep(groups, taskOption)
  if (!nextRefs.length) return
  void submitReorder(nextRefs, `已将「${taskOption.title}」加入计划草案，请确认。`)
}

async function confirmDraft() {
  if (!view.value?.draft || busy.value || loading.value) return
  const payload = {
    version: view.value.version,
    basis: view.value.basis,
    zone: zone.value
  }
  const { reqDate, reqSeq, signal } = startWrite()
  const { sig, key } = requestKeyFor('confirm', reqDate, payload)
  busy.value = true
  error.value = ''
  notice.value = ''
  conflictNotice.value = false
  try {
    const data = await api.confirmTodayPlan(reqDate, payload, key, { signal })
    pendingKeys.delete(sig)
    if (!isCurrentWrite(reqDate, reqSeq)) return
    view.value = data
    syncFormFromView(data)
    notice.value = '今日计划已确认，现在可以直接开始第一步。'
  } catch (failure) {
    if (shouldClearPendingKey(failure)) pendingKeys.delete(sig)
    if (isCurrentWrite(reqDate, reqSeq)) handleError(failure, '确认今日计划失败，请刷新核对。')
  } finally {
    if (isCurrentWrite(reqDate, reqSeq)) busy.value = false
  }
}

async function discardDraft() {
  if (!view.value?.draft || busy.value || loading.value) return
  const { reqDate, reqSeq, signal } = startWrite()
  busy.value = true
  error.value = ''
  notice.value = ''
  conflictNotice.value = false
  try {
    const data = await api.discardTodayPlan(reqDate, {
      version: view.value.version,
      basis: view.value.basis,
      zone: zone.value
    }, { signal })
    if (!isCurrentWrite(reqDate, reqSeq)) return
    view.value = data
    syncFormFromView(data)
    notice.value = '已放弃本次草案。'
  } catch (failure) {
    if (isCurrentWrite(reqDate, reqSeq)) handleError(failure, '放弃草案失败，请重试。')
  } finally {
    if (isCurrentWrite(reqDate, reqSeq)) busy.value = false
  }
}

function openEstimateEditor(step, taskId) {
  estimateEditor.value = {
    taskId,
    stepId: step.ref.stepId ?? null,
    label: step.label,
    previousMinutes: step.estimate ?? null,
    value: String(step.estimate ?? step.minutes ?? 10)
  }
}

async function saveEstimate(clearToDefault = false) {
  if (!estimateEditor.value || busy.value || loading.value) return
  const ed = estimateEditor.value
  let minutes = null
  if (!clearToDefault) {
    const parsed = Number(ed.value)
    if (!Number.isInteger(parsed) || parsed < 1 || parsed > 720) {
      error.value = '预计时长须为 1–720 的整数分钟。'
      return
    }
    minutes = parsed
  }
  const { reqDate, reqSeq, signal } = startWrite()
  busy.value = true
  error.value = ''
  conflictNotice.value = false
  try {
    const data = await api.setTodayPlanEstimate(reqDate, zone.value, {
      ref: { taskId: ed.taskId, stepId: ed.stepId },
      minutes,
      previousMinutes: ed.previousMinutes
    }, { signal })
    if (!isCurrentWrite(reqDate, reqSeq)) return
    view.value = data
    estimateEditor.value = null
    notice.value = clearToDefault ? '已恢复默认估时。' : '已更新步骤估时。'
  } catch (failure) {
    if (isCurrentWrite(reqDate, reqSeq)) handleError(failure, '保存估时失败，可能已被其他操作修改，请刷新核对。')
  } finally {
    if (isCurrentWrite(reqDate, reqSeq)) busy.value = false
  }
}

function startFocus(step, taskId) {
  if (activeFocusSession.value) {
    void router.push('/focusbuddy/focus')
    return
  }
  void router.push(focusLocationForStep(step, taskId))
}

function changeDay(nextDate) {
  date.value = nextDate
  void router.replace({ path: '/focusbuddy/schedule', query: { ...route.query, date: nextDate } })
}

function sourceLabel(source) {
  if (source === 'AI') return 'AI 规划草案'
  if (source === 'MANUAL') return '手动调整草案'
  return '规则规划草案'
}

function findTaskOption(taskId) {
  return (view.value?.tasks ?? []).find(t => t.taskId === taskId)
}
</script>

<template>
  <div class="fp-page tp-page">
    <PageHeading title="今日计划">
      <div class="tp-date-bar">
        <button type="button" class="fb-icon-button" aria-label="前一天" :disabled="busy" @click="changeDay(shiftDate(date, -1))">
          <WorkspaceIcon name="chevronLeft" />
        </button>
        <span class="tp-date-label">{{ date }}</span>
        <button type="button" class="fb-icon-button" aria-label="后一天" :disabled="busy" @click="changeDay(shiftDate(date, 1))">
          <WorkspaceIcon name="chevronRight" />
        </button>
        <button v-if="date !== todayDate" type="button" class="fb-button fb-button-secondary" :disabled="busy" @click="changeDay(todayDate)">
          今天
        </button>
      </div>
    </PageHeading>
    <p class="fp-caption tp-page-subtitle">定一个可专注的总时长，系统按优先级挑出今天要做的步骤，随时开始第一步。</p>

    <p v-if="zone !== browserZone" class="fp-caption tp-zone-note">
      当前按 {{ zone }} 时区处理（与浏览器时区 {{ browserZone }} 不同）。
    </p>

    <section v-if="preselectedTaskIds.length" class="fp-panel tp-banner-info" role="status">
      <p>已从任务创建页带入 {{ preselectedTaskIds.length }} 项重点任务，生成今日计划时会优先考虑它们，且<strong>不会自动覆盖已有计划</strong>。</p>
    </section>

    <div v-if="error" class="fp-panel tp-alert-error" role="alert">
      <p>{{ error }}</p>
      <button v-if="conflictNotice" type="button" class="fb-button fb-button-secondary" :disabled="loading" @click="loadPlan">
        刷新最新计划
      </button>
    </div>
    <div v-else-if="notice" class="fp-panel tp-banner-success" role="status">
      <p>{{ notice }}</p>
    </div>

    <section class="fp-panel tp-setup-card" aria-label="生成今日计划">
      <div class="tp-setup-row">
        <div class="tp-budget-block">
          <span class="tp-field-label">今天可专注总时长</span>
          <div class="tp-preset-row" role="group" aria-label="快捷时长">
            <button
              v-for="preset in BUDGET_PRESETS"
              :key="preset.minutes"
              type="button"
              class="fb-button fb-button-secondary tp-preset-btn"
              :class="{ 'is-active': budgetMinutes === preset.minutes }"
              :aria-pressed="budgetMinutes === preset.minutes"
              :disabled="busy"
              @click="selectBudgetPreset(preset.minutes)"
            >
              {{ preset.label }}
            </button>
            <label class="tp-custom-budget">
              <span>自定义</span>
              <input
                type="number"
                min="5"
                max="720"
                step="5"
                :value="customBudget"
                aria-label="自定义专注分钟数"
                :disabled="busy"
                @input="onCustomBudgetInput($event.target.value)"
              >
              <span>分钟</span>
            </label>
          </div>
        </div>
      </div>

      <div class="tp-setup-row tp-preference-row">
        <label class="tp-preference-field">
          <span class="tp-field-label">今天特别想完成什么（可选）</span>
          <input
            v-model="preferenceText"
            type="text"
            maxlength="200"
            placeholder="例如：优先完成 Redis 缓存重构，或先推进一步毕业论文"
            :disabled="busy"
          >
        </label>
        <div class="tp-generate-actions">
          <label v-if="view?.aiAvailable" class="tp-ai-toggle">
            <input v-model="useAi" type="checkbox" :disabled="busy">
            <span>使用 AI 辅助排序</span>
          </label>
          <button type="button" class="fb-button fb-button-primary tp-generate-btn" :disabled="busy || loading" @click="runGenerate">
            <WorkspaceIcon name="spark" />
            <span>{{ activePlan ? '重新生成今日计划' : '生成今日计划' }}</span>
          </button>
        </div>
      </div>
    </section>

    <section v-if="isDraft" class="fp-panel tp-draft-bar" aria-label="待确认草案">
      <div class="tp-draft-header">
        <div>
          <span class="fb-badge">{{ sourceLabel(view.draft.source) }}</span>
          <strong class="tp-draft-title">待确认草案 · 预计 {{ formatMinutes(view.draft.plannedRemainingMinutes) }} / 预算 {{ formatMinutes(view.draft.budgetMinutes) }}</strong>
        </div>
        <div class="tp-draft-actions">
          <button type="button" class="fb-button fb-button-primary" :disabled="busy || loading" @click="confirmDraft">
            确认今日计划
          </button>
          <button type="button" class="fb-button fb-button-secondary" :disabled="busy || loading" @click="discardDraft">
            放弃草案
          </button>
        </div>
      </div>
      <p v-if="view.confirmed" class="fp-caption">当前正在预览草案，点击「确认今日计划」后才会替换已确认的今日计划。</p>
      <p v-if="view.draft.summary" class="tp-summary-text">{{ view.draft.summary }}</p>
      <ul v-if="view.draft.advices?.length" class="tp-advice-list">
        <li v-for="(adv, idx) in view.draft.advices" :key="idx" :class="'is-' + adv.level">
          <strong>{{ adv.message }}</strong>
          <ul v-if="adv.suggestions?.length" class="tp-suggestion-list">
            <li v-for="(s, sIdx) in adv.suggestions" :key="sIdx">{{ s }}</li>
          </ul>
        </li>
      </ul>
    </section>

    <section v-else-if="view?.confirmed" class="fp-panel tp-confirmed-bar" aria-label="当前今日计划摘要">
      <div class="tp-draft-header">
        <div>
          <span class="fb-badge">已确认计划</span>
          <strong class="tp-draft-title">
            剩余 {{ view.confirmed.flatSteps.length }} 步 · 预计 {{ formatMinutes(view.confirmed.plannedRemainingMinutes) }}
            <template v-if="view.confirmed.completedMinutes > 0">（已完成 {{ formatMinutes(view.confirmed.completedMinutes) }}）</template>
          </strong>
        </div>
        <span class="fp-caption">预算上限 {{ formatMinutes(view.confirmed.budgetMinutes) }}</span>
      </div>
      <p v-if="view.confirmed.summary" class="tp-summary-text">{{ view.confirmed.summary }}</p>
      <ul v-if="view.confirmed.advices?.length" class="tp-advice-list">
        <li v-for="(adv, idx) in view.confirmed.advices" :key="idx" :class="'is-' + adv.level">
          <strong>{{ adv.message }}</strong>
          <ul v-if="adv.suggestions?.length" class="tp-suggestion-list">
            <li v-for="(s, sIdx) in adv.suggestions" :key="sIdx">{{ s }}</li>
          </ul>
        </li>
      </ul>
    </section>

    <section v-if="activePlan?.completedItems?.length" class="fp-panel tp-completed-card" aria-label="今日已完成进度">
      <div class="tp-section-head">
        <h2>今日已完成进度（{{ activePlan.completedItems.length }} 项 · {{ formatMinutes(activePlan.completedMinutes) }}）</h2>
        <span class="fp-caption">调整或重排剩余计划时将始终保留这些已完成记录</span>
      </div>
      <ul class="tp-completed-list">
        <li v-for="done in activePlan.completedItems" :key="`done-${done.ref.taskId}-${done.ref.stepId ?? 't'}`">
          <WorkspaceIcon name="checkCircle" />
          <span class="fp-completed-text">{{ done.taskTitle }} · {{ done.label }}</span>
          <span class="tp-step-min">{{ done.minutes }} 分钟</span>
        </li>
      </ul>
    </section>

    <section v-if="activePlan" class="tp-plan-body">
      <div v-if="activePlan.groups.length" class="tp-group-list">
        <article
          v-for="(group, gIdx) in activePlan.groups"
          :key="group.taskId"
          class="fp-panel tp-group-card"
        >
          <header class="tp-group-head">
            <div class="tp-group-title-wrap">
              <RouterLink class="tp-group-title" :to="`/focusbuddy/tasks/${group.taskId}`">{{ group.title }}</RouterLink>
              <span v-if="formatShortDeadline(group.deadlineAt, zone)" class="tp-deadline-muted">
                {{ formatShortDeadline(group.deadlineAt, zone) }}
              </span>
              <span v-if="group.preferredMatched" class="fb-badge">今日偏好</span>
              <span v-if="group.partial" class="fb-badge">
                今日先做 {{ group.plannedStepCount }}/{{ group.taskRemainingStepCount }} 步
              </span>
            </div>
            <div class="tp-group-controls">
              <span class="tp-group-minutes">本组 {{ formatMinutes(group.plannedMinutes) }}</span>
              <button type="button" class="fb-button fb-button-secondary tp-mini-btn" :disabled="busy || loading || gIdx === 0" @click="moveGroup(gIdx, -1)">
                上移
              </button>
              <button type="button" class="fb-button fb-button-secondary tp-mini-btn" :disabled="busy || loading || gIdx === activePlan.groups.length - 1" @click="moveGroup(gIdx, 1)">
                下移
              </button>
              <button type="button" class="fb-button fb-button-secondary tp-mini-btn" :disabled="busy || loading" @click="removeGroup(group.taskId)">
                移出
              </button>
            </div>
          </header>

          <ol class="tp-step-list">
            <li
              v-for="step in group.steps"
              :key="`${step.ref.taskId}-${step.ref.stepId ?? 't'}`"
              class="tp-step-row"
              :class="{ 'is-first': firstPlannedStepKey === `${step.ref.taskId}:${step.ref.stepId ?? 't'}` }"
            >
              <span class="tp-step-order">{{ step.orderIndex }}</span>
              <div class="tp-step-main">
                <div class="tp-step-title-line">
                  <span class="tp-step-label">{{ step.label }}</span>
                  <span v-if="step.inProgress" class="fb-badge">专注中</span>
                  <span v-if="formatShortDeadline(step.deadlineAt, zone)" class="tp-deadline-muted">
                    {{ formatShortDeadline(step.deadlineAt, zone) }}
                  </span>
                </div>
                <div v-if="estimateEditor && estimateEditor.taskId === group.taskId && estimateEditor.stepId === (step.ref.stepId ?? null)" class="fp-estimate-editor">
                  <div class="fp-estimate-input-row">
                    <label>
                      预计分钟
                      <input
                        v-model="estimateEditor.value"
                        type="number"
                        min="1"
                        max="720"
                        class="fp-estimate-input"
                        :disabled="busy"
                      >
                    </label>
                    <button type="button" class="fb-button fb-button-primary tp-mini-btn" :disabled="busy || loading" @click="saveEstimate(false)">保存</button>
                    <button type="button" class="fb-button fb-button-secondary tp-mini-btn" :disabled="busy || loading" @click="saveEstimate(true)">恢复默认</button>
                    <button type="button" class="fb-button fb-button-secondary tp-mini-btn" :disabled="busy || loading" @click="estimateEditor = null">取消</button>
                  </div>
                </div>
              </div>
              <div class="tp-step-actions">
                <button
                  type="button"
                  class="fp-time-pill"
                  :class="{ 'is-unset': step.estimatedDefaulted }"
                  :disabled="busy || loading"
                  :aria-label="`修改 ${step.label} 估时`"
                  @click="openEstimateEditor(step, group.taskId)"
                >
                  {{ step.minutes }} 分钟{{ step.estimatedDefaulted ? '（默认）' : '' }}
                </button>
                <button
                  type="button"
                  class="fb-button fb-button-secondary tp-mini-btn"
                  :disabled="busy || loading"
                  :aria-label="`移出 ${step.label}`"
                  @click="removeStep(group.taskId, step.ref.stepId)"
                >
                  移出
                </button>
                <button
                  type="button"
                  class="fb-button tp-start-btn"
                  :class="firstPlannedStepKey === `${step.ref.taskId}:${step.ref.stepId ?? 't'}` ? 'fb-button-primary' : 'fb-button-secondary'"
                  :disabled="busy || loading"
                  @click="startFocus(step, group.taskId)"
                >
                  <WorkspaceIcon name="play" />
                  <span>{{ activeFocusSession ? '查看当前专注' : '开始专注' }}</span>
                </button>
              </div>
            </li>
          </ol>
        </article>
      </div>
      <div v-else class="fp-panel tp-empty-plan">
        <p>当前预算内暂无剩余步骤。你可以增加今日专注时长，或从下方待选任务中手动加入。</p>
      </div>

      <section class="fp-panel tp-adjust-bar" aria-label="自然语言调整计划">
        <div class="tp-section-head">
          <h2>用一句话调整剩余计划</h2>
          <span class="fp-caption">仅重排剩余工作，不影响已完成步骤</span>
        </div>
        <form class="tp-adjust-form" @submit.prevent="runAdjust()">
          <input
            v-model="adjustText"
            type="text"
            maxlength="300"
            placeholder="例如：把 Redis 放前面、只剩一小时了、今天不做周报"
            aria-label="调整说明"
            :disabled="busy"
          >
          <button type="submit" class="fb-button fb-button-secondary" :disabled="busy || loading || !adjustText.trim()">
            应用调整
          </button>
        </form>
        <div class="tp-quick-chips">
          <button
            v-for="example in QUICK_ADJUST_EXAMPLES"
            :key="example"
            type="button"
            class="fp-preset-chip"
            :disabled="busy || loading"
            @click="runAdjust(example)"
          >
            {{ example }}
          </button>
        </div>
      </section>
    </section>

    <section v-else-if="!loading" class="fp-panel tp-empty-state">
      <h2>还没有今日计划</h2>
      <p>在上方选好今天可以专注的总时长，点击「生成今日计划」，即可拿到按任务分组的步骤清单并直接开始专注。</p>
    </section>

    <section v-if="eligibleTasks.length" class="fp-panel tp-unplanned-section" aria-label="其他待办任务">
      <div class="tp-section-head">
        <h2>
          {{ activePlan ? `未排入或待继续的任务（${activePlan.unplanned.length}）` : `当前待办任务（${eligibleTasks.length}）` }}
        </h2>
        <button type="button" class="fb-text-button" @click="unplannedOpen = !unplannedOpen">
          {{ unplannedOpen ? '收起列表' : '展开查看与手动加入' }}
        </button>
      </div>
      <div v-if="unplannedOpen" class="tp-unplanned-list">
        <template v-if="activePlan">
          <p v-if="!activePlan.unplanned.length" class="fp-caption">所有待办任务的剩余步骤都已纳入当前计划。</p>
          <div v-for="item in activePlan.unplanned" :key="`un-${item.taskId}`" class="tp-unplanned-row">
            <div>
              <RouterLink class="tp-unplanned-title" :to="`/focusbuddy/tasks/${item.taskId}`">{{ item.title }}</RouterLink>
              <span v-if="formatShortDeadline(item.deadlineAt, zone)" class="tp-deadline-muted">
                {{ formatShortDeadline(item.deadlineAt, zone) }}
              </span>
              <p class="fp-caption">{{ item.reason }} · 剩余 {{ item.remainingStepCount }} 步 / {{ formatMinutes(item.remainingMinutes) }}</p>
            </div>
            <button
              type="button"
              class="fb-button fb-button-secondary tp-mini-btn"
              :disabled="busy || loading || !findTaskOption(item.taskId)"
              @click="addTaskStepToPlan(findTaskOption(item.taskId))"
            >
              加入一步
            </button>
          </div>
        </template>
        <template v-else>
          <div v-for="task in eligibleTasks" :key="`el-${task.taskId}`" class="tp-unplanned-row">
            <div>
              <RouterLink class="tp-unplanned-title" :to="`/focusbuddy/tasks/${task.taskId}`">{{ task.title }}</RouterLink>
              <span v-if="formatShortDeadline(task.deadlineAt, zone)" class="tp-deadline-muted">
                {{ formatShortDeadline(task.deadlineAt, zone) }}
              </span>
              <p class="fp-caption">
                剩余 {{ formatMinutes(task.remainingMinutes) }}
                <template v-if="task.totalStepCount > 0"> · 已完成 {{ task.completedStepCount }}/{{ task.totalStepCount }} 步</template>
              </p>
            </div>
            <button type="button" class="fb-button fb-button-secondary tp-mini-btn" :disabled="busy || loading" @click="addTaskStepToPlan(task)">
              加入计划
            </button>
          </div>
        </template>
      </div>
    </section>
  </div>
</template>

<style scoped>
.tp-page { display: grid; gap: 18px; }
.tp-date-bar { display: inline-flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.tp-date-label { font-size: 14px; font-weight: 500; font-variant-numeric: tabular-nums; padding-inline: 4px; }
.tp-zone-note { margin-top: -8px; }

.tp-banner-info, .tp-banner-success, .tp-alert-error { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; padding: 14px 18px; }
.tp-banner-info { background: var(--fb-sidebar-bg); }
.tp-banner-success { border-color: var(--fb-success-border); background: var(--fb-success-bg); color: var(--fb-success-text); }
.tp-alert-error { border-color: var(--fb-danger-border); background: var(--fb-danger-bg); color: var(--fb-danger-text); }

.tp-setup-card { display: grid; gap: 16px; }
.tp-setup-row { display: grid; gap: 12px; }
.tp-field-label { display: block; font-size: 13px; font-weight: 500; color: var(--fb-text-muted); margin-bottom: 8px; }
.tp-preset-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.tp-preset-btn.is-active { border-color: var(--fb-primary); background: var(--fb-primary); color: var(--fb-primary-text); }
.tp-custom-budget { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: var(--fb-text-muted); }
.tp-custom-budget input { width: 82px; min-height: 36px; padding: 4px 10px; font-variant-numeric: tabular-nums; }

.tp-preference-row { grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: 16px; }
.tp-preference-field { display: block; min-width: 0; }
.tp-preference-field input { width: 100%; }
.tp-generate-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.tp-ai-toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: var(--fb-text-muted); cursor: pointer; }
.tp-generate-btn { min-height: 40px; }

.tp-draft-bar { border-color: var(--fb-primary); display: grid; gap: 10px; }
.tp-confirmed-bar { display: grid; gap: 10px; }
.tp-draft-header { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.tp-draft-header > div { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.tp-draft-title { font-size: 15px; font-weight: 600; font-variant-numeric: tabular-nums; }
.tp-draft-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tp-summary-text { font-size: 14px; color: var(--fb-text); }

.tp-advice-list { list-style: none; display: grid; gap: 8px; margin: 0; padding: 0; }
.tp-advice-list > li { padding: 10px 14px; border-radius: var(--fb-radius-control); background: var(--fb-sidebar-bg); font-size: 13px; }
.tp-advice-list > li.is-warning { background: var(--fb-warning-bg); color: var(--fb-warning-text); border: 1px solid var(--fb-warning-border); }
.tp-suggestion-list { margin: 6px 0 0 18px; display: grid; gap: 2px; font-size: 12px; }

.tp-completed-card { display: grid; gap: 10px; }
.tp-completed-list { list-style: none; display: grid; gap: 8px; margin: 0; padding: 0; }
.tp-completed-list li { display: flex; align-items: center; gap: 10px; font-size: 13px; }
.tp-completed-list svg { width: 16px; height: 16px; color: var(--fb-success-text); flex-shrink: 0; }

.tp-plan-body { display: grid; gap: 16px; }
.tp-group-list { display: grid; gap: 14px; }
.tp-group-card { display: grid; gap: 14px; }
.tp-group-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; border-bottom: 1px solid var(--fb-border); padding-bottom: 10px; }
.tp-group-title-wrap { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; min-width: 0; }
.tp-group-title { font-size: 16px; font-weight: 600; color: var(--fb-text); }
.tp-group-title:hover { color: var(--fb-primary); text-decoration: underline; }
.tp-deadline-muted { font-size: 12px; color: var(--fb-text-muted); font-variant-numeric: tabular-nums; }
.tp-group-controls { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.tp-group-minutes { font-size: 13px; color: var(--fb-text-muted); margin-right: 4px; font-variant-numeric: tabular-nums; }

.tp-step-list { list-style: none; display: grid; gap: 10px; margin: 0; padding: 0; }
.tp-step-row { display: grid; grid-template-columns: 26px minmax(0, 1fr) auto; align-items: center; gap: 12px; padding: 10px 12px; border-radius: var(--fb-radius-control); background: var(--fb-sidebar-bg); }
.tp-step-row.is-first { box-shadow: inset 3px 0 var(--fb-primary); }
.tp-step-order { width: 26px; height: 26px; border-radius: 50%; border: 1px solid var(--fb-border-strong); display: inline-flex; align-items: center; justify-content: center; font-size: 12px; font-weight: 600; font-variant-numeric: tabular-nums; background: var(--fb-bg); }
.tp-step-main { min-width: 0; }
.tp-step-title-line { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; }
.tp-step-label { font-size: 14px; font-weight: 500; overflow-wrap: anywhere; }
.tp-step-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.tp-step-min { font-size: 12px; color: var(--fb-text-muted); margin-left: auto; font-variant-numeric: tabular-nums; }
.tp-mini-btn { min-height: 30px; padding: 4px 10px; font-size: 12px; }
.tp-start-btn { min-height: 32px; padding: 4px 12px; font-size: 13px; }

.tp-adjust-bar { display: grid; gap: 10px; }
.tp-section-head { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.tp-section-head h2 { font-size: 15px; font-weight: 600; }
.tp-adjust-form { display: flex; gap: 8px; flex-wrap: wrap; }
.tp-adjust-form input { flex: 1 1 260px; }
.tp-quick-chips { display: flex; flex-wrap: wrap; gap: 8px; }

.tp-unplanned-section { display: grid; gap: 12px; }
.tp-unplanned-list { display: grid; gap: 10px; }
.tp-unplanned-row { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding-top: 10px; border-top: 1px solid var(--fb-border); }
.tp-unplanned-title { font-size: 14px; font-weight: 500; margin-right: 8px; }
.tp-empty-state, .tp-empty-plan { display: grid; gap: 8px; }

@media (max-width: 760px) {
  .tp-preference-row { grid-template-columns: minmax(0, 1fr); }
  .tp-step-row { grid-template-columns: 26px minmax(0, 1fr); }
  .tp-step-actions { grid-column: 1 / -1; justify-content: flex-end; }
}
</style>
