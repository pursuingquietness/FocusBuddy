<script setup>
import { inject, onBeforeUnmount, ref } from 'vue'
import { LOCAL_OPTIONS } from '../../composables/localOptions.js'
import { DRAFT_SHELF } from '../../composables/draftShelf.js'
import { playTone } from '../../composables/alerts.js'
import { SCHEDULE_REMINDERS } from '../../composables/useScheduleReminders.js'

const { state, save } = inject(LOCAL_OPTIONS)
const shelf = inject(DRAFT_SHELF)
const reminders = inject(SCHEDULE_REMINDERS)
const lead = reminders.state
const duration = ref(state.minutes)
const notice = ref('')
const clearing = ref(false)
const permission = ref(globalThis.Notification?.permission || 'unsupported')
let disposed = false
onBeforeUnmount(() => { disposed = true })
async function sound() {
  try { await playTone(); notice.value = '已播放提示音。' }
  catch { notice.value = '浏览器未能播放提示音，请检查站点的声音权限。' }
}
async function desktop() {
  if (state.desktop) return save('desktop', false)
  try {
    const result = await Notification.requestPermission()
    if (disposed) return
    permission.value = result
    if (permission.value === 'granted') save('desktop', true)
    else notice.value = '未取得通知权限，继续使用站内提示。可在浏览器站点设置中修改权限。'
  } catch { notice.value = '此浏览器不支持桌面通知，保留站内提示。' }
}
function setLead(event) {
  const minutes = Number(event.target.value)
  event.target.value = String(lead.leadMinutes)
  void reminders.setLead(minutes)
}
</script>

<template>
  <section id="pref-reminders" class="fp-panel device">
    <h2>账号提醒</h2>
    <span class="pref-tag">跟随账号 · 选择即保存</span>
    <label>本账号的提醒时间
      <select :value="lead.leadMinutes ?? ''" :disabled="!lead.available || lead.busy || lead.leadMinutes === null" @change="setLead">
        <option disabled value="">等待读取</option>
        <option v-for="n in [0, 5, 10, 15]" :key="n" :value="n">{{ n ? '提前 ' + n + ' 分钟' : '到点提醒' }}</option>
      </select>
    </label>
    <p v-if="lead.error || lead.readFailed" role="status">{{ lead.error || '暂时无法读取提醒设置。' }}</p>
  </section>
  <section id="pref-device" class="fp-panel device">
    <h2>本机选项</h2>
    <span class="pref-tag">仅当前浏览器 · 时长需保存，其余即时生效</span>
    <p class="fp-caption">以下设置仅用于此浏览器中的当前账号。网页打开时才会尝试提醒，后台暂停、离线或权限受限时可能延迟或无法送达。</p>
    <form class="fp-actions device-duration-form" @submit.prevent="save('minutes', duration)">
      <label class="device-inline-field"><span>默认专注时长（分钟）</span><input v-model.number="duration" type="number" required min="1" max="120" step="1" /></label>
      <button class="fb-button fb-button-secondary" :disabled="duration === state.minutes">保存时长</button>
    </form>
    <label class="device-check"><input type="checkbox" :checked="state.enter" @change="save('enter', $event.target.checked)"><span>Enter 发送，Shift + Enter 换行（默认 Ctrl / ⌘ + Enter 发送）</span></label>
    <div class="fp-actions">
      <label class="device-check"><input type="checkbox" :checked="state.sound" @change="save('sound', $event.target.checked)"><span>提示音</span></label>
      <button class="fb-button fb-button-secondary" @click="sound">试听提示音</button>
      <button class="fb-button fb-button-secondary" @click="desktop">{{ state.desktop ? '关闭桌面通知' : '开启桌面通知' }}</button>
    </div>
    <p class="fp-caption">通知权限 · {{ ({ granted: '已允许', denied: '已拒绝，请在站点设置中修改', default: '尚未授权', unsupported: '不可用' })[permission] }}。通知不含任务内容。</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="state.limited" role="alert">本机存储受限，设置仅本次有效。</p>
    <details><summary>最近保存的常用时段（{{ state.template.length }}）</summary>
      <p class="fp-caption">在每日日程中保存时段后更新，可预览并追加。</p>
      <p v-for="row in state.template" :key="row.start">{{ row.start }} – {{ row.days ? '次日' : '' }}{{ row.end }}</p>
      <button v-if="state.template.length" class="fb-button" @click="save('template', [])">清除常用时段</button>
    </details>
  </section>
  <section id="pref-drafts" class="fp-panel device">
    <h2>草稿恢复</h2>
    <span class="pref-tag">仅当前设备 · 即时生效，退出登录清除</span>
    <p class="fp-caption">默认仅恢复当前标签页。开启后，未提交的手动任务和助手任务草稿会留在这台设备，可在助手中预览和恢复。不会保留整段聊天或历史证据。共用设备请谨慎开启，退出登录时清除。</p>
    <p v-if="shelf.state.error" class="fp-inline-feedback is-error" role="alert">{{ shelf.state.error }}</p>
    <p v-if="shelf.state.revoked" role="status">其他页面已关闭恢复，请刷新后再操作。</p>
    <button v-else-if="!shelf.state.enabled" class="fb-button fb-button-secondary" @click="shelf.configure(true)">开启本机草稿恢复</button>
    <button v-else-if="!clearing" class="fb-button fb-button-secondary" @click="clearing = true">关闭并清除本机草稿</button>
    <div v-else class="fp-actions">
      <span>清除此账号全部本机草稿？原提交恢复记录会保留。</span>
      <button class="fb-button" @click="clearing = false">取消</button>
      <button class="fb-button fb-button-primary" @click="shelf.configure(false); clearing = false">确认清除</button>
    </div>
  </section>
</template>

<style scoped>
.device { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; font-size: 14px; }
.device label { display: grid; gap: 8px; font-size: 13px; max-width: 340px; }
.device .device-inline-field { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; max-width: none; }
.device .device-check { display: inline-flex; align-items: center; gap: 8px; max-width: none; cursor: pointer; font-size: 13px; }
.device-duration-form { align-items: center; }
.device input[type=number] { width: 96px; }
.device summary { cursor: pointer; font-size: 13px; font-weight: 500; }
</style>
