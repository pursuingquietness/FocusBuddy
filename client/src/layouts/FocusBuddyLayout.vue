<script setup>
import { nextTick, onBeforeUnmount, onMounted, provide, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import WorkspaceIcon from '../components/focusbuddy/WorkspaceIcon.vue'
import ScheduleReminder from '../components/focusbuddy/ScheduleReminder.vue'
import api from '../api/focusbuddy.js'
import { SCHEDULE_REMINDERS, useScheduleReminders } from '../composables/useScheduleReminders.js'
import '../styles/focusbuddy.css'
import '../styles/focusbuddy-pages.css'
const route = useRoute()
const router = useRouter()
const reminders = useScheduleReminders()
provide(SCHEDULE_REMINDERS, reminders)
const base = '/focusbuddy'
const navigation = [
  { label: '工作台', icon: 'grid', path: base },
  { label: 'AI 助手', icon: 'spark', path: base + '/assistant' },
  { label: '我的任务', icon: 'tasks', path: base + '/tasks' },
  { label: '每日日程', icon: 'calendar', path: base + '/schedule' },
  { label: '专注模式', icon: 'timer', path: base + '/focus' },
  { label: '历史记录', icon: 'history', path: base + '/history' }
]
const menuOpen = ref(false)
const menuButton = ref(null)
const sidebar = ref(null)
const displayName = ref('')
const profileRequest = new AbortController()
async function closeMenu(restoreFocus = false) {
  menuOpen.value = false
  if (restoreFocus) { await nextTick(); menuButton.value?.focus() }
}
async function toggleMenu() {
  if (menuOpen.value) return closeMenu(true)
  menuOpen.value = true
  await nextTick()
  sidebar.value?.querySelector('button')?.focus()
}
async function focusWorkspace() {
  await nextTick()
  document.getElementById('workspace')?.focus({ preventScroll: true })
  if (route.hash) {
    try { document.getElementById(decodeURIComponent(route.hash.slice(1)))?.scrollIntoView() } catch { /* Ignore malformed anchors. */ }
  } else window.scrollTo(0, 0)
}
watch(() => route.path, focusWorkspace, { flush: 'post' })
async function navigate(item) {
  await closeMenu()
  const previous = route.path
  await router.push(item.path)
  if (route.path === previous) await focusWorkspace()
}
function onKeydown(event) {
  if (!menuOpen.value) return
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
  api.getMe({ signal: profileRequest.signal, suppressSessionRedirect: true }).then(user => {
    if (!profileRequest.signal.aborted && typeof user?.displayName === 'string') displayName.value = user.displayName.trim()
  }).catch(() => {})
})
onBeforeUnmount(() => {
  profileRequest.abort()
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('resize', onResize)
})
</script>

<template>
  <div class="fb-preview">
    <a class="fb-skip" href="#workspace">跳到工作区</a>
    <button v-if="menuOpen" class="fb-scrim" tabindex="-1" aria-label="关闭导航" @click="closeMenu(true)" />
    <aside id="preview-sidebar" ref="sidebar" class="fb-sidebar" :class="{ 'is-open': menuOpen }" :role="menuOpen ? 'dialog' : undefined" :aria-modal="menuOpen ? 'true' : undefined" aria-label="FocusBuddy 导航">
      <div class="fb-brand"><span class="fb-brand-mark"><WorkspaceIcon name="check" /></span><span>FocusBuddy<span class="fb-brand-caption">让开始，简单一点</span></span><button class="fb-icon-button fb-mobile-only" aria-label="关闭导航" @click="closeMenu(true)"><WorkspaceIcon name="close" /></button></div>
      <div class="fb-space-label">个人工作空间</div>
      <nav aria-label="主导航">
        <button v-for="item in navigation" :key="item.label" class="fb-nav-item" :class="{ 'is-active': item.path === base + '/tasks' ? route.path.startsWith(item.path) : route.path === item.path }" :aria-current="(item.path === base + '/tasks' ? route.path.startsWith(item.path) : route.path === item.path) ? 'page' : undefined" @click="navigate(item)"><WorkspaceIcon :name="item.icon" /><span>{{ item.label }}</span></button>
      </nav>
      <div class="fb-sidebar-bottom">
        <button class="fb-nav-item" :class="{ 'is-active': route.path === base + '/settings' }" :aria-current="route.path === base + '/settings' ? 'page' : undefined" @click="navigate({ path: base + '/settings' })"><WorkspaceIcon name="settings" /><span>偏好设置</span></button>
        <button class="fb-nav-item" :class="{ 'is-active': route.path === base + '/account' }" :aria-current="route.path === base + '/account' ? 'page' : undefined" @click="navigate({ path: base + '/account' })"><WorkspaceIcon name="user" /><span>我的账户</span></button>
      </div>
    </aside>

    <div class="fb-main-shell" :inert="menuOpen || undefined">
      <header class="fb-topbar">
        <div class="fb-breadcrumb"><button ref="menuButton" class="fb-icon-button fb-mobile-only" aria-label="打开导航" aria-controls="preview-sidebar" :aria-expanded="menuOpen" @click="toggleMenu"><WorkspaceIcon name="menu" /></button><span class="fb-desktop-only">个人空间</span><span class="fb-desktop-only fb-breadcrumb-divider">/</span><span>{{ route.meta.previewLabel }}</span></div>
        <div class="fb-topbar-actions">
          <RouterLink v-if="displayName" class="fb-user-chip" to="/focusbuddy/account">
            <span class="fb-avatar" aria-hidden="true">{{ Array.from(displayName)[0].toUpperCase() }}</span>
            <span class="fb-user-name">{{ displayName }}</span>
          </RouterLink>
        </div>
      </header>
      <main id="workspace" class="fb-workspace" :class="{ 'fb-workspace-assistant': route.name === 'focusbuddy-assistant' }" tabindex="-1">
        <ScheduleReminder :reminders="reminders" />
        <RouterView :key="route.path" />
      </main>
    </div>
  </div>
</template>
