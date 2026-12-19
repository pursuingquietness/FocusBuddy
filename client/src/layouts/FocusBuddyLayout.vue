<script setup>
import { PanelLeft } from 'lucide-vue-next'
import { computed, nextTick, onBeforeUnmount, onMounted, provide, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { DRAFT_SHELF, useDraftShelf } from '../composables/draftShelf.js'
import { useAlerts } from '../composables/alerts.js'
import { LOCAL_OPTIONS, localOptions } from '../composables/localOptions.js'
import IcpFooter from '../components/focusbuddy/IcpFooter.vue'
import WorkspaceIcon from '../components/focusbuddy/WorkspaceIcon.vue'
import ScheduleReminder from '../components/focusbuddy/ScheduleReminder.vue'
import { FOCUS_SESSION, createLiveFocus } from '../composables/useFocusSession.js'
import { formatFocusTime, isActiveSession } from '../constants/focusbuddy.js'
import { SCHEDULE_REMINDERS, useScheduleReminders } from '../composables/useScheduleReminders.js'

const route = useRoute()
const router = useRouter()
const account = route.meta.accountId
provide('focusbuddyHeading', '#fb-page-heading')
const pageWidth = computed(() => {
  if (route.meta.conversationHome || ['focusbuddy-tasks', 'focusbuddy-schedule'].includes(route.name)) return 'wide'
  if (route.name === 'focusbuddy-history') return 'history'
  if (route.path === '/focusbuddy/focus') return 'focus'
  return 'reading'
})
const shelf = useDraftShelf(account)
provide(DRAFT_SHELF, shelf)
const options = localOptions(account)
provide(LOCAL_OPTIONS, options)
const reminders = useScheduleReminders(options.state)
provide(SCHEDULE_REMINDERS, reminders)
const base = '/focusbuddy'
const menuOpen = ref(false)
const focusImmersive = reactive({ active: false, exitedSessionId: null })
provide('focusImmersive', focusImmersive)
const immersive = computed(() => focusImmersive.active && route.path === base + '/focus')
watch(() => route.path, path => {
  menuOpen.value = false
  if (path !== base + '/focus') focusImmersive.active = false
})
watch(immersive, enabled => { if (enabled) menuOpen.value = false })
const navigation = [
  { label: '首页', icon: 'grid', path: base },
  { label: '我的任务', icon: 'tasks', path: base + '/tasks' },
  { label: '今日计划', icon: 'calendar', path: base + '/schedule' },
  { label: '专注模式', icon: 'timer', path: base + '/focus' },
  { label: '历史记录', icon: 'history', path: base + '/history' }
]
const collapsed = ref(false)
const menuButton = ref(null)
const pageScroll = ref(null)
// Layout lifetime is scoped to one account. Never retain task payloads between pages.
provide('taskListReturn', { pageScroll, snapshot: null })
const sidebar = ref(null)
const focus = createLiveFocus(account)
provide(FOCUS_SESSION, focus)
const alertNotice = useAlerts(account, options.state, focus, reminders, router)
const timer = focus.state
const displayName = computed(() => timer.user?.id === account ? timer.user.displayName?.trim() : '')
const running = computed(() => timer.session?.status === 'RUNNING')
const active = computed(() => timer.user?.id === account && isActiveSession(timer.session))
watch(() => timer.accountChanged, changed => {
  if (changed && route.meta.accountId === account) router.replace({ path: base, force: true })
})
watch([() => route.fullPath, active, running, () => timer.remainingSeconds], () => {
  if (route.meta.requiresAuth) document.title = active.value
    ? (running.value ? '专注中 ' : '已暂停 ') + formatFocusTime(timer.remainingSeconds)
    : route.meta.title
}, { immediate: true })
async function closeMenu(restoreFocus = false) {
  menuOpen.value = false
  if (restoreFocus) { await nextTick(); menuButton.value?.focus() }
}
async function toggleMenu() {
  if (menuOpen.value) return closeMenu(true)
  menuOpen.value = true
  await nextTick()
  sidebar.value?.querySelector('button, a[href]')?.focus()
}
async function focusWorkspace() {
  await nextTick()
  if (!pageScroll.value || route.meta.accountId !== account) return
  document.getElementById('workspace')?.focus({ preventScroll: true })
  if (route.hash) {
    try { document.getElementById(decodeURIComponent(route.hash.slice(1)))?.scrollIntoView() } catch { /* Ignore malformed anchors. */ }
  } else pageScroll.value?.scrollTo(0, 0)
}
watch(() => route.path, focusWorkspace, { flush: 'post' })
async function onNavClick(path, event) {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) return
  await closeMenu()
  if (route.path === path) await focusWorkspace()
}
function isActiveNav(path) {
  if (path === base) return route.meta.conversationHome
  return path === base + '/tasks' ? route.path.startsWith(path) : route.path === path
}
function onKeydown(event) {
  if (!menuOpen.value || !sidebar.value) return
  if (event.key === 'Escape') { event.preventDefault(); closeMenu(true) }
  if (event.key === 'Tab') {
    const controls = [...sidebar.value.querySelectorAll('button, a[href]')]
    const first = controls[0], last = controls.at(-1)
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus() }
    else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus() }
  }
}
function onResize() { if (window.innerWidth > 760) menuOpen.value = false }
onMounted(() => {
  window.addEventListener('keydown', onKeydown)
  window.addEventListener('resize', onResize)
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('resize', onResize)
})
</script>

<template>
  <div class="fb-preview" :class="{ 'is-home': route.meta.conversationHome, 'nav-compact': collapsed, 'is-immersive': immersive }">
    <a class="fb-skip" href="#workspace">跳到工作区</a>
    <button v-if="!immersive && menuOpen" class="fb-scrim" tabindex="-1" aria-label="关闭导航" @click="closeMenu(true)" />
    <aside v-if="!immersive" id="preview-sidebar" ref="sidebar" class="fb-sidebar" :class="{ 'is-open': menuOpen }" :role="menuOpen ? 'dialog' : undefined" :aria-modal="menuOpen ? 'true' : undefined" aria-label="FocusBuddy 导航">
      <div class="fb-brand">
        <span class="fb-brand-mark"><WorkspaceIcon name="check" /></span>
        <span>FocusBuddy</span>
        <button class="fb-icon-button fb-mobile-only" aria-label="关闭导航" @click="closeMenu(true)"><WorkspaceIcon name="close" /></button>
        <button class="fb-icon-button fb-desktop-only" :aria-label="collapsed ? '展开导航' : '收起导航'" aria-controls="preview-sidebar" :aria-expanded="!collapsed" @click="collapsed = !collapsed"><PanelLeft :size="19" /></button>
      </div>
      <nav aria-label="主导航">
        <RouterLink v-for="item in navigation" :key="item.label" class="fb-nav-item" :title="item.label" :aria-label="item.label" :class="{ 'is-active': isActiveNav(item.path) }" :aria-current="isActiveNav(item.path) ? 'page' : undefined" :to="item.path" @click="onNavClick(item.path, $event)"><WorkspaceIcon :name="item.icon" /><span>{{ item.label }}</span></RouterLink>
      </nav>
      <div class="fb-sidebar-bottom">
        <RouterLink title="偏好设置" aria-label="偏好设置" class="fb-nav-item" :class="{ 'is-active': route.path === base + '/settings' }" :aria-current="route.path === base + '/settings' ? 'page' : undefined" :to="base + '/settings'" @click="onNavClick(base + '/settings', $event)"><WorkspaceIcon name="settings" /><span>偏好设置</span></RouterLink>
      </div>
    </aside>

    <div class="fb-main-shell" :data-width="pageWidth" :inert="menuOpen || undefined">
      <div v-if="!immersive" class="fb-floating-controls">
        <button ref="menuButton" class="fb-icon-button fb-mobile-only" aria-label="打开导航" aria-controls="preview-sidebar" :aria-expanded="menuOpen" @click="toggleMenu"><WorkspaceIcon name="menu" /></button>
        <div id="fb-page-heading" />
        <div class="fb-account-actions">
          <div v-if="active && route.path !== base + '/focus'" class="mini-focus" :class="running ? 'is-running' : 'is-paused'">
            <RouterLink class="mini-focus-link" to="/focusbuddy/focus" aria-label="返回专注">
              <span class="fb-status-dot" :class="running ? 'is-live' : 'is-paused'" aria-hidden="true" />
              <span>{{ formatFocusTime(timer.remainingSeconds) }} <span class="mini-return">· 返回专注</span></span>
            </RouterLink>
            <button class="fb-button fb-button-secondary" :disabled="!!timer.busy || !timer.online || !timer.synchronized || timer.atDeadline"
              @click="focus.act(running ? 'pause' : 'resume')">{{ running ? '暂停' : '恢复' }}</button>
          </div>
          <RouterLink class="fb-user-chip" :aria-label="displayName ? '我的账户 · ' + displayName : '我的账户'" to="/focusbuddy/account">
            <span class="fb-avatar" aria-hidden="true"><template v-if="displayName">{{ Array.from(displayName)[0].toUpperCase() }}</template><WorkspaceIcon v-else name="user" /></span>
            <span class="fb-user-name">{{ displayName || '我的账户' }}</span>
          </RouterLink>
        </div>
      </div>
      <div ref="pageScroll" class="fb-page-scroll">
        <main id="workspace" class="fb-workspace" :class="{ 'fb-workspace-assistant': route.meta.conversationHome }" tabindex="-1">
          <div v-if="alertNotice" role="status" class="fp-inline-feedback">{{ alertNotice }}
            <RouterLink class="fb-link" to="/focusbuddy/focus">查看专注</RouterLink><button class="fb-button fb-button-secondary" @click="alertNotice = ''">知道了</button>
          </div>
          <ScheduleReminder :reminders="reminders" />
          <RouterView :key="route.path" />
        </main>
        <IcpFooter v-if="!immersive" />
      </div>
    </div>
  </div>
</template>

<style scoped>
.mini-focus {
  display: flex; align-items: center; gap: 8px; white-space: nowrap; font-variant-numeric: tabular-nums;
  padding: 2px 3px 2px 10px; border: 1px solid var(--fb-border); border-radius: 999px; background: var(--fb-bg);
}
.mini-focus.is-running { border-color: var(--fb-success-border); background: var(--fb-success-bg); }
.mini-focus.is-paused { border-color: var(--fb-warning-border); background: var(--fb-warning-bg); }
.mini-focus-link {
  display: inline-flex; align-items: center; gap: 7px; font-size: 12px; font-weight: 600;
  color: var(--fb-text); padding: 4px 4px 4px 0; border-radius: 999px;
}
.mini-focus-link:hover { text-decoration: underline; text-underline-offset: 3px; }
.mini-focus .fb-button { min-height: 28px; padding: 0 10px; border-radius: 999px; font-size: 12px; }
@media (max-width: 520px) {
  .mini-return { display: none; }
  .mini-focus + .fb-user-chip { max-width: 105px; }
}
@media (max-width: 360px) {
  .mini-focus + .fb-user-chip { max-width: 76px; }
}
</style>
