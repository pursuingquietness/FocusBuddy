<script setup>
import { computed, ref } from 'vue'
import { groupIssues } from '../../constants/scheduleIssues.js'
import WorkspaceIcon from './WorkspaceIcon.vue'

const props = defineProps({
  view: { type: Object, required: true }, working: { type: Array, default: () => [] },
  selectedTaskIds: { type: Array, default: null }, eligibleTaskCount: { type: Number, default: 0 }
})
defineEmits(['windows', 'locate'])
const unselectedCount = computed(() => props.selectedTaskIds === null ? 0 : props.eligibleTaskCount - props.selectedTaskIds.length)
const expanded = ref({ unplanned: false, conflicts: false })
const sections = computed(() => [
  { key: 'conflicts', title: '时间冲突' },
  { key: 'unplanned', title: props.selectedTaskIds === null ? '未安排' : '已选但未排入' }
].map(section => ({
  ...section, count: props.view[section.key].length,
  ...groupIssues(props.view.tasks, props.view[section.key], section.key === 'conflicts' ? props.working : [],
    section.key === 'unplanned' ? props.selectedTaskIds : null)
})).filter(section => section.groups.length))
</script>

<template>
  <details v-if="sections.length" class="schedule-issues">
    <summary>
      <span v-for="section in sections" :key="section.key" :class="section.key">
        {{ section.title }} {{ section.key === 'conflicts' ? section.count + ' 项' : section.taskCount ? section.taskCount + ' 个任务' : '休息' }}
      </span>
    </summary>
    <p v-if="unselectedCount > 0" class="fp-caption">另有 {{ unselectedCount }} 个任务未选入本次生成范围</p>
    <section v-for="section in sections" :key="section.key" :class="section.key" class="issue-section">
      <h3>{{ section.title }}<span v-if="section.key === 'conflicts'">{{ section.count }} 项</span></h3>
      <p v-if="section.key === 'unplanned' && (view.update || view.draft)" class="fp-caption">按当前候选日程统计</p>
      <p v-if="section.taskCount" class="issue-count">
        {{ section.taskCount }} 个任务<span v-if="section.stepCount"> · {{ section.stepCount }} 个步骤</span>
      </p>
      <div class="issue-reasons">
        <p v-for="reason in section.reasons" :key="reason.label">
          {{ reason.label }}<span v-if="section.reasons.length > 1">（{{ reason.count }} 项）</span>
        </p>
        <button v-if="section.needsWindows" type="button" class="fb-text-button" @click="$emit('windows')">
          设置可用时段 <WorkspaceIcon name="arrow" />
        </button>
      </div>
      <details v-for="group in section.groups.slice(0, expanded[section.key] ? undefined : 3)"
        :key="group.id ?? 'break'" class="issue-task">
        <summary>
          <WorkspaceIcon name="chevron" />
          <span>{{ group.title }}</span>
          <small>{{ group.stepCount && group.stepCount === group.rows.length ? group.stepCount + ' 步' : group.rows.length + ' 项' }}</small>
        </summary>
        <ul>
          <li v-for="(row, index) in group.rows" :key="index">
            <button type="button" class="fb-text-button"
              @click="$emit('locate', { type: row.blockKey || !row.ref ? 'block' : 'task', ref: row.ref, blockKey: row.blockKey ?? null })">
              {{ row.label }}<span v-if="section.reasons.length > 1"> · {{ row.explanation }}</span>
            </button>
          </li>
        </ul>
      </details>
      <button v-if="section.groups.length > 3" class="fb-text-button issue-more" type="button"
        :aria-expanded="expanded[section.key]" @click="expanded[section.key] = !expanded[section.key]">
        {{ expanded[section.key] ? '收起列表' : '查看其余 ' + (section.groups.length - 3) + (section.groups.some(group => group.id === null) ? ' 组' : ' 个任务') }}
        <WorkspaceIcon name="chevronDown" />
      </button>
    </section>
  </details>
  <p v-else-if="unselectedCount > 0" class="fp-caption schedule-scope-note">另有 {{ unselectedCount }} 个任务未纳入本次生成范围</p>
</template>

<style scoped>
.schedule-scope-note { margin: 0; color: var(--fb-text-muted); }
.schedule-issues { min-width: 0; }
.schedule-issues > summary { cursor: pointer; font-weight: 600; padding: 10px 0; line-height: 24px; }
.schedule-issues > summary span { display: inline-block; margin-right: 12px; }
.schedule-issues > summary .conflicts { color: var(--fb-warning-text); }
.issue-section { margin-top: 18px; min-width: 0; overflow-wrap: anywhere; }
.issue-section + .issue-section { padding-top: 16px; border-top: 1px solid var(--fb-border); }
.issue-section h3 { display: flex; justify-content: space-between; align-items: center; font-size: 15px; font-weight: 600; }
.issue-section h3 span { font-size: 13px; }
.issue-count { color: var(--fb-text-muted); margin-top: 4px; font-size: 13px; }
.issue-reasons { background: var(--fb-sidebar-bg); color: var(--fb-primary); margin: 12px 0 4px; padding: 12px; border-radius: var(--fb-radius-control); font-size: 13px; }
.issue-reasons button { margin-top: 6px; padding: 0; color: var(--fb-primary); }
.conflicts h3, .conflicts .issue-reasons { color: var(--fb-warning-text); }
.conflicts .issue-reasons { background: var(--fb-warning-bg); }
.issue-task { border-bottom: 1px solid var(--fb-border); }
.issue-task summary { display: flex; gap: 8px; align-items: center; padding: 12px 0; cursor: pointer; }
.issue-task summary::-webkit-details-marker { display: none; }
.issue-task[open] summary svg { transform: rotate(90deg); }
.issue-task summary span { flex: 1; min-width: 0; }
.issue-task small, .issue-task li span { color: var(--fb-text-muted); }
.issue-task ul { display: grid; gap: 6px; padding: 0 0 12px 28px; font-size: 13px; }
.issue-more { width: 100%; margin-top: 10px; color: var(--fb-primary); }
.issue-more[aria-expanded=true] svg { transform: rotate(180deg); }
</style>
